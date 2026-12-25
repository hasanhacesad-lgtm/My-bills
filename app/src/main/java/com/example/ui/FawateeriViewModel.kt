package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.InvoiceArithmeticOverflowException
import com.example.data.InvoiceCategory
import com.example.data.InvoiceConflictException
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDataIntegrityException
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

sealed interface FawateeriUiState {
    data object Loading : FawateeriUiState
    data class Error(val message: String) : FawateeriUiState
    data class Success(
        val data: DashboardData,
        val isStaleUpdating: Boolean = false,
    ) : FawateeriUiState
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

    @Volatile
    private var pendingCreateInvoiceId: String? = null

    init {
        viewModelScope.launch {
            repository.ensureWorkspaceInitialized(currentUserId)
        }
    }

    private fun observeSessionData(): kotlinx.coroutines.flow.Flow<FawateeriUiState> {
        val profileFlow = repository.observeUserProfile(currentUserId)
            .catch { error ->
                unwrapOrThrowCancellation(error)
                emit(null)
            }

        val dataStreamsFlow = combine(
            repository.observeInvoicesWithCoverage(currentUserId),
            repository.observeIncomes(currentUserId),
            profileFlow,
        ) { invoiceObservation, incomes, profile ->
            Triple(invoiceObservation, incomes, profile)
        }

        val filterStateFlow = combine(
            _searchQuery,
            _sortOrder,
            _localPeriodOverride,
        ) { query, sort, localPeriod ->
            Triple(query, sort, localPeriod)
        }

        return flow {
            emit(FawateeriUiState.Loading)
            combine(
                dataStreamsFlow,
                filterStateFlow,
            ) { (observation, incomes, profile), (query, sort, localPeriod) ->
                val activePeriod = localPeriod
                    ?: CyclePeriod.fromWire(profile?.selectedPeriod)
                val projected = DashboardProjection.project(
                    invoices = observation.invoices,
                    incomes = incomes,
                    period = activePeriod,
                    query = query,
                    sortOrder = sort,
                )
                FawateeriUiState.Success(
                    data = projected,
                    isStaleUpdating = observation.isStaleUpdating || !observation.coverageComplete,
                ) as FawateeriUiState
            }
                .catch { error ->
                    val rootError = unwrapOrThrowCancellation(error)
                    emit(FawateeriUiState.Error(mapReadErrorMessage(rootError)))
                }
                .collect { state ->
                    emit(state)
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
        pendingCreateInvoiceId = null
    }

    fun clearPendingCreateSession() {
        pendingCreateInvoiceId = null
    }

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onSortOrderChanged(order: InvoiceSortOrder) {
        _sortOrder.value = order
    }

    fun onPeriodSelected(period: CyclePeriod) {
        _localPeriodOverride.value = period
        viewModelScope.launch {
            repository.updateSelectedPeriod(currentUserId, period)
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
        if (_isSaving.value) return
        val resolvedEditId = editBase?.invoiceId ?: editingInvoiceId?.takeIf { it.isNotBlank() }

        viewModelScope.launch {
            _isSaving.value = true
            try {
                val result: Result<Any> = if (resolvedEditId == null) {
                    val stablePendingId = pendingCreateInvoiceId
                        ?: repository.generatePendingInvoiceId(currentUserId).also {
                            pendingCreateInvoiceId = it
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
                        pendingInvoiceId = stablePendingId,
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

                result.onSuccess {
                    if (resolvedEditId == null) {
                        pendingCreateInvoiceId = null
                    }
                    _events.tryEmit(
                        if (resolvedEditId == null) "تم حفظ الفاتورة بنجاح"
                        else "تم تحديث الفاتورة"
                    )
                    onComplete()
                }.onFailure { err ->
                    val message = when (err) {
                        is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة من جلسة أخرى؛ أعد فتحها قبل الحفظ"
                        is InvoiceDataIntegrityException -> "تعذر التحقق من بيانات الفاتورة قبل الحفظ"
                        else -> "تعذر حفظ الفاتورة، حاول مرة أخرى"
                    }
                    _events.tryEmit(message)
                }
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun deleteInvoice(
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
        onComplete: () -> Unit,
    ) {
        if (_isSaving.value) return
        val targetId = editBase?.invoiceId ?: invoiceId
        viewModelScope.launch {
            _isSaving.value = true
            try {
                val result = repository.deleteInvoice(currentUserId, targetId, editBase = editBase)
                result.onSuccess {
                    _events.tryEmit("تم حذف الفاتورة")
                    onComplete()
                }.onFailure { err ->
                    val message = when (err) {
                        is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة من جلسة أخرى قبل الحذف"
                        else -> "تعذر حذف الفاتورة"
                    }
                    _events.tryEmit(message)
                }
            } finally {
                _isSaving.value = false
            }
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
        if (_isSaving.value) return
        viewModelScope.launch {
            _isSaving.value = true
            try {
                val result = repository.addIncome(
                    userId = currentUserId,
                    amount = amount,
                    periodType = periodType,
                    cycleLabel = cycleLabel,
                    cycleStartLabel = cycleStartLabel,
                    source = source,
                )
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
    }

    fun deleteIncome(incomeId: String) {
        viewModelScope.launch {
            repository.deleteIncome(currentUserId, incomeId)
                .onSuccess { _events.tryEmit("تم حذف سجل الدخل") }
                .onFailure { _events.tryEmit("تعذر حذف سجل الدخل") }
        }
    }

    override fun onCleared() {
        repository.clearSessionCache()
        super.onCleared()
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
