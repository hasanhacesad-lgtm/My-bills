package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceArithmeticOverflowException
import com.example.data.InvoiceAuthoritativeReadException
import com.example.data.InvoiceCategory
import com.example.data.InvoiceConflictException
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDataIntegrityException
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.InvoiceV2Codec
import com.example.data.PendingCreateOperation
import com.example.data.PendingCreateStatus
import com.example.data.StreamCoverageState
import com.example.data.UserProfile
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

sealed interface FawateeriUiState {
    data object Loading : FawateeriUiState
    data class Error(val message: String) : FawateeriUiState
    data class Success(
        val data: DashboardData,
        val isStaleUpdating: Boolean = false,
        val syncStatusMessage: String? = if (isStaleUpdating) DEFAULT_STALE_SYNC_MESSAGE else null,
    ) : FawateeriUiState

    companion object {
        const val DEFAULT_STALE_SYNC_MESSAGE = "آخر بيانات مؤكدة • جارٍ المزامنة"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class FawateeriViewModel(
    private val repository: FawateeriRepository,
    private val currentUserId: String,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOrder = MutableStateFlow(InvoiceSortOrder.NEWEST)
    val sortOrder: StateFlow<InvoiceSortOrder> = _sortOrder.asStateFlow()

    private val _localPeriodOverride = MutableStateFlow<CyclePeriod?>(null)

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val _retryTrigger = MutableStateFlow(0)

    private val sessionActive = AtomicBoolean(true)
    private val pendingCreateLock = Any()
    @Volatile
    private var pendingCreateOperation: PendingCreateOperation? = null

    private val _pendingCreateConflict = MutableStateFlow<String?>(null)
    val pendingCreateConflict: StateFlow<String?> = _pendingCreateConflict.asStateFlow()

    init {
        viewModelScope.launch {
            if (isSessionStillAuthoritative()) {
                repository.ensureWorkspaceInitialized(currentUserId)
            }
        }
    }

    private fun isSessionStillAuthoritative(): Boolean =
        sessionActive.get() && repository.isCurrentUser(currentUserId)

    fun invalidateSession() {
        if (sessionActive.compareAndSet(true, false)) {
            synchronized(pendingCreateLock) {
                pendingCreateOperation = null
            }
            _pendingCreateConflict.value = null
            repository.clearSessionCache()
            viewModelScope.coroutineContext.cancelChildren()
        }
    }

    private data class VerifiedDashboardInputs(
        val invoices: List<Invoice>,
        val incomes: List<IncomeRecord>,
        val profile: UserProfile?,
    )

    private fun observeSessionData(): kotlinx.coroutines.flow.Flow<FawateeriUiState> {
        val dataStreamsFlow = combine(
            repository.observeInvoicesWithCoverage(currentUserId),
            repository.observeIncomesWithCoverage(currentUserId),
            repository.observeUserProfileWithCoverage(currentUserId),
        ) { invoiceObservation, incomeObservation, profileObservation ->
            Triple(invoiceObservation, incomeObservation, profileObservation)
        }

        val filterStateFlow = combine(
            _searchQuery,
            _sortOrder,
            _localPeriodOverride,
        ) { query, sort, localPeriod ->
            Triple(query, sort, localPeriod)
        }

        return flow {
            if (!isSessionStillAuthoritative()) return@flow
            emit(FawateeriUiState.Loading)
            var lastConfirmedInputs: VerifiedDashboardInputs? = null

            combine(
                dataStreamsFlow,
                filterStateFlow,
            ) { (invoiceObs, incomeObs, profileObs), (query, sort, localPeriod) ->
                if (!isSessionStillAuthoritative()) {
                    throw CancellationException("Session invalidated")
                }
                val allConfirmed =
                    invoiceObs.coverageState == StreamCoverageState.CONFIRMED &&
                        incomeObs.coverageState == StreamCoverageState.CONFIRMED &&
                        profileObs.coverageState == StreamCoverageState.CONFIRMED

                if (allConfirmed) {
                    val confirmed = VerifiedDashboardInputs(
                        invoices = invoiceObs.invoices,
                        incomes = incomeObs.incomes,
                        profile = profileObs.profile,
                    )
                    lastConfirmedInputs = confirmed
                    val activePeriod = localPeriod
                        ?: CyclePeriod.fromWire(confirmed.profile?.selectedPeriod)
                    val projected = DashboardProjection.project(
                        invoices = confirmed.invoices,
                        incomes = confirmed.incomes,
                        period = activePeriod,
                        query = query,
                        sortOrder = sort,
                    )
                    FawateeriUiState.Success(
                        data = projected,
                        isStaleUpdating = false,
                        syncStatusMessage = null,
                    ) as FawateeriUiState
                } else {
                    val priorConfirmed = lastConfirmedInputs
                    if (priorConfirmed != null) {
                        // Hold strictly the last complete confirmed triplet with latest user filter/period intent;
                        // never mix prior confirmed invoices with newly pending incomes or profile data.
                        val activePeriod = localPeriod
                            ?: CyclePeriod.fromWire(priorConfirmed.profile?.selectedPeriod)
                        val projected = DashboardProjection.project(
                            invoices = priorConfirmed.invoices,
                            incomes = priorConfirmed.incomes,
                            period = activePeriod,
                            query = query,
                            sortOrder = sort,
                        )
                        FawateeriUiState.Success(
                            data = projected,
                            isStaleUpdating = true,
                            syncStatusMessage = FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE,
                        ) as FawateeriUiState
                    } else {
                        // Cold start with unconfirmed/cached/pending stream: never present zero totals as truth.
                        FawateeriUiState.Loading
                    }
                }
            }
                .catch { error ->
                    val rootError = unwrapOrThrowCancellation(error)
                    if (isSessionStillAuthoritative()) {
                        emit(FawateeriUiState.Error(mapReadErrorMessage(rootError)))
                    }
                }
                .collect { state ->
                    if (isSessionStillAuthoritative()) {
                        emit(state)
                    }
                }
        }
    }

    val uiState: StateFlow<FawateeriUiState> = _retryTrigger
        .flatMapLatest { observeSessionData() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = FawateeriUiState.Loading,
        )

    private fun unwrapOrThrowCancellation(error: Throwable): Throwable {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        return firestoreError ?: error
    }

    private fun mapReadErrorMessage(error: Throwable): String = when (error) {
        is InvoiceDataIntegrityException -> "تعذر التحقق من سلامة بيانات الفواتير. حاول إعادة التحميل."
        is InvoiceArithmeticOverflowException -> "تجاوز إجمالي الفواتير الحد الحسابي المسموح به."
        else -> "تعذر تحميل بياناتك. تحقق من الاتصال وحاول مرة أخرى."
    }

    fun retry() {
        repository.clearSessionCache()
        _retryTrigger.value += 1
    }

    fun beginNewInvoiceSession() {
        // Preserve any unresolved IN_FLIGHT, AMBIGUOUS, or CONFLICT_CONFIRMED pending create identity
        // within the same authenticated session so Back/reopen cannot silently mint a duplicate invoice.
        synchronized(pendingCreateLock) {
            if (pendingCreateOperation == null) {
                _pendingCreateConflict.value = null
            }
        }
    }

    fun clearPendingCreateSession() {
        // Never discard an unresolved IN_FLIGHT, AMBIGUOUS, or CONFLICT_CONFIRMED create operation on Back.
        synchronized(pendingCreateLock) {
            if (pendingCreateOperation == null) {
                _pendingCreateConflict.value = null
            }
        }
    }

    /**
     * Explicit safe user resolution after a server-confirmed create conflict:
     * releases the conflicted pending create identity so the user can submit a new invoice deliberately.
     */
    fun resolvePendingCreateConflictAsNewInvoice(): Boolean {
        if (_isSaving.value) return false
        synchronized(pendingCreateLock) {
            val current = pendingCreateOperation ?: return false
            if (current.status != PendingCreateStatus.CONFLICT_CONFIRMED) return false
            pendingCreateOperation = null
            _pendingCreateConflict.value = null
            return true
        }
    }

    internal fun currentPendingCreateOperation(): PendingCreateOperation? =
        synchronized(pendingCreateLock) { pendingCreateOperation }

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onSortOrderChanged(order: InvoiceSortOrder) {
        _sortOrder.value = order
    }

    fun onPeriodSelected(period: CyclePeriod) {
        _localPeriodOverride.value = period
        if (!isSessionStillAuthoritative()) return
        viewModelScope.launch {
            if (isSessionStillAuthoritative()) {
                repository.updateSelectedPeriod(currentUserId, period)
            }
        }
    }

    fun saveInvoice(
        editingInvoiceId: String?,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        editBase: InvoiceEditBase? = null,
        onComplete: () -> Unit,
    ) {
        if (!isSessionStillAuthoritative()) return
        // Atomic single-flight admission BEFORE coroutine dispatch so rapid double-taps cannot race.
        if (!_isSaving.compareAndSet(false, true)) return
        val resolvedEditId = editBase?.invoiceId ?: editingInvoiceId?.takeIf { it.isNotBlank() }

        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    val result: Result<Any> = if (resolvedEditId == null) {
                        val activePendingOp: PendingCreateOperation = try {
                            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                                title = title,
                                amount = amount,
                                categories = categories,
                                lineItems = lineItems,
                                currencyCode = currencyCode,
                                customCurrencyLabel = customCurrencyLabel,
                                invoiceDateMs = invoiceDateMs,
                                hasReceiptPhoto = hasReceiptPhoto,
                                receiptPhotoUri = receiptPhotoUri,
                                notes = notes,
                            )
                            val validatedLines = InvoiceV2Codec.validateLineItemsForV2Write(validated.lineItems)
                            val submittedNormalized = repository.normalizeCreateIntent(validated, validatedLines)

                            synchronized(pendingCreateLock) {
                                val existing = pendingCreateOperation
                                val nextOp = if (existing != null) {
                                    // Preserve original pendingInvoiceId and immutable submittedIntent across retries.
                                    existing.copy(status = PendingCreateStatus.IN_FLIGHT)
                                } else {
                                    PendingCreateOperation(
                                        pendingInvoiceId = repository.generatePendingInvoiceId(currentUserId),
                                        submittedIntent = submittedNormalized,
                                        status = PendingCreateStatus.IN_FLIGHT,
                                    )
                                }
                                pendingCreateOperation = nextOp
                                nextOp
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isSessionStillAuthoritative()) {
                                _events.tryEmit("تعذر التحقق من بيانات الفاتورة قبل الحفظ")
                            }
                            return@launch
                        }

                        repository.addInvoice(
                            userId = currentUserId,
                            title = title,
                            amount = amount,
                            categories = categories,
                            hasReceiptPhoto = hasReceiptPhoto,
                            receiptPhotoUri = receiptPhotoUri,
                            notes = notes,
                            lineItems = lineItems,
                            invoiceDateMs = invoiceDateMs,
                            currencyCode = currencyCode,
                            customCurrencyLabel = customCurrencyLabel,
                            pendingInvoiceId = activePendingOp.pendingInvoiceId,
                        )
                    } else {
                        repository.updateInvoice(
                            userId = currentUserId,
                            invoiceId = resolvedEditId,
                            title = title,
                            amount = amount,
                            categories = categories,
                            hasReceiptPhoto = hasReceiptPhoto,
                            receiptPhotoUri = receiptPhotoUri,
                            notes = notes,
                            lineItems = lineItems,
                            invoiceDateMs = invoiceDateMs,
                            currencyCode = currencyCode,
                            customCurrencyLabel = customCurrencyLabel,
                            editBase = editBase,
                        )
                    }

                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    result.onSuccess {
                        if (resolvedEditId == null) {
                            synchronized(pendingCreateLock) {
                                pendingCreateOperation = null
                            }
                            _pendingCreateConflict.value = null
                        }
                        _events.tryEmit(
                            if (resolvedEditId == null) "تم حفظ الفاتورة بنجاح"
                            else "تم تحديث الفاتورة"
                        )
                        onComplete()
                    }.onFailure { err ->
                        if (resolvedEditId == null) {
                            synchronized(pendingCreateLock) {
                                val current = pendingCreateOperation
                                if (current != null) {
                                    val nextStatus = if (err is InvoiceConflictException) {
                                        PendingCreateStatus.CONFLICT_CONFIRMED
                                    } else {
                                        PendingCreateStatus.AMBIGUOUS
                                    }
                                    pendingCreateOperation = current.copy(status = nextStatus)
                                }
                            }
                            if (err is InvoiceConflictException) {
                                _pendingCreateConflict.value = err.message
                                    ?: "تم حفظ الفاتورة مسبقاً ببيانات مختلفة؛ افتح الفاتورة المحفوظة لتعديلها أو ابدأ فاتورة جديدة."
                            }
                        }
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة من جلسة أخرى؛ أعد فتحها قبل الحفظ"
                            is InvoiceAuthoritativeReadException -> err.message ?: "تعذر التحقق من حالة الحفظ على الخادم، حاول مرة أخرى"
                            is InvoiceDataIntegrityException -> "تعذر التحقق من بيانات الفاتورة قبل الحفظ"
                            else -> "تعذر حفظ الفاتورة، حاول مرة أخرى"
                        }
                        _events.tryEmit(message)
                    }
                } catch (e: CancellationException) {
                    if (resolvedEditId == null && isSessionStillAuthoritative()) {
                        synchronized(pendingCreateLock) {
                            val current = pendingCreateOperation
                            if (current != null && current.status == PendingCreateStatus.IN_FLIGHT) {
                                pendingCreateOperation = current.copy(status = PendingCreateStatus.AMBIGUOUS)
                            }
                        }
                    }
                    throw e
                } finally {
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            _isSaving.value = false
            throw t
        }
    }

    fun deleteInvoice(
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
        onComplete: () -> Unit,
    ) {
        if (!isSessionStillAuthoritative()) return
        if (!_isSaving.compareAndSet(false, true)) return
        val targetId = editBase?.invoiceId ?: invoiceId
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val result = repository.deleteInvoice(currentUserId, targetId, editBase = editBase)
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    result.onSuccess {
                        _events.tryEmit("تم حذف الفاتورة")
                        onComplete()
                    }.onFailure { err ->
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة من جلسة أخرى قبل الحذف"
                            is InvoiceAuthoritativeReadException -> err.message ?: "تعذر التحقق من حالة الفاتورة قبل الحذف"
                            else -> "تعذر حذف الفاتورة"
                        }
                        _events.tryEmit(message)
                    }
                } finally {
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            _isSaving.value = false
            throw t
        }
    }

    fun saveIncome(
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        onComplete: () -> Unit,
    ) {
        if (!isSessionStillAuthoritative()) return
        if (!_isSaving.compareAndSet(false, true)) return
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val result = repository.addIncome(
                        userId = currentUserId,
                        amount = amount,
                        periodType = periodType,
                        cycleLabel = cycleLabel,
                        cycleStartLabel = cycleStartLabel,
                        source = source,
                    )
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    result.onSuccess {
                        _localPeriodOverride.value = periodType
                        repository.updateSelectedPeriod(currentUserId, periodType)
                        _events.tryEmit("تمت إضافة الدخل وبدء الدورة الجديدة")
                        onComplete()
                    }.onFailure {
                        _events.tryEmit("تعذر حفظ سجل الدخل")
                    }
                } finally {
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            _isSaving.value = false
            throw t
        }
    }

    fun deleteIncome(incomeId: String) {
        if (!isSessionStillAuthoritative()) return
        viewModelScope.launch {
            if (!isSessionStillAuthoritative()) return@launch
            repository.deleteIncome(currentUserId, incomeId)
                .onSuccess {
                    if (isSessionStillAuthoritative()) {
                        _events.tryEmit("تم حذف سجل الدخل")
                    }
                }
                .onFailure {
                    if (isSessionStillAuthoritative()) {
                        _events.tryEmit("تعذر حذف سجل الدخل")
                    }
                }
        }
    }

    override fun onCleared() {
        invalidateSession()
        super.onCleared()
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
