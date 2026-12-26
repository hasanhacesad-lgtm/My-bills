package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.IncomeDataIntegrityException
import com.example.data.IncomeDeleteTarget
import com.example.data.IncomeRecord
import com.example.data.IncomeSaveOutcome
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
import com.example.data.PendingIncomeOperation
import com.example.data.PendingIncomeStatus
import com.example.data.StreamCoverageState
import com.example.data.TransientSyncException
import com.example.data.UserProfile
import com.example.ui.components.MainTab
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.Flow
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
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() },
) : ViewModel() {

    private data class TimeBoundarySnapshot(
        val nowMs: Long,
        val timeZoneId: String,
        val tick: Long = 0L,
    )

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOrder = MutableStateFlow(InvoiceSortOrder.NEWEST)
    val sortOrder: StateFlow<InvoiceSortOrder> = _sortOrder.asStateFlow()

    private val _localPeriodOverride = MutableStateFlow<CyclePeriod?>(null)
    private val periodSelectionSeq = AtomicLong(0L)
    @Volatile
    private var periodUpdateJob: Job? = null

    private val _timeBoundary = MutableStateFlow(
        TimeBoundarySnapshot(
            nowMs = clockMs(),
            timeZoneId = timeZoneProvider().id,
        )
    )

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _activeOperationOwner = MutableStateFlow<OperationOwnerToken?>(null)
    val activeOperationOwner: StateFlow<OperationOwnerToken?> = _activeOperationOwner.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val _retryTrigger = MutableStateFlow(0)

    private val sessionActive = AtomicBoolean(true)
    private val routeCounter = AtomicLong(0L)
    private val operationCounter = AtomicLong(0L)

    // Session-scoped route & immutable draft ownership (A01, A02, A12)
    private val _activeRoute = MutableStateFlow<AuthenticatedRoute>(
        AuthenticatedRoute.Main(MainTab.INVOICES)
    )
    val activeRoute: StateFlow<AuthenticatedRoute> = _activeRoute.asStateFlow()

    private val _invoiceEditorDraft = MutableStateFlow<InvoiceEditorDraftState?>(null)
    val invoiceEditorDraft: StateFlow<InvoiceEditorDraftState?> = _invoiceEditorDraft.asStateFlow()

    // Retained new-invoice draft kept across Back/reopen while a pending create operation is unresolved (A01/A03)
    @Volatile
    private var retainedPendingNewInvoiceDraft: InvoiceEditorDraftState? = null

    private val _incomeEntryDraft = MutableStateFlow(
        IncomeEntryDraftState(incomeRouteId = "income_1")
    )
    val incomeEntryDraft: StateFlow<IncomeEntryDraftState> = _incomeEntryDraft.asStateFlow()

    private val pendingCreateLock = Any()
    @Volatile
    private var pendingCreateOperation: PendingCreateOperation? = null

    private val _pendingCreateConflict = MutableStateFlow<String?>(null)
    val pendingCreateConflict: StateFlow<String?> = _pendingCreateConflict.asStateFlow()

    private val _pendingCreateConflictState = MutableStateFlow<PendingCreateConflictUiState?>(null)
    val pendingCreateConflictState: StateFlow<PendingCreateConflictUiState?> =
        _pendingCreateConflictState.asStateFlow()

    private val pendingIncomeLock = Any()
    @Volatile
    private var pendingIncomeOperation: PendingIncomeOperation? = null

    private val _pendingIncomeStatusState = MutableStateFlow<PendingIncomeStatusUiState?>(null)
    val pendingIncomeStatusState: StateFlow<PendingIncomeStatusUiState?> =
        _pendingIncomeStatusState.asStateFlow()

    init {
        viewModelScope.launch {
            if (isSessionStillAuthoritative()) {
                repository.ensureWorkspaceInitialized(currentUserId)
            }
        }
    }

    private fun nextRouteId(prefix: String): String =
        "${prefix}_${routeCounter.incrementAndGet()}"

    private fun isSessionStillAuthoritative(): Boolean =
        sessionActive.get() && repository.isCurrentUser(currentUserId)

    fun invalidateSession() {
        if (sessionActive.compareAndSet(true, false)) {
            synchronized(pendingCreateLock) {
                pendingCreateOperation = null
            }
            synchronized(pendingIncomeLock) {
                pendingIncomeOperation = null
            }
            retainedPendingNewInvoiceDraft = null
            _pendingCreateConflict.value = null
            _pendingCreateConflictState.value = null
            _pendingIncomeStatusState.value = null
            _invoiceEditorDraft.value = null
            _incomeEntryDraft.value = IncomeEntryDraftState(incomeRouteId = "income_disposed")
            _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
            _activeOperationOwner.value = null
            _isSaving.value = false
            periodUpdateJob?.cancel()
            periodUpdateJob = null
            repository.clearSessionCache()
            viewModelScope.coroutineContext.cancelChildren()
        }
    }

    /**
     * Re-evaluates time-window boundaries (today/week/month/cycles) against the current
     * clock & timezone WITHOUT issuing any Firestore queries (A09).
     */
    fun refreshTimeBoundary() {
        if (!isSessionStillAuthoritative()) return
        val current = _timeBoundary.value
        val now = clockMs()
        val tzId = timeZoneProvider().id
        _timeBoundary.value = TimeBoundarySnapshot(
            nowMs = now,
            timeZoneId = tzId,
            tick = current.tick + 1L,
        )
    }

    fun millisUntilNextLocalMidnight(): Long {
        val now = clockMs()
        val tz = timeZoneProvider()
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 50)
        }
        return (cal.timeInMillis - now).coerceAtLeast(1_000L)
    }

    fun currentTimeMs(): Long = clockMs()

    fun currentTimeZone(): TimeZone = timeZoneProvider()

    private data class VerifiedDashboardInputs(
        val invoices: List<Invoice>,
        val incomes: List<IncomeRecord>,
        val profile: UserProfile?,
    )

    private data class ProjectionControls(
        val query: String,
        val sort: InvoiceSortOrder,
        val localPeriod: CyclePeriod?,
        val timeBoundary: TimeBoundarySnapshot,
    )

    private fun resolveProfilePeriodStrict(profile: UserProfile?): CyclePeriod {
        if (profile == null) {
            // Default to MONTHLY ONLY when server authoritatively confirms profile is absent (A10).
            return CyclePeriod.MONTHLY
        }
        return CyclePeriod.fromWireStrict(profile.selectedPeriod)
            ?: throw IncomeDataIntegrityException(profile.id.ifBlank { currentUserId }, "profile_invalid_selected_period")
    }

    private fun observeSessionData(): Flow<FawateeriUiState> {
        val dataStreamsFlow = combine(
            repository.observeInvoicesWithCoverage(currentUserId),
            repository.observeIncomesWithCoverage(currentUserId),
            repository.observeUserProfileWithCoverage(currentUserId),
        ) { invoiceObservation, incomeObservation, profileObservation ->
            Triple(invoiceObservation, incomeObservation, profileObservation)
        }

        val controlsFlow = combine(
            _searchQuery,
            _sortOrder,
            _localPeriodOverride,
            _timeBoundary,
        ) { query, sort, localPeriod, boundary ->
            ProjectionControls(
                query = query,
                sort = sort,
                localPeriod = localPeriod,
                timeBoundary = boundary,
            )
        }

        return flow {
            if (!isSessionStillAuthoritative()) return@flow
            emit(FawateeriUiState.Loading)
            var lastConfirmedInputs: VerifiedDashboardInputs? = null

            combine(
                dataStreamsFlow,
                controlsFlow,
            ) { (invoiceObs, incomeObs, profileObs), controls ->
                if (!isSessionStillAuthoritative()) {
                    throw CancellationException("Session invalidated")
                }
                val allConfirmed =
                    invoiceObs.coverageState == StreamCoverageState.CONFIRMED &&
                        incomeObs.coverageState == StreamCoverageState.CONFIRMED &&
                        profileObs.coverageState == StreamCoverageState.CONFIRMED

                val evalNowMs = controls.timeBoundary.nowMs
                val evalTz = TimeZone.getTimeZone(controls.timeBoundary.timeZoneId)

                if (allConfirmed) {
                    val confirmed = VerifiedDashboardInputs(
                        invoices = invoiceObs.invoices,
                        incomes = incomeObs.incomes,
                        profile = profileObs.profile,
                    )
                    lastConfirmedInputs = confirmed
                    val activePeriod = controls.localPeriod ?: resolveProfilePeriodStrict(confirmed.profile)
                    val projected = DashboardProjection.project(
                        invoices = confirmed.invoices,
                        incomes = confirmed.incomes,
                        period = activePeriod,
                        query = controls.query,
                        sortOrder = controls.sort,
                        nowMs = evalNowMs,
                        timeZone = evalTz,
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
                        val activePeriod = controls.localPeriod ?: resolveProfilePeriodStrict(priorConfirmed.profile)
                        val projected = DashboardProjection.project(
                            invoices = priorConfirmed.invoices,
                            incomes = priorConfirmed.incomes,
                            period = activePeriod,
                            query = controls.query,
                            sortOrder = controls.sort,
                            nowMs = evalNowMs,
                            timeZone = evalTz,
                        )
                        val warningMessage = invoiceObs.transientSyncWarning
                            ?: incomeObs.transientSyncWarning
                            ?: profileObs.transientSyncWarning
                            ?: FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE
                        FawateeriUiState.Success(
                            data = projected,
                            isStaleUpdating = true,
                            syncStatusMessage = warningMessage,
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
        is IncomeDataIntegrityException -> "تعذر التحقق من سلامة بيانات الدخل أو الإعدادات. حاول إعادة التحميل."
        is InvoiceArithmeticOverflowException -> "تجاوز إجمالي الفواتير الحد الحسابي المسموح به."
        is TransientSyncException -> "تعذر إكمال المزامنة مؤقتاً. تحقق من الاتصال وحاول مرة أخرى."
        else -> "تعذر تحميل بياناتك. تحقق من الاتصال وحاول مرة أخرى."
    }

    fun retry() {
        repository.clearSessionCache()
        refreshTimeBoundary()
        _retryTrigger.value += 1
    }

    // --- Session-scoped navigation & draft management (A01, A02, A03) ---

    fun selectMainTab(tab: MainTab) {
        if (!isSessionStillAuthoritative()) return
        _activeRoute.value = AuthenticatedRoute.Main(tab)
    }

    fun openNewInvoiceEditor() {
        if (!isSessionStillAuthoritative()) return
        beginNewInvoiceSession()
        val hasPendingCreate = synchronized(pendingCreateLock) { pendingCreateOperation != null }
        val existingRetained = retainedPendingNewInvoiceDraft
        val draft = if (hasPendingCreate && existingRetained != null && !existingRetained.isEditingExisting) {
            // Reopening after Back while a pending create is IN_FLIGHT/AMBIGUOUS/CONFLICT_CONFIRMED
            // restores the exact same draft & operation identity (A01/A03).
            existingRetained
        } else {
            val fresh = InvoiceEditorDraftState.createNew(
                editorRouteId = nextRouteId("inv_new"),
                nowMs = clockMs(),
            )
            if (!hasPendingCreate) {
                retainedPendingNewInvoiceDraft = null
            }
            fresh
        }
        _invoiceEditorDraft.value = draft
        _activeRoute.value = AuthenticatedRoute.InvoiceEditor(
            editorRouteId = draft.editorRouteId,
            editingInvoiceId = null,
        )
    }

    fun openExistingInvoiceEditor(invoice: Invoice) {
        if (!isSessionStillAuthoritative()) return
        val base = invoice.toEditBase()
        val draft = InvoiceEditorDraftState.fromExisting(
            editorRouteId = nextRouteId("inv_edit_${base.invoiceId}"),
            invoice = invoice,
            editBase = base,
            fallbackNowMs = clockMs(),
        )
        _invoiceEditorDraft.value = draft
        _activeRoute.value = AuthenticatedRoute.InvoiceEditor(
            editorRouteId = draft.editorRouteId,
            editingInvoiceId = base.invoiceId,
        )
    }

    /**
     * Safe A03 conflict resolution action: opens the server-confirmed saved invoice
     * matching [invoiceId] in edit mode and clears the superseded pending-create state.
     */
    fun openConflictedSavedInvoice(invoiceId: String? = null): Boolean {
        if (!isSessionStillAuthoritative() || _isSaving.value) return false
        val targetId = invoiceId ?: _pendingCreateConflictState.value?.confirmedExistingInvoiceId ?: return false
        val successState = uiState.value as? FawateeriUiState.Success ?: return false
        val savedInvoice = successState.data.allInvoices.firstOrNull { it.id == targetId } ?: run {
            _events.tryEmit("الفاتورة المحفوظة غير متوفرة حالياً في القائمة؛ أعد المحاولة بعد تحديث البيانات.")
            return false
        }
        synchronized(pendingCreateLock) {
            pendingCreateOperation = null
        }
        retainedPendingNewInvoiceDraft = null
        _pendingCreateConflict.value = null
        _pendingCreateConflictState.value = null
        openExistingInvoiceEditor(savedInvoice)
        return true
    }

    fun updateInvoiceEditorDraft(
        expectedRouteId: String? = null,
        transform: (InvoiceEditorDraftState) -> InvoiceEditorDraftState,
    ) {
        if (!isSessionStillAuthoritative()) return
        val current = _invoiceEditorDraft.value ?: return
        if (expectedRouteId != null && current.editorRouteId != expectedRouteId) return
        // Block silent draft mutation while an in-flight save/delete owns this exact route (A02).
        val owner = _activeOperationOwner.value
        if (_isSaving.value && owner != null && owner.routeOwnerId == current.editorRouteId) return
        val updated = transform(current)
        if (updated != current) {
            val versioned = if (updated.draftVersion == current.draftVersion) {
                updated.copy(draftVersion = current.draftVersion + 1L)
            } else {
                updated
            }
            _invoiceEditorDraft.value = versioned
            if (!versioned.isEditingExisting) {
                val hasPending = synchronized(pendingCreateLock) { pendingCreateOperation != null }
                if (hasPending) {
                    retainedPendingNewInvoiceDraft = versioned
                }
            }
        }
    }

    fun navigateBackFromInvoiceEditor() {
        if (!isSessionStillAuthoritative()) return
        val current = _invoiceEditorDraft.value
        if (current != null && !current.isEditingExisting) {
            val hasPending = synchronized(pendingCreateLock) { pendingCreateOperation != null }
            if (hasPending) {
                // Preserve exact pending draft across Back/reopen until resolved (A01/A03).
                retainedPendingNewInvoiceDraft = current
            } else {
                clearPendingCreateSession()
                retainedPendingNewInvoiceDraft = null
            }
        }
        _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
    }

    fun openIncomeEntry(defaultPeriod: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val hasPending = synchronized(pendingIncomeLock) { pendingIncomeOperation != null }
        val nextDraft = if (hasPending || current.amountText.isNotEmpty() || current.periodTouchedByUser) {
            current
        } else {
            current.copy(
                incomeRouteId = nextRouteId("income"),
                period = defaultPeriod,
            )
        }
        _incomeEntryDraft.value = nextDraft
        _activeRoute.value = AuthenticatedRoute.IncomeEntry(nextDraft.incomeRouteId)
    }

    fun updateIncomeDraftAmount(amountText: String) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val owner = _activeOperationOwner.value
        if (_isSaving.value && owner != null && owner.routeOwnerId == current.incomeRouteId) return
        _incomeEntryDraft.value = current.copy(
            amountText = amountText,
            draftVersion = current.draftVersion + 1L,
        )
    }

    fun updateIncomeDraftPeriod(period: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val owner = _activeOperationOwner.value
        if (_isSaving.value && owner != null && owner.routeOwnerId == current.incomeRouteId) return
        _incomeEntryDraft.value = current.copy(
            period = period,
            periodTouchedByUser = true,
            draftVersion = current.draftVersion + 1L,
        )
    }

    fun navigateBackFromIncomeEntry() {
        if (!isSessionStillAuthoritative()) return
        _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
    }

    fun beginNewInvoiceSession() {
        // Preserve any unresolved IN_FLIGHT, AMBIGUOUS, or CONFLICT_CONFIRMED pending create identity
        // within the same authenticated session so Back/reopen cannot silently mint a duplicate invoice.
        synchronized(pendingCreateLock) {
            if (pendingCreateOperation == null) {
                _pendingCreateConflict.value = null
                _pendingCreateConflictState.value = null
            }
        }
    }

    fun clearPendingCreateSession() {
        // Never discard an unresolved IN_FLIGHT, AMBIGUOUS, or CONFLICT_CONFIRMED create operation on Back.
        synchronized(pendingCreateLock) {
            if (pendingCreateOperation == null) {
                _pendingCreateConflict.value = null
                _pendingCreateConflictState.value = null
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
            retainedPendingNewInvoiceDraft = null
            _pendingCreateConflict.value = null
            _pendingCreateConflictState.value = null
            return true
        }
    }

    internal fun currentPendingCreateOperation(): PendingCreateOperation? =
        synchronized(pendingCreateLock) { pendingCreateOperation }

    internal fun currentPendingIncomeOperation(): PendingIncomeOperation? =
        synchronized(pendingIncomeLock) { pendingIncomeOperation }

    fun resolvePendingIncomeConflictAsNew(): Boolean {
        if (_isSaving.value) return false
        synchronized(pendingIncomeLock) {
            val current = pendingIncomeOperation ?: return false
            if (current.status != PendingIncomeStatus.CONFLICT_CONFIRMED) return false
            pendingIncomeOperation = null
            _pendingIncomeStatusState.value = null
            _incomeEntryDraft.value = _incomeEntryDraft.value.copy(
                intendedRecordedAtMs = null,
                draftVersion = _incomeEntryDraft.value.draftVersion + 1L,
            )
            return true
        }
    }

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onSortOrderChanged(order: InvoiceSortOrder) {
        _sortOrder.value = order
    }

    fun onPeriodSelected(period: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val reqSeq = periodSelectionSeq.incrementAndGet()
        _localPeriodOverride.value = period
        // Cancel any superseded in-flight period write so an older slow request cannot clobber the newer choice (A10).
        periodUpdateJob?.cancel()
        periodUpdateJob = viewModelScope.launch {
            if (!isSessionStillAuthoritative()) return@launch
            val result = repository.updateSelectedPeriod(currentUserId, period)
            if (!isSessionStillAuthoritative()) return@launch
            // Ignore stale older period selection responses if user already selected a newer period (A10).
            if (periodSelectionSeq.get() != reqSeq) return@launch
            result.onFailure {
                _localPeriodOverride.value = null
                _events.tryEmit("تعذر حفظ الفترة المختارة، حاول مرة أخرى")
            }
        }
    }

    private fun shouldRouteBackOnCompletion(ownerToken: OperationOwnerToken?): Boolean {
        if (!isSessionStillAuthoritative()) return false
        if (ownerToken == null) return true
        return when (val route = _activeRoute.value) {
            is AuthenticatedRoute.InvoiceEditor -> {
                val draft = _invoiceEditorDraft.value
                route.editorRouteId == ownerToken.routeOwnerId &&
                    (draft == null || draft.draftVersion == ownerToken.submittedDraftVersion)
            }
            is AuthenticatedRoute.IncomeEntry -> {
                val draft = _incomeEntryDraft.value
                route.incomeRouteId == ownerToken.routeOwnerId &&
                    draft.draftVersion == ownerToken.submittedDraftVersion
            }
            is AuthenticatedRoute.Main -> false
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
        routeOwnerId: String? = null,
        submittedDraftVersion: Long = 0L,
        onCommittedReceiptCleanup: ((oldCommittedRef: String?, newCommittedRef: String?) -> Unit)? = null,
        onComplete: () -> Unit = {},
    ) {
        if (!isSessionStillAuthoritative()) return
        // Atomic single-flight admission BEFORE coroutine dispatch so rapid double-taps cannot race.
        if (!_isSaving.compareAndSet(false, true)) return
        val resolvedEditId = editBase?.invoiceId ?: editingInvoiceId?.takeIf { it.isNotBlank() }
        val opId = operationCounter.incrementAndGet()
        val ownerToken = routeOwnerId?.let {
            OperationOwnerToken(
                operationId = opId,
                routeOwnerId = it,
                submittedDraftVersion = submittedDraftVersion,
            )
        }
        _activeOperationOwner.value = ownerToken

        // Snapshot current new-invoice draft immediately before launch so Back during in-flight retains it.
        val draftSnapshotAtStart = _invoiceEditorDraft.value
        val previousCommittedReceiptRef = draftSnapshotAtStart?.committedReceiptRef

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
                                    // Preserve original pendingInvoiceId and immutable submittedIntent across retries (A03).
                                    existing.copy(status = PendingCreateStatus.IN_FLIGHT)
                                } else {
                                    PendingCreateOperation(
                                        pendingInvoiceId = repository.generatePendingInvoiceId(currentUserId),
                                        submittedIntent = submittedNormalized,
                                        status = PendingCreateStatus.IN_FLIGHT,
                                    )
                                }
                                pendingCreateOperation = nextOp
                                if (draftSnapshotAtStart != null && !draftSnapshotAtStart.isEditingExisting) {
                                    retainedPendingNewInvoiceDraft = draftSnapshotAtStart
                                }
                                nextOp
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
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
                            expectedSubmittedIntent = activePendingOp.submittedIntent,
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
                            retainedPendingNewInvoiceDraft = null
                            _pendingCreateConflict.value = null
                            _pendingCreateConflictState.value = null
                        }
                        val nextCommittedRef = if (hasReceiptPhoto) receiptPhotoUri else null
                        onCommittedReceiptCleanup?.invoke(previousCommittedReceiptRef, nextCommittedRef)
                        _events.tryEmit(
                            if (resolvedEditId == null) "تم حفظ الفاتورة بنجاح"
                            else "تم تحديث الفاتورة"
                        )
                        // A02: Only navigate/invoke completion if this exact route still owns the editor
                        // and no newer edits superseded the submitted snapshot.
                        if (shouldRouteBackOnCompletion(ownerToken)) {
                            if (ownerToken != null) {
                                _invoiceEditorDraft.value = null
                                _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                            }
                            onComplete()
                        }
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
                                    pendingCreateOperation = current.copy(
                                        status = nextStatus,
                                        confirmedExistingInvoiceId = (err as? InvoiceConflictException)?.existingInvoiceId
                                            ?: current.confirmedExistingInvoiceId,
                                        confirmedAbsentModifiedDraft = err is InvoiceConflictException &&
                                            err.existingInvoiceId == null,
                                    )
                                }
                            }
                            if (err is InvoiceConflictException) {
                                val conflictMsg = err.message
                                    ?: "تم حفظ الفاتورة مسبقاً ببيانات مختلفة؛ افتح الفاتورة المحفوظة لتعديلها أو ابدأ فاتورة جديدة."
                                _pendingCreateConflict.value = conflictMsg
                                _pendingCreateConflictState.value = PendingCreateConflictUiState(
                                    message = conflictMsg,
                                    confirmedExistingInvoiceId = err.existingInvoiceId,
                                    canRetryOriginalImmutable = err.existingInvoiceId == null,
                                )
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
                    if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                        _activeOperationOwner.value = null
                    }
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                _activeOperationOwner.value = null
            }
            _isSaving.value = false
            throw t
        }
    }

    fun deleteInvoice(
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
        routeOwnerId: String? = null,
        submittedDraftVersion: Long = 0L,
        onDeletedReceiptCleanup: ((committedRef: String?) -> Unit)? = null,
        onComplete: () -> Unit = {},
    ) {
        if (!isSessionStillAuthoritative()) return
        if (!_isSaving.compareAndSet(false, true)) return
        val targetId = editBase?.invoiceId ?: invoiceId
        val opId = operationCounter.incrementAndGet()
        val ownerToken = routeOwnerId?.let {
            OperationOwnerToken(
                operationId = opId,
                routeOwnerId = it,
                submittedDraftVersion = submittedDraftVersion,
            )
        }
        _activeOperationOwner.value = ownerToken
        val committedReceiptRef = _invoiceEditorDraft.value?.committedReceiptRef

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
                        onDeletedReceiptCleanup?.invoke(committedReceiptRef)
                        _events.tryEmit("تم حذف الفاتورة")
                        if (shouldRouteBackOnCompletion(ownerToken)) {
                            if (ownerToken != null) {
                                _invoiceEditorDraft.value = null
                                _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                            }
                            onComplete()
                        }
                    }.onFailure { err ->
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة من جلسة أخرى قبل الحذف"
                            is InvoiceAuthoritativeReadException -> err.message ?: "تعذر التحقق من حالة الفاتورة قبل الحذف"
                            else -> "تعذر حذف الفاتورة"
                        }
                        _events.tryEmit(message)
                    }
                } finally {
                    if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                        _activeOperationOwner.value = null
                    }
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                _activeOperationOwner.value = null
            }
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
        recordedAtMs: Long? = null,
        routeOwnerId: String? = null,
        submittedDraftVersion: Long = 0L,
        onComplete: () -> Unit = {},
    ) {
        if (!isSessionStillAuthoritative()) return
        if (!_isSaving.compareAndSet(false, true)) return
        val opId = operationCounter.incrementAndGet()
        val ownerToken = routeOwnerId?.let {
            OperationOwnerToken(
                operationId = opId,
                routeOwnerId = it,
                submittedDraftVersion = submittedDraftVersion,
            )
        }
        _activeOperationOwner.value = ownerToken

        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    val existingOp = synchronized(pendingIncomeLock) { pendingIncomeOperation }
                    // If income was already confirmed on server and only period preference failed,
                    // retry ONLY the period update without creating a second income (A04).
                    if (existingOp != null && existingOp.status == PendingIncomeStatus.INCOME_CONFIRMED_PREF_FAILED) {
                        val prefRes = repository.updateSelectedPeriod(
                            currentUserId,
                            existingOp.submittedIntent.periodType,
                        )
                        if (!isSessionStillAuthoritative()) {
                            invalidateSession()
                            return@launch
                        }
                        prefRes.onSuccess {
                            synchronized(pendingIncomeLock) { pendingIncomeOperation = null }
                            _pendingIncomeStatusState.value = null
                            periodSelectionSeq.incrementAndGet()
                            _localPeriodOverride.value = existingOp.submittedIntent.periodType
                            _incomeEntryDraft.value = IncomeEntryDraftState(
                                incomeRouteId = nextRouteId("income"),
                                period = existingOp.submittedIntent.periodType,
                            )
                            _events.tryEmit("تمت إضافة الدخل وتحديث الدورة المختارة")
                            if (shouldRouteBackOnCompletion(ownerToken)) {
                                if (ownerToken != null) {
                                    _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                                }
                                onComplete()
                            }
                        }.onFailure {
                            _events.tryEmit("تم حفظ الدخل مسبقاً، وما زال تحديث الدورة المختارة متعذراً؛ حاول مرة أخرى.")
                        }
                        return@launch
                    }

                    val activePendingOp: PendingIncomeOperation = try {
                        val effectiveRecordedAtMs = existingOp?.submittedIntent?.recordedAtMs
                            ?: recordedAtMs
                            ?: _incomeEntryDraft.value.intendedRecordedAtMs
                            ?: clockMs()
                        val normalizedIntent = repository.normalizeIncomeCreateIntent(
                            amount = amount,
                            periodType = periodType,
                            cycleLabel = cycleLabel,
                            cycleStartLabel = cycleStartLabel,
                            source = source,
                            recordedAtMs = effectiveRecordedAtMs,
                        )
                        synchronized(pendingIncomeLock) {
                            val current = pendingIncomeOperation
                            val nextOp = if (current != null) {
                                current.copy(status = PendingIncomeStatus.IN_FLIGHT)
                            } else {
                                PendingIncomeOperation(
                                    pendingIncomeId = repository.generatePendingIncomeId(currentUserId),
                                    submittedIntent = normalizedIntent,
                                    status = PendingIncomeStatus.IN_FLIGHT,
                                )
                            }
                            pendingIncomeOperation = nextOp
                            if (_incomeEntryDraft.value.intendedRecordedAtMs == null) {
                                _incomeEntryDraft.value = _incomeEntryDraft.value.copy(
                                    intendedRecordedAtMs = nextOp.submittedIntent.recordedAtMs,
                                )
                            }
                            nextOp
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (isSessionStillAuthoritative()) {
                            _events.tryEmit("يرجى التحقق من مبلغ الدخل وبيانات الدورة قبل الحفظ")
                        }
                        return@launch
                    }

                    val result = repository.addIncomeWithPeriod(
                        userId = currentUserId,
                        amount = amount,
                        periodType = periodType,
                        cycleLabel = cycleLabel,
                        cycleStartLabel = cycleStartLabel,
                        source = source,
                        recordedAtMs = activePendingOp.submittedIntent.recordedAtMs,
                        pendingIncomeId = activePendingOp.pendingIncomeId,
                        expectedSubmittedIntent = activePendingOp.submittedIntent,
                    )

                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    result.onSuccess { outcome ->
                        when (outcome) {
                            is IncomeSaveOutcome.FullSuccess -> {
                                synchronized(pendingIncomeLock) { pendingIncomeOperation = null }
                                _pendingIncomeStatusState.value = null
                                periodSelectionSeq.incrementAndGet()
                                _localPeriodOverride.value = periodType
                                _incomeEntryDraft.value = IncomeEntryDraftState(
                                    incomeRouteId = nextRouteId("income"),
                                    period = periodType,
                                )
                                _events.tryEmit("تمت إضافة الدخل وبدء الدورة الجديدة")
                                if (shouldRouteBackOnCompletion(ownerToken)) {
                                    if (ownerToken != null) {
                                        _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                                    }
                                    onComplete()
                                }
                            }
                            is IncomeSaveOutcome.IncomeSavedPeriodUpdateFailed -> {
                                synchronized(pendingIncomeLock) {
                                    val current = pendingIncomeOperation
                                    if (current != null) {
                                        pendingIncomeOperation = current.copy(
                                            status = PendingIncomeStatus.INCOME_CONFIRMED_PREF_FAILED,
                                        )
                                    }
                                }
                                val partialMsg =
                                    "تم حفظ الدخل بنجاح، لكن تعذر تحديث الدورة المختارة؛ أعد المحاولة لتحديث الدورة فقط دون تكرار الدخل."
                                _pendingIncomeStatusState.value = PendingIncomeStatusUiState(
                                    message = partialMsg,
                                    canRetryPreferenceOnly = true,
                                    canStartNewIncome = false,
                                )
                                _events.tryEmit(partialMsg)
                            }
                        }
                    }.onFailure { err ->
                        synchronized(pendingIncomeLock) {
                            val current = pendingIncomeOperation
                            if (current != null) {
                                val nextStatus = if (err is InvoiceConflictException) {
                                    PendingIncomeStatus.CONFLICT_CONFIRMED
                                } else {
                                    PendingIncomeStatus.AMBIGUOUS
                                }
                                pendingIncomeOperation = current.copy(status = nextStatus)
                            }
                        }
                        if (err is InvoiceConflictException) {
                            val msg = err.message ?: "تم حفظ سجل دخل مسبقاً ببيانات مختلفة؛ ابدأ عملية جديدة."
                            _pendingIncomeStatusState.value = PendingIncomeStatusUiState(
                                message = msg,
                                canRetryPreferenceOnly = false,
                                canStartNewIncome = true,
                            )
                        }
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تعارض في عملية حفظ الدخل"
                            is InvoiceAuthoritativeReadException -> err.message ?: "تعذر التحقق من حفظ الدخل على الخادم، حاول مرة أخرى"
                            is IncomeDataIntegrityException -> "تعذر التحقق من سلامة سجل الدخل"
                            else -> "تعذر حفظ سجل الدخل"
                        }
                        _events.tryEmit(message)
                    }
                } catch (e: CancellationException) {
                    if (isSessionStillAuthoritative()) {
                        synchronized(pendingIncomeLock) {
                            val current = pendingIncomeOperation
                            if (current != null && current.status == PendingIncomeStatus.IN_FLIGHT) {
                                pendingIncomeOperation = current.copy(status = PendingIncomeStatus.AMBIGUOUS)
                            }
                        }
                    }
                    throw e
                } finally {
                    if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                        _activeOperationOwner.value = null
                    }
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            if (_activeOperationOwner.value?.operationId == opId || ownerToken == null) {
                _activeOperationOwner.value = null
            }
            _isSaving.value = false
            throw t
        }
    }

    fun retryPendingIncomePreferenceOnly(onComplete: () -> Unit = {}) {
        val current = synchronized(pendingIncomeLock) { pendingIncomeOperation } ?: return
        if (current.status != PendingIncomeStatus.INCOME_CONFIRMED_PREF_FAILED) return
        val draft = _incomeEntryDraft.value
        val activeIncomeRouteId = (_activeRoute.value as? AuthenticatedRoute.IncomeEntry)?.incomeRouteId
        saveIncome(
            amount = InvoiceDraftLogic.minorUnitsToDouble(current.submittedIntent.amountMinor),
            periodType = current.submittedIntent.periodType,
            cycleLabel = current.submittedIntent.cycleLabel,
            cycleStartLabel = current.submittedIntent.cycleStartLabel,
            source = current.submittedIntent.source,
            recordedAtMs = current.submittedIntent.recordedAtMs,
            routeOwnerId = activeIncomeRouteId,
            submittedDraftVersion = draft.draftVersion,
            onComplete = onComplete,
        )
    }

    fun deleteIncome(
        incomeId: String,
        expectedTarget: IncomeDeleteTarget? = null,
        onComplete: () -> Unit = {},
    ) {
        if (!isSessionStillAuthoritative()) return
        // Single-flight admission prevents duplicate delete taps racing (A05).
        if (!_isSaving.compareAndSet(false, true)) return
        val opId = operationCounter.incrementAndGet()
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val result = repository.deleteIncome(
                        userId = currentUserId,
                        incomeId = incomeId,
                        expectedTarget = expectedTarget,
                    )
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    result.onSuccess {
                        _events.tryEmit("تم حذف سجل الدخل")
                        onComplete()
                    }.onFailure { err ->
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تغيّر سجل الدخل من جلسة أخرى قبل الحذف"
                            is InvoiceAuthoritativeReadException -> err.message ?: "تعذر التحقق من سجل الدخل قبل الحذف"
                            else -> "تعذر حذف سجل الدخل"
                        }
                        _events.tryEmit(message)
                    }
                } finally {
                    if (_activeOperationOwner.value?.operationId == opId) {
                        _activeOperationOwner.value = null
                    }
                    _isSaving.value = false
                }
            }
        } catch (t: Throwable) {
            _isSaving.value = false
            throw t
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
