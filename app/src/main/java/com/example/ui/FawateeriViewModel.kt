package com.example.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.DashboardProjection
import com.example.data.DraftLineItem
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
import com.example.data.LedgerRepository
import com.example.data.PendingCreateOperation
import com.example.data.PendingCreateStatus
import com.example.data.PendingIncomeOperation
import com.example.data.PendingIncomeStatus
import com.example.data.ReceiptAttachmentStore
import com.example.data.StreamCoverageState
import com.example.data.TransientSyncException
import com.example.data.UserProfile
import com.example.data.local.LocalDraftKind
import com.example.data.local.LocalOperationCodec
import com.example.data.sync.AccountSyncBadgeState
import com.example.data.sync.AccountSyncStatus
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.Locale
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

data class DraftRecoveryPromptState(
    val draftKind: String,
    val editingRecordId: String?,
    val message: String,
)

@OptIn(ExperimentalCoroutinesApi::class)
class FawateeriViewModel private constructor(
    private val repository: FawateeriRepository?,
    private val ledgerRepository: LedgerRepository?,
    val workspaceId: String,
    private val currentUserId: String,
    val isGuestMode: Boolean,
    private val clockMs: () -> Long,
    private val timeZoneProvider: () -> TimeZone,
) : ViewModel() {

    /**
     * Direct remote-repository constructor preserved for remote contract tests and direct remote harnesses.
     */
    constructor(
        repository: FawateeriRepository,
        currentUserId: String,
        clockMs: () -> Long = { System.currentTimeMillis() },
        timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() },
    ) : this(
        repository = repository,
        ledgerRepository = null,
        workspaceId = currentUserId,
        currentUserId = currentUserId,
        isGuestMode = false,
        clockMs = clockMs,
        timeZoneProvider = timeZoneProvider,
    )

    /**
     * Canonical Room-backed constructor used in production for both offline Guest mode and
     * authenticated Account mode with optional background Firestore sync.
     */
    constructor(
        ledgerRepository: LedgerRepository,
        workspaceId: String,
        accountUid: String?,
        isGuest: Boolean,
        clockMs: () -> Long = { System.currentTimeMillis() },
        timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() },
    ) : this(
        repository = null,
        ledgerRepository = ledgerRepository,
        workspaceId = workspaceId,
        currentUserId = accountUid ?: workspaceId,
        isGuestMode = isGuest,
        clockMs = clockMs,
        timeZoneProvider = timeZoneProvider,
    )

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
    private val periodSerializationMutex = Mutex()
    private val periodDesiredLock = Any()
    @Volatile
    private var desiredPeriodUpdate: Pair<Long, CyclePeriod>? = null
    @Volatile
    private var periodWorkerJob: Job? = null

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

    // R-C: Serialized durable draft IO, monotonic epochs, and non-destructive corrupt draft recovery prompt.
    private val invoiceDraftIoMutex = Mutex()
    private val incomeDraftIoMutex = Mutex()
    private val newInvoiceDraftEpoch = AtomicLong(0L)
    private val editInvoiceDraftEpoch = AtomicLong(0L)
    private val incomeDraftEpoch = AtomicLong(0L)

    private val _draftRecoveryPrompt = MutableStateFlow<DraftRecoveryPromptState?>(null)
    val draftRecoveryPrompt: StateFlow<DraftRecoveryPromptState?> = _draftRecoveryPrompt.asStateFlow()

    internal var onBeforeDraftPersist: (suspend (draftKind: String, draftVersion: Long) -> Unit)? = null

    private val legacyDefaultSyncStatus = MutableStateFlow(
        AccountSyncStatus(
            badge = AccountSyncBadgeState.SYNCED,
            pendingCount = 0,
            conflictCount = 0,
            isHydratedFromServer = true,
            lastConfirmedSyncMs = null,
            message = null,
        )
    )

    val syncStatus: StateFlow<AccountSyncStatus> =
        ledgerRepository?.syncStatusFor(isGuestMode) ?: legacyDefaultSyncStatus.asStateFlow()

    init {
        viewModelScope.launch {
            if (!isSessionStillAuthoritative()) return@launch
            val localRepo = ledgerRepository
            if (localRepo != null) {
                // Guest mode performs ZERO Firebase/Firestore calls; Account mode starts optional sync.
                if (!isGuestMode) {
                    localRepo.startSyncIfAccount(
                        workspaceId = workspaceId,
                        accountUid = currentUserId,
                        scope = viewModelScope,
                    )
                }
            } else {
                repository?.ensureWorkspaceInitialized(currentUserId)
            }
        }
    }

    private fun nextRouteId(prefix: String): String =
        "${prefix}_${routeCounter.incrementAndGet()}"

    private fun isSessionStillAuthoritative(): Boolean {
        if (!sessionActive.get()) return false
        val localRepo = ledgerRepository
        if (localRepo != null) {
            if (isGuestMode) return true
            return localRepo.syncCoordinator?.isAuthorizedFor(currentUserId) ?: true
        }
        return repository?.isCurrentUser(currentUserId) ?: false
    }

    fun invalidateSession() {
        if (sessionActive.compareAndSet(true, false)) {
            synchronized(pendingCreateLock) {
                pendingCreateOperation = null
            }
            synchronized(pendingIncomeLock) {
                pendingIncomeOperation = null
            }
            synchronized(periodDesiredLock) {
                desiredPeriodUpdate = null
            }
            retainedPendingNewInvoiceDraft = null
            newInvoiceDraftEpoch.incrementAndGet()
            editInvoiceDraftEpoch.incrementAndGet()
            incomeDraftEpoch.incrementAndGet()
            _draftRecoveryPrompt.value = null
            _pendingCreateConflict.value = null
            _pendingCreateConflictState.value = null
            _pendingIncomeStatusState.value = null
            _invoiceEditorDraft.value = null
            _incomeEntryDraft.value = IncomeEntryDraftState(incomeRouteId = "income_disposed")
            _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
            _activeOperationOwner.value = null
            _isSaving.value = false
            periodWorkerJob?.cancel()
            periodWorkerJob = null
            repository?.clearSessionCache()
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
            return CyclePeriod.MONTHLY
        }
        return CyclePeriod.fromWireStrict(profile.selectedPeriod)
            ?: throw IncomeDataIntegrityException(profile.id.ifBlank { currentUserId }, "profile_invalid_selected_period")
    }

    private fun observeSessionData(): Flow<FawateeriUiState> {
        val localRepo = ledgerRepository
        if (localRepo != null) {
            return observeLocalFirstSessionData(localRepo)
        }
        val remoteRepo = requireNotNull(repository) { "Neither LedgerRepository nor FawateeriRepository configured" }

        val dataStreamsFlow = combine(
            remoteRepo.observeInvoicesWithCoverage(currentUserId),
            remoteRepo.observeIncomesWithCoverage(currentUserId),
            remoteRepo.observeUserProfileWithCoverage(currentUserId),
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

    private fun observeLocalFirstSessionData(localRepo: LedgerRepository): Flow<FawateeriUiState> {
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
            combine(
                localRepo.observeWorkspaceSnapshot(workspaceId),
                syncStatus,
                controlsFlow,
            ) { snapshot, status, controls ->
                if (!isSessionStillAuthoritative()) {
                    throw CancellationException("Session invalidated")
                }
                val evalNowMs = controls.timeBoundary.nowMs
                val evalTz = TimeZone.getTimeZone(controls.timeBoundary.timeZoneId)
                val activePeriod = controls.localPeriod ?: resolveProfilePeriodStrict(snapshot.profile)
                val projected = DashboardProjection.project(
                    invoices = snapshot.invoices,
                    incomes = snapshot.incomes,
                    period = activePeriod,
                    query = controls.query,
                    sortOrder = controls.sort,
                    nowMs = evalNowMs,
                    timeZone = evalTz,
                )
                val showSyncBanner = !isGuestMode && (
                    status.badge == AccountSyncBadgeState.CONFLICT ||
                        status.badge == AccountSyncBadgeState.ERROR_RETRYABLE
                    )
                val bannerText = when {
                    isGuestMode -> null
                    status.badge == AccountSyncBadgeState.CONFLICT ->
                        status.message ?: "يوجد تعارض في المزامنة يحتاج مراجعة"
                    status.badge == AccountSyncBadgeState.ERROR_RETRYABLE ->
                        status.message ?: "آخر بيانات محفوظة • تعذر إكمال المزامنة"
                    else -> null
                }
                FawateeriUiState.Success(
                    data = projected,
                    isStaleUpdating = showSyncBanner,
                    syncStatusMessage = bannerText,
                ) as FawateeriUiState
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
        val localRepo = ledgerRepository
        if (localRepo != null) {
            refreshTimeBoundary()
            if (!isGuestMode) {
                viewModelScope.launch {
                    localRepo.retryAccountSyncNow(workspaceId, currentUserId)
                }
            }
            _retryTrigger.value += 1
        } else {
            repository?.clearSessionCache()
            refreshTimeBoundary()
            _retryTrigger.value += 1
        }
    }

    fun retrySyncNow() {
        val localRepo = ledgerRepository ?: return
        if (isGuestMode || !isSessionStillAuthoritative()) return
        viewModelScope.launch {
            localRepo.retryAccountSyncNow(workspaceId, currentUserId)
        }
    }

    // --- Session-scoped navigation & draft management (A01, A02, A03) ---

    fun selectMainTab(tab: MainTab) {
        if (!isSessionStillAuthoritative()) return
        _activeRoute.value = AuthenticatedRoute.Main(tab)
    }

    private fun isValidDraftReceiptOwner(ref: String?): Boolean {
        if (ref.isNullOrBlank()) return true
        return ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(ref, currentUserId)
    }

    fun dismissDraftRecoveryPrompt() {
        _draftRecoveryPrompt.value = null
    }

    fun discardCorruptDraft(draftKind: String) {
        if (!isSessionStillAuthoritative()) return
        val localRepo = ledgerRepository
        _draftRecoveryPrompt.value = null
        if (localRepo == null) return
        when (draftKind) {
            LocalDraftKind.NEW_INVOICE -> {
                newInvoiceDraftEpoch.incrementAndGet()
                viewModelScope.launch {
                    invoiceDraftIoMutex.withLock {
                        val clearedStaged = runCatching {
                            localRepo.clearInvoiceDraftIfCurrent(workspaceId, isEditingExisting = false)
                        }.getOrNull()
                        if (!clearedStaged.isNullOrBlank()) {
                            runCatching {
                                localRepo.receiptCustody.deleteIfUnreferenced(
                                    workspaceId = workspaceId,
                                    ownerScopeId = currentUserId,
                                    receiptRef = clearedStaged,
                                )
                            }
                        }
                    }
                }
            }
            LocalDraftKind.EDIT_INVOICE -> {
                editInvoiceDraftEpoch.incrementAndGet()
                viewModelScope.launch {
                    invoiceDraftIoMutex.withLock {
                        val existing = runCatching {
                            localRepo.getInvoiceDraft(workspaceId, isEditingExisting = true)
                        }.getOrNull()
                        val clearedStaged = runCatching {
                            localRepo.clearInvoiceDraftIfCurrent(workspaceId, isEditingExisting = true)
                        }.getOrNull()
                        if (!clearedStaged.isNullOrBlank() && clearedStaged != existing?.committedReceiptRef) {
                            runCatching {
                                localRepo.receiptCustody.deleteIfUnreferenced(
                                    workspaceId = workspaceId,
                                    ownerScopeId = currentUserId,
                                    receiptRef = clearedStaged,
                                )
                            }
                        }
                    }
                }
            }
            LocalDraftKind.INCOME_ENTRY -> {
                incomeDraftEpoch.incrementAndGet()
                viewModelScope.launch {
                    incomeDraftIoMutex.withLock {
                        runCatching { localRepo.clearIncomeDraftIfCurrent(workspaceId) }
                    }
                }
            }
        }
    }

    fun openNewInvoiceEditor() {
        if (!isSessionStillAuthoritative()) return
        beginNewInvoiceSession()
        val hasPendingCreate = synchronized(pendingCreateLock) { pendingCreateOperation != null }
        val existingRetained = retainedPendingNewInvoiceDraft
        val draft = if (hasPendingCreate && existingRetained != null && !existingRetained.isEditingExisting) {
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
        if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.NEW_INVOICE) {
            _draftRecoveryPrompt.value = null
        }

        val reusedRetained = hasPendingCreate && existingRetained != null && !existingRetained.isEditingExisting
        val localRepo = ledgerRepository
        if (localRepo != null && !reusedRetained) {
            val openEpoch = newInvoiceDraftEpoch.incrementAndGet()
            val expectedRouteId = draft.editorRouteId
            val initialVersion = draft.draftVersion
            viewModelScope.launch {
                invoiceDraftIoMutex.withLock {
                    if (!isSessionStillAuthoritative() || newInvoiceDraftEpoch.get() != openEpoch) return@withLock
                    val currentRoute = _activeRoute.value as? AuthenticatedRoute.InvoiceEditor ?: return@withLock
                    if (currentRoute.editorRouteId != expectedRouteId || currentRoute.editingInvoiceId != null) return@withLock
                    val currentDraft = _invoiceEditorDraft.value ?: return@withLock
                    if (currentDraft.editorRouteId != expectedRouteId || currentDraft.draftVersion != initialVersion) return@withLock

                    val stored = runCatching {
                        localRepo.getInvoiceDraft(workspaceId, isEditingExisting = false)
                    }.getOrNull() ?: return@withLock

                    val decoded = LocalOperationCodec.decodeInvoiceDraft(stored.payloadJson)
                    val ownerValid = decoded != null &&
                        stored.workspaceId == workspaceId &&
                        stored.editingRecordId == null &&
                        (decoded.workspaceOwnerId == null || decoded.workspaceOwnerId == currentUserId) &&
                        isValidDraftReceiptOwner(decoded.receiptPhotoUri) &&
                        isValidDraftReceiptOwner(stored.stagedReceiptRef) &&
                        isValidDraftReceiptOwner(stored.committedReceiptRef)

                    if (decoded == null || !ownerValid) {
                        // Retain raw corrupt/unowned bytes in Room non-destructively and prompt user.
                        _draftRecoveryPrompt.value = DraftRecoveryPromptState(
                            draftKind = LocalDraftKind.NEW_INVOICE,
                            editingRecordId = null,
                            message = "تعذر استعادة مسودة الفاتورة السابقة لعدم اكتمال بياناتها؛ يمكنك تجاهلها أو حذفها.",
                        )
                        return@withLock
                    }

                    val restoredRows = decoded.rows.ifEmpty { listOf(DraftLineItem(id = 1L)) }
                    val restoredNextRowId = maxOf(
                        decoded.nextRowId,
                        (restoredRows.maxOfOrNull { it.id } ?: 0L) + 1L,
                    )
                    val restoredDateMs = decoded.invoiceDateMs.takeIf { it > 0L } ?: clockMs()
                    _invoiceEditorDraft.value = InvoiceEditorDraftState(
                        editorRouteId = expectedRouteId,
                        editingInvoiceId = null,
                        initialInvoice = null,
                        editBase = null,
                        rows = restoredRows,
                        nextRowId = restoredNextRowId,
                        currencyCode = decoded.currencyCode,
                        customCurrencyLabel = decoded.customCurrencyLabel,
                        analysisExpanded = decoded.analysisExpanded,
                        notes = decoded.notes,
                        receiptPhotoUri = decoded.receiptPhotoUri,
                        hasReceiptPhoto = decoded.hasReceiptPhoto,
                        stagedReceiptRef = stored.stagedReceiptRef,
                        committedReceiptRef = stored.committedReceiptRef,
                        invoiceDateMs = restoredDateMs,
                        legacyReconciliationRequired = decoded.legacyReconciliationRequired,
                        legacyReasonMessage = decoded.legacyReasonMessage,
                        legacyReconciliationAcknowledged = decoded.legacyReconciliationAcknowledged,
                        draftVersion = stored.draftVersion.coerceAtLeast(1L),
                    )
                }
            }
        }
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
        if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.EDIT_INVOICE) {
            _draftRecoveryPrompt.value = null
        }

        val localRepo = ledgerRepository
        if (localRepo != null) {
            val openEpoch = editInvoiceDraftEpoch.incrementAndGet()
            val expectedRouteId = draft.editorRouteId
            val initialVersion = draft.draftVersion
            viewModelScope.launch {
                invoiceDraftIoMutex.withLock {
                    if (!isSessionStillAuthoritative() || editInvoiceDraftEpoch.get() != openEpoch) return@withLock
                    val currentRoute = _activeRoute.value as? AuthenticatedRoute.InvoiceEditor ?: return@withLock
                    if (currentRoute.editorRouteId != expectedRouteId || currentRoute.editingInvoiceId != base.invoiceId) {
                        return@withLock
                    }
                    val currentDraft = _invoiceEditorDraft.value ?: return@withLock
                    if (currentDraft.editorRouteId != expectedRouteId || currentDraft.draftVersion != initialVersion) {
                        return@withLock
                    }

                    val stored = runCatching {
                        localRepo.getInvoiceDraft(workspaceId, isEditingExisting = true)
                    }.getOrNull() ?: return@withLock

                    // Strict isolation: only restore an EDIT_INVOICE draft when it matches this exact invoice.
                    if (stored.editingRecordId != base.invoiceId) {
                        return@withLock
                    }

                    val decoded = LocalOperationCodec.decodeInvoiceDraft(stored.payloadJson)
                    val ownerValid = decoded != null &&
                        stored.workspaceId == workspaceId &&
                        (decoded.workspaceOwnerId == null || decoded.workspaceOwnerId == currentUserId) &&
                        (decoded.editingInvoiceId == null || decoded.editingInvoiceId == base.invoiceId) &&
                        isValidDraftReceiptOwner(decoded.receiptPhotoUri) &&
                        isValidDraftReceiptOwner(stored.stagedReceiptRef) &&
                        isValidDraftReceiptOwner(stored.committedReceiptRef)

                    if (decoded == null || !ownerValid) {
                        _draftRecoveryPrompt.value = DraftRecoveryPromptState(
                            draftKind = LocalDraftKind.EDIT_INVOICE,
                            editingRecordId = base.invoiceId,
                            message = "تعذر استعادة مسودة تعديل الفاتورة السابقة؛ يمكنك تجاهلها أو حذفها.",
                        )
                        return@withLock
                    }

                    val restoredRows = decoded.rows.ifEmpty { currentDraft.rows }
                    val restoredNextRowId = maxOf(
                        decoded.nextRowId,
                        (restoredRows.maxOfOrNull { it.id } ?: 0L) + 1L,
                    )
                    val restoredDateMs = decoded.invoiceDateMs.takeIf { it > 0L } ?: currentDraft.invoiceDateMs
                    _invoiceEditorDraft.value = currentDraft.copy(
                        rows = restoredRows,
                        nextRowId = restoredNextRowId,
                        currencyCode = decoded.currencyCode,
                        customCurrencyLabel = decoded.customCurrencyLabel,
                        analysisExpanded = decoded.analysisExpanded,
                        notes = decoded.notes,
                        receiptPhotoUri = decoded.receiptPhotoUri,
                        hasReceiptPhoto = decoded.hasReceiptPhoto,
                        stagedReceiptRef = stored.stagedReceiptRef,
                        committedReceiptRef = stored.committedReceiptRef ?: currentDraft.committedReceiptRef,
                        invoiceDateMs = restoredDateMs,
                        legacyReconciliationRequired = decoded.legacyReconciliationRequired,
                        legacyReasonMessage = decoded.legacyReasonMessage,
                        legacyReconciliationAcknowledged = decoded.legacyReconciliationAcknowledged,
                        draftVersion = stored.draftVersion.coerceAtLeast(1L),
                    )
                }
            }
        }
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

    /**
     * Real R3 conflict recovery action: restores the exact immutable originally submitted invoice
     * draft back into the editor while preserving the SAME pendingInvoiceId so the user can retry
     * the original intent cleanly without minting a duplicate invoice.
     */
    fun restoreOriginalPendingCreateDraft(): Boolean {
        if (!isSessionStillAuthoritative() || _isSaving.value) return false
        val currentOp = synchronized(pendingCreateLock) {
            val op = pendingCreateOperation ?: return false
            if (op.status != PendingCreateStatus.CONFLICT_CONFIRMED || !op.confirmedAbsentModifiedDraft) {
                return false
            }
            val restoredOp = op.copy(
                status = PendingCreateStatus.AMBIGUOUS,
                confirmedAbsentModifiedDraft = false,
            )
            pendingCreateOperation = restoredOp
            restoredOp
        }
        val intent = currentOp.submittedIntent
        val restoredRows = intent.lineItems.mapIndexed { idx, line ->
            DraftLineItem(
                id = idx + 1L,
                name = line.name,
                quantityText = line.quantity.toString(),
                unitPriceText = formatMinorUnitsInput(line.unitPriceMinor),
                category = line.category,
            )
        }
        val currentDraft = _invoiceEditorDraft.value
        val routeId = currentDraft?.editorRouteId ?: nextRouteId("inv_new")
        val restoredDraft = InvoiceEditorDraftState(
            editorRouteId = routeId,
            editingInvoiceId = null,
            initialInvoice = null,
            editBase = null,
            rows = restoredRows,
            nextRowId = restoredRows.size + 1L,
            currencyCode = intent.currencyCode,
            customCurrencyLabel = intent.customCurrencyLabel.orEmpty(),
            analysisExpanded = currentDraft?.analysisExpanded ?: false,
            notes = intent.notes.orEmpty(),
            receiptPhotoUri = intent.receiptPhotoUri,
            hasReceiptPhoto = intent.hasReceiptPhoto,
            stagedReceiptRef = if (intent.hasReceiptPhoto) intent.receiptPhotoUri else null,
            committedReceiptRef = null,
            invoiceDateMs = intent.invoiceDateMs,
            legacyReconciliationRequired = false,
            legacyReasonMessage = null,
            legacyReconciliationAcknowledged = true,
            draftVersion = (currentDraft?.draftVersion ?: 0L) + 1L,
        )
        _invoiceEditorDraft.value = restoredDraft
        retainedPendingNewInvoiceDraft = restoredDraft
        _pendingCreateConflict.value = null
        _pendingCreateConflictState.value = null
        _events.tryEmit("تمت استعادة المسودة الأصلية؛ يمكنك الآن إعادة المحاولة.")
        return true
    }

    /**
     * Real R3 conflict recovery action for pending income conflicts: restores the exact
     * originally submitted income amount/period/timestamp while keeping the same pendingIncomeId.
     */
    fun restoreOriginalPendingIncomeDraft(): Boolean {
        if (!isSessionStillAuthoritative() || _isSaving.value) return false
        val currentOp = synchronized(pendingIncomeLock) {
            val op = pendingIncomeOperation ?: return false
            if (op.status != PendingIncomeStatus.CONFLICT_CONFIRMED) return false
            val restored = op.copy(status = PendingIncomeStatus.AMBIGUOUS)
            pendingIncomeOperation = restored
            restored
        }
        val intent = currentOp.submittedIntent
        val currentDraft = _incomeEntryDraft.value
        _incomeEntryDraft.value = currentDraft.copy(
            amountText = formatMinorUnitsInput(intent.amountMinor),
            period = intent.periodType,
            periodTouchedByUser = true,
            intendedRecordedAtMs = intent.recordedAtMs,
            draftVersion = currentDraft.draftVersion + 1L,
        )
        _pendingIncomeStatusState.value = null
        _events.tryEmit("تمت استعادة بيانات الدخل الأصلية؛ يمكنك الآن إعادة المحاولة.")
        return true
    }

    private fun formatMinorUnitsInput(minorUnits: Long): String {
        val whole = minorUnits / 100L
        val cents = kotlin.math.abs(minorUnits % 100L)
        return if (cents == 0L) {
            whole.toString()
        } else {
            String.format(Locale.US, "%d.%02d", whole, cents)
        }
    }

    fun updateInvoiceEditorDraft(
        expectedRouteId: String? = null,
        transform: (InvoiceEditorDraftState) -> InvoiceEditorDraftState,
    ) {
        if (!isSessionStillAuthoritative()) return
        val current = _invoiceEditorDraft.value ?: return
        if (expectedRouteId != null && current.editorRouteId != expectedRouteId) return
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
            persistInvoiceDraftIfRoomBacked(versioned)
        }
    }

    private fun persistInvoiceDraftIfRoomBacked(draft: InvoiceEditorDraftState) {
        val localRepo = ledgerRepository ?: return
        val epochCounter = if (draft.isEditingExisting) editInvoiceDraftEpoch else newInvoiceDraftEpoch
        val capturedEpoch = epochCounter.get()
        val draftKind = if (draft.isEditingExisting) LocalDraftKind.EDIT_INVOICE else LocalDraftKind.NEW_INVOICE
        viewModelScope.launch {
            try {
                onBeforeDraftPersist?.invoke(draftKind, draft.draftVersion)
                invoiceDraftIoMutex.withLock {
                    if (!isSessionStillAuthoritative()) return@withLock
                    if (epochCounter.get() != capturedEpoch) return@withLock
                    val current = _invoiceEditorDraft.value ?: return@withLock
                    if (current.editorRouteId != draft.editorRouteId ||
                        current.isEditingExisting != draft.isEditingExisting ||
                        current.editingInvoiceId != draft.editingInvoiceId
                    ) {
                        return@withLock
                    }
                    localRepo.saveInvoiceDraftIfCurrent(
                        workspaceId = workspaceId,
                        isEditingExisting = draft.isEditingExisting,
                        routeId = draft.editorRouteId,
                        editingRecordId = draft.editingInvoiceId,
                        payload = LocalOperationCodec.DurableInvoiceDraftPayload(
                            rows = draft.rows,
                            nextRowId = draft.nextRowId,
                            currencyCode = draft.currencyCode,
                            customCurrencyLabel = draft.customCurrencyLabel,
                            analysisExpanded = draft.analysisExpanded,
                            notes = draft.notes,
                            hasReceiptPhoto = draft.hasReceiptPhoto,
                            receiptPhotoUri = draft.receiptPhotoUri,
                            invoiceDateMs = draft.invoiceDateMs,
                            legacyReconciliationRequired = draft.legacyReconciliationRequired,
                            legacyReasonMessage = draft.legacyReasonMessage,
                            legacyReconciliationAcknowledged = draft.legacyReconciliationAcknowledged,
                            workspaceOwnerId = currentUserId,
                            editingInvoiceId = draft.editingInvoiceId,
                        ),
                        stagedReceiptRef = draft.stagedReceiptRef,
                        committedReceiptRef = draft.committedReceiptRef,
                        draftVersion = draft.draftVersion,
                    )
                }
            } catch (_: Exception) {
                // Best-effort durable draft autosave never blocks typing.
            }
        }
    }

    fun navigateBackFromInvoiceEditor() {
        if (!isSessionStillAuthoritative()) return
        val current = _invoiceEditorDraft.value
        val hasActiveOperation = _isSaving.value || _activeOperationOwner.value != null
        if (current != null && !current.isEditingExisting) {
            val hasPending = synchronized(pendingCreateLock) { pendingCreateOperation != null }
            if (hasPending) {
                retainedPendingNewInvoiceDraft = current
            } else {
                clearPendingCreateSession()
                retainedPendingNewInvoiceDraft = null
                newInvoiceDraftEpoch.incrementAndGet()
                if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.NEW_INVOICE) {
                    _draftRecoveryPrompt.value = null
                }
                val stagedToCheck = current.stagedReceiptRef
                val committedRef = current.committedReceiptRef
                ledgerRepository?.let { localRepo ->
                    viewModelScope.launch {
                        invoiceDraftIoMutex.withLock {
                            val clearedStaged = runCatching {
                                localRepo.clearInvoiceDraftIfCurrent(workspaceId, isEditingExisting = false)
                            }.getOrNull()
                            if (!hasActiveOperation) {
                                val candidates = linkedSetOf<String>()
                                if (!stagedToCheck.isNullOrBlank() && stagedToCheck != committedRef) {
                                    candidates.add(stagedToCheck)
                                }
                                if (!clearedStaged.isNullOrBlank() && clearedStaged != committedRef) {
                                    candidates.add(clearedStaged)
                                }
                                for (ref in candidates) {
                                    runCatching {
                                        localRepo.receiptCustody.deleteIfUnreferenced(
                                            workspaceId = workspaceId,
                                            ownerScopeId = currentUserId,
                                            receiptRef = ref,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else if (current != null && current.isEditingExisting) {
            editInvoiceDraftEpoch.incrementAndGet()
            if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.EDIT_INVOICE) {
                _draftRecoveryPrompt.value = null
            }
            val stagedToCheck = current.stagedReceiptRef
            val committedRef = current.committedReceiptRef
            ledgerRepository?.let { localRepo ->
                viewModelScope.launch {
                    invoiceDraftIoMutex.withLock {
                        val clearedStaged = runCatching {
                            localRepo.clearInvoiceDraftIfCurrent(workspaceId, isEditingExisting = true)
                        }.getOrNull()
                        if (!hasActiveOperation) {
                            val candidates = linkedSetOf<String>()
                            if (!stagedToCheck.isNullOrBlank() && stagedToCheck != committedRef) {
                                candidates.add(stagedToCheck)
                            }
                            if (!clearedStaged.isNullOrBlank() && clearedStaged != committedRef) {
                                candidates.add(clearedStaged)
                            }
                            for (ref in candidates) {
                                runCatching {
                                    localRepo.receiptCustody.deleteIfUnreferenced(
                                        workspaceId = workspaceId,
                                        ownerScopeId = currentUserId,
                                        receiptRef = ref,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
    }

    fun openIncomeEntry(defaultPeriod: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val hasPending = synchronized(pendingIncomeLock) { pendingIncomeOperation != null }
        val reuseInMemory = hasPending || current.amountText.isNotEmpty() || current.periodTouchedByUser
        val nextDraft = if (reuseInMemory) {
            current
        } else {
            current.copy(
                incomeRouteId = nextRouteId("income"),
                period = defaultPeriod,
            )
        }
        _incomeEntryDraft.value = nextDraft
        _activeRoute.value = AuthenticatedRoute.IncomeEntry(nextDraft.incomeRouteId)
        if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.INCOME_ENTRY) {
            _draftRecoveryPrompt.value = null
        }

        val localRepo = ledgerRepository
        if (localRepo != null && !reuseInMemory) {
            val openEpoch = incomeDraftEpoch.incrementAndGet()
            val expectedRouteId = nextDraft.incomeRouteId
            val initialVersion = nextDraft.draftVersion
            viewModelScope.launch {
                incomeDraftIoMutex.withLock {
                    if (!isSessionStillAuthoritative() || incomeDraftEpoch.get() != openEpoch) return@withLock
                    val currentRoute = _activeRoute.value as? AuthenticatedRoute.IncomeEntry ?: return@withLock
                    if (currentRoute.incomeRouteId != expectedRouteId) return@withLock
                    val liveDraft = _incomeEntryDraft.value
                    if (liveDraft.incomeRouteId != expectedRouteId || liveDraft.draftVersion != initialVersion) {
                        return@withLock
                    }

                    val stored = runCatching { localRepo.getIncomeDraft(workspaceId) }.getOrNull() ?: return@withLock
                    val decoded = LocalOperationCodec.decodeIncomeDraft(stored.payloadJson)
                    val ownerValid = decoded != null &&
                        stored.workspaceId == workspaceId &&
                        (decoded.workspaceOwnerId == null || decoded.workspaceOwnerId == currentUserId)

                    if (decoded == null || !ownerValid) {
                        _draftRecoveryPrompt.value = DraftRecoveryPromptState(
                            draftKind = LocalDraftKind.INCOME_ENTRY,
                            editingRecordId = null,
                            message = "تعذر استعادة مسودة الدخل السابقة لعدم اكتمال بياناتها؛ يمكنك تجاهلها أو حذفها.",
                        )
                        return@withLock
                    }

                    _incomeEntryDraft.value = IncomeEntryDraftState(
                        incomeRouteId = expectedRouteId,
                        amountText = decoded.amountText,
                        period = decoded.period,
                        periodTouchedByUser = decoded.periodTouchedByUser,
                        intendedRecordedAtMs = decoded.intendedRecordedAtMs,
                        draftVersion = stored.draftVersion.coerceAtLeast(1L),
                    )
                }
            }
        }
    }

    fun updateIncomeDraftAmount(amountText: String) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val owner = _activeOperationOwner.value
        if (_isSaving.value && owner != null && owner.routeOwnerId == current.incomeRouteId) return
        val updated = current.copy(
            amountText = amountText,
            draftVersion = current.draftVersion + 1L,
        )
        _incomeEntryDraft.value = updated
        persistIncomeDraftIfRoomBacked(updated)
    }

    fun updateIncomeDraftPeriod(period: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val current = _incomeEntryDraft.value
        val owner = _activeOperationOwner.value
        if (_isSaving.value && owner != null && owner.routeOwnerId == current.incomeRouteId) return
        val updated = current.copy(
            period = period,
            periodTouchedByUser = true,
            draftVersion = current.draftVersion + 1L,
        )
        _incomeEntryDraft.value = updated
        persistIncomeDraftIfRoomBacked(updated)
    }

    private fun persistIncomeDraftIfRoomBacked(draft: IncomeEntryDraftState) {
        val localRepo = ledgerRepository ?: return
        val capturedEpoch = incomeDraftEpoch.get()
        viewModelScope.launch {
            try {
                onBeforeDraftPersist?.invoke(LocalDraftKind.INCOME_ENTRY, draft.draftVersion)
                incomeDraftIoMutex.withLock {
                    if (!isSessionStillAuthoritative()) return@withLock
                    if (incomeDraftEpoch.get() != capturedEpoch) return@withLock
                    if (_incomeEntryDraft.value.incomeRouteId != draft.incomeRouteId) return@withLock
                    localRepo.saveIncomeDraftIfCurrent(
                        workspaceId = workspaceId,
                        routeId = draft.incomeRouteId,
                        payload = LocalOperationCodec.DurableIncomeDraftPayload(
                            amountText = draft.amountText,
                            period = draft.period,
                            periodTouchedByUser = draft.periodTouchedByUser,
                            intendedRecordedAtMs = draft.intendedRecordedAtMs,
                            workspaceOwnerId = currentUserId,
                        ),
                        draftVersion = draft.draftVersion,
                    )
                }
            } catch (_: Exception) {
                // Best-effort durable draft autosave.
            }
        }
    }

    fun discardIncomeDraft(defaultPeriod: CyclePeriod = _incomeEntryDraft.value.period) {
        if (!isSessionStillAuthoritative()) return
        incomeDraftEpoch.incrementAndGet()
        if (_draftRecoveryPrompt.value?.draftKind == LocalDraftKind.INCOME_ENTRY) {
            _draftRecoveryPrompt.value = null
        }
        _incomeEntryDraft.value = IncomeEntryDraftState(
            incomeRouteId = nextRouteId("income"),
            period = defaultPeriod,
        )
        ledgerRepository?.let { localRepo ->
            viewModelScope.launch {
                incomeDraftIoMutex.withLock {
                    runCatching { localRepo.clearIncomeDraftIfCurrent(workspaceId) }
                }
            }
        }
    }

    fun navigateBackFromIncomeEntry() {
        if (!isSessionStillAuthoritative()) return
        _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
    }

    fun beginNewInvoiceSession() {
        synchronized(pendingCreateLock) {
            if (pendingCreateOperation == null) {
                _pendingCreateConflict.value = null
                _pendingCreateConflictState.value = null
            }
        }
    }

    fun clearPendingCreateSession() {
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

    /**
     * Serialized latest-intent period update (R4 + A10).
     *
     * In Room mode, writes atomically to Room + serialized outbox (Account) or local Room (Guest).
     * In direct remote mode, serializes writes through [periodSerializationMutex] using a
     * coalescing loop so an already-in-flight Firestore write can NEVER outrace and clobber
     * a newer selection made milliseconds later.
     */
    fun onPeriodSelected(period: CyclePeriod) {
        if (!isSessionStillAuthoritative()) return
        val reqSeq = periodSelectionSeq.incrementAndGet()
        _localPeriodOverride.value = period

        synchronized(periodDesiredLock) {
            desiredPeriodUpdate = reqSeq to period
        }

        if (periodWorkerJob?.isActive == true) return
        periodWorkerJob = viewModelScope.launch {
            periodSerializationMutex.withLock {
                while (true) {
                    val next = synchronized(periodDesiredLock) {
                        val picked = desiredPeriodUpdate
                        desiredPeriodUpdate = null
                        picked
                    } ?: break

                    val (seq, targetPeriod) = next
                    if (!isSessionStillAuthoritative()) break

                    val result: Result<Unit> = valLocalOrRemotePeriodUpdate(targetPeriod)
                    if (!isSessionStillAuthoritative()) break

                    // Only surface failure or clear local override if no newer selection superseded seq.
                    if (periodSelectionSeq.get() == seq) {
                        result.onFailure {
                            _localPeriodOverride.value = null
                            _events.tryEmit("تعذر حفظ الفترة المختارة، حاول مرة أخرى")
                        }
                    }
                }
            }
        }
    }

    private suspend fun valLocalOrRemotePeriodUpdate(period: CyclePeriod): Result<Unit> {
        val localRepo = ledgerRepository
        return if (localRepo != null) {
            localRepo.updateSelectedPeriod(
                workspaceId = workspaceId,
                accountUid = if (isGuestMode) null else currentUserId,
                period = period,
            )
        } else {
            requireNotNull(repository).updateSelectedPeriod(currentUserId, period)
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

        val draftSnapshotAtStart = _invoiceEditorDraft.value
        val previousCommittedReceiptRef = draftSnapshotAtStart?.committedReceiptRef

        val localRepo = ledgerRepository
        if (localRepo != null) {
            saveInvoiceLocalFirst(
                localRepo = localRepo,
                resolvedEditId = resolvedEditId,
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
                opId = opId,
                ownerToken = ownerToken,
                previousCommittedReceiptRef = previousCommittedReceiptRef,
                onCommittedReceiptCleanup = onCommittedReceiptCleanup,
                onComplete = onComplete,
            )
            return
        }

        val remoteRepo = requireNotNull(repository)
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
                            val submittedNormalized = remoteRepo.normalizeCreateIntent(validated, validatedLines)

                            synchronized(pendingCreateLock) {
                                val existing = pendingCreateOperation
                                val nextOp = if (existing != null) {
                                    existing.copy(status = PendingCreateStatus.IN_FLIGHT)
                                } else {
                                    PendingCreateOperation(
                                        pendingInvoiceId = remoteRepo.generatePendingInvoiceId(currentUserId),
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

                        remoteRepo.addInvoice(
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
                        remoteRepo.updateInvoice(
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

    private fun saveInvoiceLocalFirst(
        localRepo: LedgerRepository,
        resolvedEditId: String?,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode,
        customCurrencyLabel: String?,
        editBase: InvoiceEditBase?,
        opId: Long,
        ownerToken: OperationOwnerToken?,
        previousCommittedReceiptRef: String?,
        onCommittedReceiptCleanup: ((oldCommittedRef: String?, newCommittedRef: String?) -> Unit)?,
        onComplete: () -> Unit,
    ) {
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val accountUid = if (isGuestMode) null else currentUserId
                    val result: Result<Any> = if (resolvedEditId == null) {
                        localRepo.createInvoice(
                            workspaceId = workspaceId,
                            accountUid = accountUid,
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
                        )
                    } else {
                        localRepo.updateInvoice(
                            workspaceId = workspaceId,
                            accountUid = accountUid,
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
                        val isEdit = resolvedEditId != null
                        val routeStillOwned = shouldRouteBackOnCompletion(ownerToken)
                        if (routeStillOwned) {
                            if (isEdit) editInvoiceDraftEpoch.incrementAndGet() else newInvoiceDraftEpoch.incrementAndGet()
                        }
                        invoiceDraftIoMutex.withLock {
                            runCatching {
                                localRepo.clearInvoiceDraftIfCurrent(
                                    workspaceId = workspaceId,
                                    isEditingExisting = isEdit,
                                    expectedMaxDraftVersion = ownerToken?.submittedDraftVersion,
                                )
                            }
                        }
                        val nextCommittedRef = if (hasReceiptPhoto) receiptPhotoUri else null
                        onCommittedReceiptCleanup?.invoke(previousCommittedReceiptRef, nextCommittedRef)
                        val msg = when {
                            isGuestMode -> "تم الحفظ على هذا الجهاز"
                            resolvedEditId == null -> "تم حفظ الفاتورة بنجاح"
                            else -> "تم تحديث الفاتورة"
                        }
                        _events.tryEmit(msg)
                        if (routeStillOwned) {
                            if (ownerToken != null) {
                                _invoiceEditorDraft.value = null
                                _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                            }
                            onComplete()
                        }
                    }.onFailure { err ->
                        val message = when (err) {
                            is InvoiceConflictException -> err.message ?: "تغيّرت الفاتورة؛ أعد فتحها قبل الحفظ"
                            is InvoiceDataIntegrityException -> "تعذر التحقق من بيانات الفاتورة قبل الحفظ"
                            else -> "تعذر حفظ الفاتورة، حاول مرة أخرى"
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
                    val localRepo = ledgerRepository
                    val result = if (localRepo != null) {
                        localRepo.deleteInvoice(
                            workspaceId = workspaceId,
                            accountUid = if (isGuestMode) null else currentUserId,
                            invoiceId = targetId,
                            editBase = editBase,
                        )
                    } else {
                        requireNotNull(repository).deleteInvoice(currentUserId, targetId, editBase = editBase)
                    }

                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    result.onSuccess {
                        val routeStillOwned = shouldRouteBackOnCompletion(ownerToken)
                        if (routeStillOwned) {
                            editInvoiceDraftEpoch.incrementAndGet()
                        }
                        localRepo?.let {
                            invoiceDraftIoMutex.withLock {
                                runCatching {
                                    it.clearInvoiceDraftIfCurrent(
                                        workspaceId = workspaceId,
                                        isEditingExisting = true,
                                        expectedMaxDraftVersion = ownerToken?.submittedDraftVersion,
                                    )
                                }
                            }
                        }
                        onDeletedReceiptCleanup?.invoke(committedReceiptRef)
                        _events.tryEmit("تم حذف الفاتورة")
                        if (routeStillOwned) {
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

        val localRepo = ledgerRepository
        if (localRepo != null) {
            saveIncomeLocalFirst(
                localRepo = localRepo,
                amount = amount,
                periodType = periodType,
                cycleLabel = cycleLabel,
                cycleStartLabel = cycleStartLabel,
                source = source,
                recordedAtMs = recordedAtMs,
                opId = opId,
                ownerToken = ownerToken,
                onComplete = onComplete,
            )
            return
        }

        val remoteRepo = requireNotNull(repository)
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    val existingOp = synchronized(pendingIncomeLock) { pendingIncomeOperation }
                    if (existingOp != null && existingOp.status == PendingIncomeStatus.INCOME_CONFIRMED_PREF_FAILED) {
                        val prefRes = remoteRepo.updateSelectedPeriod(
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
                            _events.tryEmit("تمت إضافة الدخل وتحديث الدورة المختارة")
                            // R2: Reset income draft ONLY when this exact route/version still owns the screen.
                            if (shouldRouteBackOnCompletion(ownerToken)) {
                                _incomeEntryDraft.value = IncomeEntryDraftState(
                                    incomeRouteId = nextRouteId("income"),
                                    period = existingOp.submittedIntent.periodType,
                                )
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
                        val normalizedIntent = remoteRepo.normalizeIncomeCreateIntent(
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
                                    pendingIncomeId = remoteRepo.generatePendingIncomeId(currentUserId),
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

                    val result = remoteRepo.addIncomeWithPeriod(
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
                                _events.tryEmit("تمت إضافة الدخل وبدء الدورة الجديدة")
                                // R2: Reset income draft ONLY when this exact route/version still owns the screen.
                                if (shouldRouteBackOnCompletion(ownerToken)) {
                                    _incomeEntryDraft.value = IncomeEntryDraftState(
                                        incomeRouteId = nextRouteId("income"),
                                        period = periodType,
                                    )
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
                                    canRestoreOriginal = false,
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
                                canRestoreOriginal = err.existingInvoiceId == null,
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

    private fun saveIncomeLocalFirst(
        localRepo: LedgerRepository,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long?,
        opId: Long,
        ownerToken: OperationOwnerToken?,
        onComplete: () -> Unit,
    ) {
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val effectiveRecordedAtMs = recordedAtMs
                        ?: _incomeEntryDraft.value.intendedRecordedAtMs
                        ?: clockMs()

                    val result = localRepo.addIncome(
                        workspaceId = workspaceId,
                        accountUid = if (isGuestMode) null else currentUserId,
                        amount = amount,
                        periodType = periodType,
                        cycleLabel = cycleLabel,
                        cycleStartLabel = cycleStartLabel,
                        source = source,
                        recordedAtMs = effectiveRecordedAtMs,
                    )

                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }

                    result.onSuccess {
                        val routeStillOwned = shouldRouteBackOnCompletion(ownerToken)
                        if (routeStillOwned) {
                            incomeDraftEpoch.incrementAndGet()
                        }
                        incomeDraftIoMutex.withLock {
                            runCatching {
                                localRepo.clearIncomeDraftIfCurrent(
                                    workspaceId = workspaceId,
                                    expectedMaxDraftVersion = ownerToken?.submittedDraftVersion,
                                )
                            }
                        }
                        periodSelectionSeq.incrementAndGet()
                        _localPeriodOverride.value = periodType
                        val msg = if (isGuestMode) {
                            "تم الحفظ على هذا الجهاز"
                        } else {
                            "تمت إضافة الدخل وبدء الدورة الجديدة"
                        }
                        _events.tryEmit(msg)
                        if (routeStillOwned) {
                            _incomeEntryDraft.value = IncomeEntryDraftState(
                                incomeRouteId = nextRouteId("income"),
                                period = periodType,
                            )
                            if (ownerToken != null) {
                                _activeRoute.value = AuthenticatedRoute.Main(MainTab.INVOICES)
                            }
                            onComplete()
                        }
                    }.onFailure { err ->
                        val message = when (err) {
                            is IncomeDataIntegrityException -> "يرجى التحقق من مبلغ الدخل وبيانات الدورة قبل الحفظ"
                            else -> "تعذر حفظ سجل الدخل"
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
        if (!_isSaving.compareAndSet(false, true)) return
        val opId = operationCounter.incrementAndGet()
        try {
            viewModelScope.launch {
                try {
                    if (!isSessionStillAuthoritative()) {
                        invalidateSession()
                        return@launch
                    }
                    val localRepo = ledgerRepository
                    val result = if (localRepo != null) {
                        localRepo.deleteIncome(
                            workspaceId = workspaceId,
                            accountUid = if (isGuestMode) null else currentUserId,
                            incomeId = incomeId,
                            expectedTarget = expectedTarget,
                        )
                    } else {
                        requireNotNull(repository).deleteIncome(
                            userId = currentUserId,
                            incomeId = incomeId,
                            expectedTarget = expectedTarget,
                        )
                    }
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
