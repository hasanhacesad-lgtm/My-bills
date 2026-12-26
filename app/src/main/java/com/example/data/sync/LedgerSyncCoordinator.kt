package com.example.data.sync

import androidx.room.withTransaction
import com.example.data.CyclePeriod
import com.example.data.FawateeriRepository
import com.example.data.IncomeDataIntegrityException
import com.example.data.IncomeSaveOutcome
import com.example.data.InvoiceAuthoritativeReadException
import com.example.data.InvoiceCategory
import com.example.data.InvoiceConflictException
import com.example.data.InvoiceDataIntegrityException
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceStorageFormat
import com.example.data.InvoiceV2Codec
import com.example.data.StreamCoverageState
import com.example.data.local.LocalCloudCoverageState
import com.example.data.local.LocalLedgerDao
import com.example.data.local.LocalLedgerMappers
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOperationCodec
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalOutboxOperationEntity
import com.example.data.local.LocalOutboxState
import com.example.data.local.LocalOutboxTargetType
import com.example.data.local.LocalReceiptCustodyState
import com.example.data.local.LocalSyncStatus
import com.example.data.local.LocalWorkspaceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class AccountSyncBadgeState {
    LOCAL_ONLY_GUEST,
    SYNCING,
    SYNCED,
    PENDING_OFFLINE,
    CONFLICT,
    ERROR_RETRYABLE,
    PAUSED_SIGNED_OUT,
}

data class AccountSyncStatus(
    val badge: AccountSyncBadgeState = AccountSyncBadgeState.LOCAL_ONLY_GUEST,
    val pendingCount: Int = 0,
    val conflictCount: Int = 0,
    val isHydratedFromServer: Boolean = false,
    val lastConfirmedSyncMs: Long? = null,
    val message: String? = null,
)

data class OutboxDispatchSummary(
    val confirmedCount: Int,
    val conflictCount: Int,
    val failedOrDeferredCount: Int,
    val pausedAuthCount: Int,
)

/**
 * Account-only sync coordinator bridging canonical local Room storage with the strict
 * remote [FawateeriRepository] (Firestore V2 subcollection + CAS rules).
 *
 * Hard safety boundaries:
 * - NEVER touches Guest workspaces or passes a guest workspace ID to Firestore.
 * - Executes confirmed snapshot hydration inside a single Room transaction with re-checked
 *   ownership, active session, ack fence, pending outbox, tombstone, and revision guards.
 * - Claims outbox operations atomically in Room before every remote call, sorts strictly by
 *   persisted monotonic sequence, reconciles ambiguous retries authoritatively, and commits
 *   ack state transitions in one Room transaction while keeping disk receipt cleanup outside
 *   the DB transaction.
 */
class LedgerSyncCoordinator(
    private val localRepository: LocalLedgerRepository,
    private val remoteRepository: FawateeriRepository,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val baseRetryDelayMs: Long = 1_500L,
) {
    private val dao: LocalLedgerDao = localRepository.dao
    private val dispatchMutex = Mutex()
    private val lifecycleMutex = Mutex()
    private val workspaceAckFence = ConcurrentHashMap<String, AtomicLong>()

    private val _syncStatus = MutableStateFlow(AccountSyncStatus())
    val syncStatus: StateFlow<AccountSyncStatus> = _syncStatus.asStateFlow()

    @Volatile
    private var activeWorkspaceId: String? = null
    @Volatile
    private var activeAccountUid: String? = null
    private var hydrationJob: Job? = null
    private var outboxWatcherJob: Job? = null

    internal var onBeforeHydrationCommit: (suspend () -> Unit)? = null
    internal var onBeforeOutboxClaim: (suspend (LocalOutboxOperationEntity) -> Unit)? = null

    internal fun currentHydrationFence(workspaceId: String): Long =
        workspaceAckFence.computeIfAbsent(workspaceId) { AtomicLong(0L) }.get()

    private fun bumpHydrationFence(workspaceId: String): Long =
        workspaceAckFence.computeIfAbsent(workspaceId) { AtomicLong(0L) }.incrementAndGet()

    fun isAuthorizedFor(accountUid: String): Boolean =
        accountUid.isNotBlank() && remoteRepository.isCurrentUser(accountUid)

    private suspend fun requireAccountWorkspace(workspaceId: String, accountUid: String) {
        require(!LocalLedgerRepository.isGuestWorkspaceId(workspaceId)) {
            "Refusing cloud sync for Guest workspace"
        }
        val ws = dao.getWorkspace(workspaceId)
            ?: throw IllegalStateException("Account workspace not found: $workspaceId")
        require(
            ws.workspaceType == LocalWorkspaceType.ACCOUNT &&
                ws.accountUid == accountUid &&
                workspaceId == LocalLedgerRepository.accountWorkspaceId(accountUid)
        ) {
            "Workspace owner mismatch for cloud sync"
        }
        require(remoteRepository.isCurrentUser(accountUid)) {
            "Authenticated UID mismatch; refusing cross-user cloud access"
        }
    }

    internal suspend fun reconcileInterruptedOperationsOnStartup(workspaceId: String) {
        val now = clockMs()
        localRepository.database.withTransaction {
            dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.IN_FLIGHT, LocalOutboxState.AMBIGUOUS, now)
            dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.PAUSED_AUTH, LocalOutboxState.PENDING, now)
        }
    }

    /**
     * Starts authoritative cloud hydration + durable outbox dispatch for an authenticated Account session.
     */
    suspend fun startAccountSync(
        workspaceId: String,
        accountUid: String,
        scope: CoroutineScope,
    ) = lifecycleMutex.withLock {
        stopActiveJobsLocked()
        requireAccountWorkspace(workspaceId, accountUid)
        activeWorkspaceId = workspaceId
        activeAccountUid = accountUid

        // 1. Reconcile any interrupted IN_FLIGHT ops to AMBIGUOUS and resume PAUSED_AUTH ops.
        reconcileInterruptedOperationsOnStartup(workspaceId)

        val ws = dao.getWorkspace(workspaceId)
        _syncStatus.value = AccountSyncStatus(
            badge = AccountSyncBadgeState.SYNCING,
            isHydratedFromServer = ws?.cloudCoverageState == LocalCloudCoverageState.HYDRATED_CONFIRMED,
            lastConfirmedSyncMs = ws?.lastConfirmedSyncMs,
            message = "جارٍ المزامنة...",
        )

        // 2. Ensure remote profile initialized via CAS before streams/outbox run.
        scope.launch {
            if (isSessionActive(workspaceId, accountUid)) {
                remoteRepository.ensureWorkspaceInitialized(accountUid)
            }
        }

        // 3. Authoritative server hydration stream -> Room.
        hydrationJob = scope.launch {
            combine(
                remoteRepository.observeInvoicesWithCoverage(accountUid),
                remoteRepository.observeIncomesWithCoverage(accountUid),
                remoteRepository.observeUserProfileWithCoverage(accountUid),
            ) { invObs, incObs, profObs ->
                Triple(invObs, incObs, profObs)
            }.catch { err ->
                if (err is CancellationException) throw err
                if (isSessionActive(workspaceId, accountUid)) {
                    dao.updateWorkspaceCoverage(
                        workspaceId = workspaceId,
                        coverageState = LocalCloudCoverageState.PARTIAL_STALE,
                        lastConfirmedSyncMs = null,
                        updatedAtMs = clockMs(),
                    )
                    refreshStatusFromRoom(
                        workspaceId = workspaceId,
                        overrideBadge = AccountSyncBadgeState.ERROR_RETRYABLE,
                        overrideMessage = "تعذر إكمال المزامنة مؤقتاً؛ بياناتك محفوظة محلياً",
                    )
                }
            }.collect { (invObs, incObs, profObs) ->
                if (!isSessionActive(workspaceId, accountUid)) return@collect
                val allConfirmed = invObs.coverageState == StreamCoverageState.CONFIRMED &&
                    incObs.coverageState == StreamCoverageState.CONFIRMED &&
                    profObs.coverageState == StreamCoverageState.CONFIRMED

                if (allConfirmed) {
                    val snapshotFence = currentHydrationFence(workspaceId)
                    hydrateConfirmedServerSnapshot(
                        workspaceId = workspaceId,
                        accountUid = accountUid,
                        serverInvoices = invObs.invoices,
                        serverIncomes = incObs.incomes,
                        serverProfilePeriod = profObs.profile?.selectedPeriod?.let { CyclePeriod.fromWireStrict(it) },
                        snapshotFence = snapshotFence,
                    )
                    if (isSessionActive(workspaceId, accountUid)) {
                        dispatchOutboxOnce(workspaceId, accountUid)
                    }
                } else {
                    val currentWs = dao.getWorkspace(workspaceId)
                    if (currentWs != null && currentWs.cloudCoverageState == LocalCloudCoverageState.HYDRATED_CONFIRMED) {
                        dao.updateWorkspaceCoverage(
                            workspaceId = workspaceId,
                            coverageState = LocalCloudCoverageState.PARTIAL_STALE,
                            lastConfirmedSyncMs = null,
                            updatedAtMs = clockMs(),
                        )
                    }
                    refreshStatusFromRoom(
                        workspaceId = workspaceId,
                        overrideBadge = AccountSyncBadgeState.SYNCING,
                        overrideMessage = invObs.transientSyncWarning
                            ?: incObs.transientSyncWarning
                            ?: profObs.transientSyncWarning
                            ?: "جارٍ المزامنة...",
                    )
                }
            }
        }

        // 4. Outbox watcher: immediately dispatches newly queued local mutations.
        outboxWatcherJob = scope.launch {
            dao.observeUnconfirmedOutbox(workspaceId).collect { ops ->
                if (!isSessionActive(workspaceId, accountUid)) return@collect
                val hasRunnable = ops.any {
                    it.state == LocalOutboxState.PENDING || it.state == LocalOutboxState.AMBIGUOUS
                }
                if (hasRunnable) {
                    val summary = dispatchOutboxOnce(workspaceId, accountUid)
                    if (summary.failedOrDeferredCount > 0 && isSessionActive(workspaceId, accountUid)) {
                        val backoff = (baseRetryDelayMs * (1L shl summary.failedOrDeferredCount.coerceAtMost(3)))
                            .coerceAtMost(15_000L)
                        delay(backoff)
                        if (isSessionActive(workspaceId, accountUid)) {
                            dispatchOutboxOnce(workspaceId, accountUid)
                        }
                    }
                } else {
                    refreshStatusFromRoom(workspaceId = workspaceId)
                }
            }
        }
    }

    suspend fun pauseForSignOut(workspaceId: String?) = lifecycleMutex.withLock {
        stopActiveJobsLocked()
        val targetWs = workspaceId ?: activeWorkspaceId
        activeWorkspaceId = null
        activeAccountUid = null
        if (targetWs != null && !LocalLedgerRepository.isGuestWorkspaceId(targetWs)) {
            val now = clockMs()
            localRepository.database.withTransaction {
                dao.transitionOutboxStateBulk(targetWs, LocalOutboxState.IN_FLIGHT, LocalOutboxState.PAUSED_AUTH, now)
                dao.transitionOutboxStateBulk(targetWs, LocalOutboxState.PENDING, LocalOutboxState.PAUSED_AUTH, now)
                dao.transitionOutboxStateBulk(targetWs, LocalOutboxState.AMBIGUOUS, LocalOutboxState.PAUSED_AUTH, now)
            }
        }
        remoteRepository.clearSessionCache()
        _syncStatus.value = AccountSyncStatus(
            badge = AccountSyncBadgeState.PAUSED_SIGNED_OUT,
            message = null,
        )
    }

    fun setGuestLocalOnlyStatus() {
        _syncStatus.value = AccountSyncStatus(
            badge = AccountSyncBadgeState.LOCAL_ONLY_GUEST,
            pendingCount = 0,
            conflictCount = 0,
            isHydratedFromServer = false,
            lastConfirmedSyncMs = null,
            message = "تم الحفظ على هذا الجهاز",
        )
    }

    private fun stopActiveJobsLocked() {
        hydrationJob?.cancel()
        hydrationJob = null
        outboxWatcherJob?.cancel()
        outboxWatcherJob = null
    }

    private fun isSessionActive(workspaceId: String, accountUid: String): Boolean =
        activeWorkspaceId == workspaceId &&
            activeAccountUid == accountUid &&
            remoteRepository.isCurrentUser(accountUid)

    /**
     * Atomically merges a server-confirmed snapshot into Room inside ONE SQLite transaction.
     *
     * Safety invariants:
     * - Re-verifies workspace ownership, authenticated UID, active session, ack fence, pending
     *   outbox membership, tombstones, and revision monotonicity INSIDE the Room transaction.
     * - Never resurrects a tombstoned/deleted invoice or downgrades a newer confirmed revision.
     * - If [snapshotFence] predates a local sync ack (`effectiveFence < currentHydrationFence`),
     *   never tombstones/deletes freshly synced records or overwrites `selectedPeriod`.
     * - Performs unreferenced receipt disk cleanup strictly AFTER the DB transaction commits.
     */
    internal suspend fun hydrateConfirmedServerSnapshot(
        workspaceId: String,
        accountUid: String,
        serverInvoices: List<com.example.data.Invoice>,
        serverIncomes: List<com.example.data.IncomeRecord>,
        serverProfilePeriod: CyclePeriod?,
        snapshotFence: Long? = null,
    ) {
        requireAccountWorkspace(workspaceId, accountUid)
        val effectiveFence = snapshotFence ?: currentHydrationFence(workspaceId)

        // Allow deterministic pause/interleaving OUTSIDE any Room transaction or dispatch lock.
        onBeforeHydrationCommit?.invoke()

        val receiptRefsToCleanup = linkedSetOf<String>()

        dispatchMutex.withLock {
            requireAccountWorkspace(workspaceId, accountUid)
            if (activeWorkspaceId != null && (activeWorkspaceId != workspaceId || activeAccountUid != accountUid)) {
                return@withLock
            }

            localRepository.database.withTransaction {
                val ws = dao.getWorkspace(workspaceId) ?: return@withTransaction
                if (ws.workspaceType != LocalWorkspaceType.ACCOUNT ||
                    ws.accountUid != accountUid ||
                    !remoteRepository.isCurrentUser(accountUid)
                ) {
                    throw IllegalStateException("Workspace authority revoked before hydration commit")
                }

                val now = clockMs()
                val isStalePostAckSnapshot = effectiveFence < currentHydrationFence(workspaceId)
                val unconfirmed = dao.getUnconfirmedOutbox(workspaceId)
                val pendingInvoiceIds = unconfirmed
                    .filter { it.targetType == LocalOutboxTargetType.INVOICE }
                    .map { it.targetRecordId }
                    .toSet()
                val pendingIncomeIds = unconfirmed
                    .filter { it.targetType == LocalOutboxTargetType.INCOME }
                    .map { it.targetRecordId }
                    .toSet()
                val hasPendingPeriodOp = unconfirmed.any {
                    it.targetType == LocalOutboxTargetType.PROFILE_PERIOD ||
                        (it.targetType == LocalOutboxTargetType.INCOME && it.operationType == LocalOutboxOpType.CREATE)
                }

                // 1. Hydrate server invoices while preserving pending intents, tombstones, and revision monotonicity.
                val serverInvoiceIds = HashSet<String>(serverInvoices.size)
                for (serverInv in serverInvoices) {
                    serverInvoiceIds.add(serverInv.id)
                    if (serverInv.id in pendingInvoiceIds) {
                        continue
                    }
                    val existingLocal = dao.getInvoiceEntity(workspaceId, serverInv.id)
                    if (existingLocal != null) {
                        if (existingLocal.deletedLocally || existingLocal.remoteDeletedTombstone) {
                            continue
                        }
                        if (existingLocal.syncStatus == LocalSyncStatus.PENDING_SYNC ||
                            existingLocal.syncStatus == LocalSyncStatus.AMBIGUOUS ||
                            existingLocal.syncStatus == LocalSyncStatus.CONFLICT
                        ) {
                            continue
                        }
                        val localRev = existingLocal.remoteRevision
                        val remoteRev = serverInv.revision
                        if (localRev != null && remoteRev != null && remoteRev < localRev) {
                            continue
                        }
                    }
                    val nextGen = (existingLocal?.localGeneration ?: 0L) + 1L
                    val (invEntity, lineEntities) = LocalLedgerMappers.fromDomainInvoice(
                        workspaceId = workspaceId,
                        invoice = serverInv,
                        localGeneration = nextGen,
                        syncStatus = LocalSyncStatus.SYNCED,
                        nowMs = now,
                        deletedLocally = false,
                        remoteDeletedTombstone = false,
                        conflictMessage = null,
                    )
                    dao.upsertInvoiceAtomically(invEntity, lineEntities)
                }

                // Tombstone previously-synced invoices missing from server snapshot ONLY when snapshot is not stale.
                if (!isStalePostAckSnapshot) {
                    val allLocalInvoices = dao.getAllInvoicesWithItems(workspaceId)
                    for (localItem in allLocalInvoices) {
                        val inv = localItem.invoice
                        if (inv.invoiceId !in serverInvoiceIds &&
                            inv.invoiceId !in pendingInvoiceIds &&
                            inv.syncStatus == LocalSyncStatus.SYNCED &&
                            !inv.remoteDeletedTombstone
                        ) {
                            dao.upsertInvoice(
                                inv.copy(
                                    remoteDeletedTombstone = true,
                                    updatedAtMs = now,
                                )
                            )
                            inv.receiptRef?.let { receiptRefsToCleanup.add(it) }
                        }
                    }
                }

                // 2. Hydrate server incomes while preserving pending local intents.
                val serverIncomeIds = HashSet<String>(serverIncomes.size)
                for (serverInc in serverIncomes) {
                    serverIncomeIds.add(serverInc.id)
                    if (serverInc.id in pendingIncomeIds) {
                        continue
                    }
                    val existingLocal = dao.getIncomeEntity(workspaceId, serverInc.id)
                    if (existingLocal != null && (
                            existingLocal.deletedLocally ||
                                existingLocal.syncStatus == LocalSyncStatus.PENDING_SYNC ||
                                existingLocal.syncStatus == LocalSyncStatus.AMBIGUOUS ||
                                existingLocal.syncStatus == LocalSyncStatus.CONFLICT
                            )
                    ) {
                        continue
                    }
                    val nextGen = (existingLocal?.localGeneration ?: 0L) + 1L
                    val incEntity = LocalLedgerMappers.fromDomainIncome(
                        workspaceId = workspaceId,
                        income = serverInc,
                        localGeneration = nextGen,
                        syncStatus = LocalSyncStatus.SYNCED,
                        nowMs = now,
                        deletedLocally = false,
                        conflictMessage = null,
                    )
                    dao.upsertIncome(incEntity)
                }

                if (!isStalePostAckSnapshot) {
                    val allLocalIncomes = dao.getAllIncomes(workspaceId)
                    for (localInc in allLocalIncomes) {
                        if (localInc.incomeId !in serverIncomeIds &&
                            localInc.incomeId !in pendingIncomeIds &&
                            localInc.syncStatus == LocalSyncStatus.SYNCED
                        ) {
                            dao.deleteIncomeHard(workspaceId, localInc.incomeId)
                        }
                    }
                }

                // 3. Hydrate server selectedPeriod ONLY if no pending period mutation exists and snapshot is not stale.
                if (serverProfilePeriod != null && !hasPendingPeriodOp && !isStalePostAckSnapshot) {
                    val currentWs = dao.getWorkspace(workspaceId)
                    if (currentWs != null && currentWs.selectedPeriod != serverProfilePeriod.wireValue) {
                        dao.updateWorkspacePeriod(workspaceId, serverProfilePeriod.wireValue, now)
                    }
                }

                dao.updateWorkspaceCoverage(
                    workspaceId = workspaceId,
                    coverageState = LocalCloudCoverageState.HYDRATED_CONFIRMED,
                    lastConfirmedSyncMs = now,
                    updatedAtMs = now,
                )
            }
        }

        // Perform unreferenced receipt file cleanup strictly OUTSIDE DB transaction & dispatch lock.
        for (ref in receiptRefsToCleanup) {
            localRepository.receiptCustody.deleteIfUnreferenced(
                workspaceId = workspaceId,
                ownerScopeId = accountUid,
                receiptRef = ref,
            )
        }
        refreshStatusFromRoom(workspaceId = workspaceId)
    }

    /**
     * Dispatches all runnable outbox operations for [workspaceId] sequentially in persisted
     * monotonic sequence order. Atomically claims each op in Room before every remote call and
     * re-verifies [accountUid] ownership before/after each remote call.
     */
    suspend fun dispatchOutboxOnce(
        workspaceId: String,
        accountUid: String,
    ): OutboxDispatchSummary {
        val postDispatchCleanupRefs = linkedSetOf<String>()
        val postDispatchCustodyMarks = mutableListOf<Triple<String, String, String>>()

        val summary = dispatchMutex.withLock {
            if (LocalLedgerRepository.isGuestWorkspaceId(workspaceId)) {
                return@withLock OutboxDispatchSummary(0, 0, 0, 0)
            }
            if (!isAuthorizedFor(accountUid)) {
                val now = clockMs()
                localRepository.database.withTransaction {
                    dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.PENDING, LocalOutboxState.PAUSED_AUTH, now)
                    dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.AMBIGUOUS, LocalOutboxState.PAUSED_AUTH, now)
                }
                refreshStatusFromRoom(workspaceId, AccountSyncBadgeState.PAUSED_SIGNED_OUT, null)
                return@withLock OutboxDispatchSummary(0, 0, 0, 1)
            }

            val ws = dao.getWorkspace(workspaceId)
            if (ws != null && ws.workspaceType == LocalWorkspaceType.ACCOUNT && ws.accountUid != accountUid) {
                throw IllegalArgumentException(
                    "Cross-account outbox dispatch refused: workspace $workspaceId belongs to another account"
                )
            }
            if (ws == null || ws.workspaceType != LocalWorkspaceType.ACCOUNT) {
                return@withLock OutboxDispatchSummary(0, 0, 0, 1)
            }

            // Crash-recovery guard: promote any stranded IN_FLIGHT op to AMBIGUOUS before executing.
            val startupNow = clockMs()
            localRepository.database.withTransaction {
                dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.IN_FLIGHT, LocalOutboxState.AMBIGUOUS, startupNow)
                dao.transitionOutboxStateBulk(workspaceId, LocalOutboxState.PAUSED_AUTH, LocalOutboxState.PENDING, startupNow)
            }

            val queue = LocalOperationCodec.sortOutboxChronologically(dao.getUnconfirmedOutbox(workspaceId))
            if (queue.isEmpty()) {
                refreshStatusFromRoom(workspaceId)
                return@withLock OutboxDispatchSummary(0, 0, 0, 0)
            }

            var confirmed = 0
            var conflicts = 0
            var deferred = 0
            var paused = 0
            val blockedRecordKeys = mutableSetOf<String>()

            val lastRunnablePeriodIndex = queue.indexOfLast {
                it.targetType == LocalOutboxTargetType.PROFILE_PERIOD &&
                    (it.state == LocalOutboxState.PENDING || it.state == LocalOutboxState.AMBIGUOUS)
            }
            val lastRunnableAnyPeriodSetterIndex = queue.indexOfLast {
                (it.state == LocalOutboxState.PENDING || it.state == LocalOutboxState.AMBIGUOUS) && (
                    it.targetType == LocalOutboxTargetType.PROFILE_PERIOD ||
                        (it.targetType == LocalOutboxTargetType.INCOME && it.operationType == LocalOutboxOpType.CREATE)
                    )
            }

            for ((index, op) in queue.withIndex()) {
                val recordKey = "${op.targetType}:${op.targetRecordId}"
                if (recordKey in blockedRecordKeys) {
                    continue
                }
                if (op.accountUid != accountUid || !isAuthorizedFor(accountUid)) {
                    dao.updateOutboxOperationStatus(
                        operationId = op.operationId,
                        newState = LocalOutboxState.PAUSED_AUTH,
                        attemptCount = op.attemptCount,
                        lastAttemptMs = op.lastAttemptMs,
                        lastErrorMessage = "توقفت المزامنة لتغيّر الحساب",
                        conflictExistingId = op.conflictExistingId,
                        updatedAtMs = clockMs(),
                    )
                    paused++
                    blockedRecordKeys.add(recordKey)
                    continue
                }
                if (op.state == LocalOutboxState.CONFLICT) {
                    conflicts++
                    blockedRecordKeys.add(recordKey)
                    continue
                }
                if (op.state != LocalOutboxState.PENDING && op.state != LocalOutboxState.AMBIGUOUS) {
                    continue
                }

                // Coalesce ONLY strictly earlier UNATTEMPTED PENDING period ops; never drop AMBIGUOUS/attempted ops.
                if (op.targetType == LocalOutboxTargetType.PROFILE_PERIOD &&
                    index < lastRunnablePeriodIndex &&
                    op.state == LocalOutboxState.PENDING &&
                    op.attemptCount == 0
                ) {
                    val now = clockMs()
                    dao.updateOutboxOperationStatus(
                        operationId = op.operationId,
                        newState = LocalOutboxState.CONFIRMED,
                        attemptCount = op.attemptCount,
                        lastAttemptMs = now,
                        lastErrorMessage = null,
                        conflictExistingId = null,
                        updatedAtMs = now,
                    )
                    confirmed++
                    continue
                }

                onBeforeOutboxClaim?.invoke(op)

                val attemptNow = clockMs()
                val nextAttempt = op.attemptCount + 1
                val claimedRows = dao.claimOutboxOperation(
                    operationId = op.operationId,
                    workspaceId = workspaceId,
                    accountUid = accountUid,
                    nextAttempt = nextAttempt,
                    attemptNowMs = attemptNow,
                )
                if (claimedRows == 0) {
                    // Canceled or superseded atomically before claim -> skip with ZERO remote writes.
                    continue
                }

                val isAmbiguousRetry = op.attemptCount > 0 || op.state == LocalOutboxState.AMBIGUOUS
                val hasLaterPeriodSetter = index < lastRunnableAnyPeriodSetterIndex

                when (
                    val outcome = executeSingleOutboxOp(
                        op = op,
                        accountUid = accountUid,
                        isAmbiguousRetry = isAmbiguousRetry,
                        hasLaterPeriodSetter = hasLaterPeriodSetter,
                    )
                ) {
                    is OpOutcome.Confirmed -> {
                        commitConfirmedOutcomeInTx(
                            op = op,
                            accountUid = accountUid,
                            nextAttempt = nextAttempt,
                            attemptNow = attemptNow,
                            outcome = outcome,
                            cleanupRefsOut = postDispatchCleanupRefs,
                            custodyMarksOut = postDispatchCustodyMarks,
                        )
                        confirmed++
                    }
                    is OpOutcome.Conflict -> {
                        localRepository.database.withTransaction {
                            dao.updateOutboxOperationStatus(
                                operationId = op.operationId,
                                newState = LocalOutboxState.CONFLICT,
                                attemptCount = nextAttempt,
                                lastAttemptMs = attemptNow,
                                lastErrorMessage = outcome.message,
                                conflictExistingId = outcome.existingId,
                                updatedAtMs = clockMs(),
                            )
                            markLocalRecordConflict(op, outcome.message)
                        }
                        conflicts++
                        blockedRecordKeys.add(recordKey)
                    }
                    is OpOutcome.RetryableFailure -> {
                        localRepository.database.withTransaction {
                            dao.updateOutboxOperationStatus(
                                operationId = op.operationId,
                                newState = LocalOutboxState.AMBIGUOUS,
                                attemptCount = nextAttempt,
                                lastAttemptMs = attemptNow,
                                lastErrorMessage = outcome.message,
                                conflictExistingId = op.conflictExistingId,
                                updatedAtMs = clockMs(),
                            )
                            markLocalRecordAmbiguous(op, outcome.message)
                        }
                        deferred++
                        blockedRecordKeys.add(recordKey)
                    }
                    is OpOutcome.AuthPaused -> {
                        dao.updateOutboxOperationStatus(
                            operationId = op.operationId,
                            newState = LocalOutboxState.PAUSED_AUTH,
                            attemptCount = nextAttempt,
                            lastAttemptMs = attemptNow,
                            lastErrorMessage = outcome.message,
                            conflictExistingId = op.conflictExistingId,
                            updatedAtMs = clockMs(),
                        )
                        paused++
                        blockedRecordKeys.add(recordKey)
                    }
                }
            }

            OutboxDispatchSummary(
                confirmedCount = confirmed,
                conflictCount = conflicts,
                failedOrDeferredCount = deferred,
                pausedAuthCount = paused,
            )
        }

        // Post-commit receipt custody updates and unreferenced file cleanup outside DB transaction & dispatch lock.
        for ((ref, custodyState, recordId) in postDispatchCustodyMarks) {
            localRepository.receiptCustody.markCustody(
                workspaceId = workspaceId,
                receiptRef = ref,
                custodyState = custodyState,
                ownerRecordId = recordId,
            )
        }
        for (ref in postDispatchCleanupRefs) {
            localRepository.receiptCustody.deleteIfUnreferenced(
                workspaceId = workspaceId,
                ownerScopeId = accountUid,
                receiptRef = ref,
            )
        }
        refreshStatusFromRoom(workspaceId)
        return summary
    }

    private sealed interface OpOutcome {
        data class Confirmed(
            val confirmedInvoiceRevision: Int? = null,
            val invoicePayload: LocalOperationCodec.InvoiceOperationPayload? = null,
            val isInvoiceDeleted: Boolean = false,
            val isIncomeDeleted: Boolean = false,
            val followUpPeriodToEnqueue: CyclePeriod? = null,
        ) : OpOutcome

        data class Conflict(val message: String, val existingId: String?) : OpOutcome
        data class RetryableFailure(val message: String) : OpOutcome
        data class AuthPaused(val message: String) : OpOutcome
    }

    private suspend fun commitConfirmedOutcomeInTx(
        op: LocalOutboxOperationEntity,
        accountUid: String,
        nextAttempt: Int,
        attemptNow: Long,
        outcome: OpOutcome.Confirmed,
        cleanupRefsOut: MutableSet<String>,
        custodyMarksOut: MutableList<Triple<String, String, String>>,
    ) {
        val now = clockMs()
        localRepository.database.withTransaction {
            dao.updateOutboxOperationStatus(
                operationId = op.operationId,
                newState = LocalOutboxState.CONFIRMED,
                attemptCount = nextAttempt,
                lastAttemptMs = attemptNow,
                lastErrorMessage = null,
                conflictExistingId = null,
                updatedAtMs = now,
            )
            bumpHydrationFence(op.workspaceId)

            val remainingForRecord = LocalOperationCodec.sortOutboxChronologically(
                dao.getUnconfirmedOutboxForRecord(op.workspaceId, op.targetType, op.targetRecordId)
            )

            when (op.targetType) {
                LocalOutboxTargetType.INVOICE -> {
                    val current = dao.getInvoiceEntity(op.workspaceId, op.targetRecordId)
                    val payload = outcome.invoicePayload
                    if (outcome.isInvoiceDeleted) {
                        if (current != null) {
                            dao.upsertInvoice(
                                current.copy(
                                    deletedLocally = true,
                                    remoteDeletedTombstone = true,
                                    remoteRevision = outcome.confirmedInvoiceRevision ?: current.remoteRevision,
                                    syncStatus = LocalSyncStatus.SYNCED,
                                    conflictMessage = null,
                                )
                            )
                            current.receiptRef?.let { cleanupRefsOut.add(it) }
                        }
                        payload?.receiptRef?.let { cleanupRefsOut.add(it) }
                        payload?.previousCommittedReceiptRef?.let { cleanupRefsOut.add(it) }
                    } else if (current != null) {
                        val hasNewerLocalState = remainingForRecord.isNotEmpty() ||
                            (payload?.targetLocalGeneration != null && current.localGeneration > payload.targetLocalGeneration)
                        val nextSyncStatus = if (hasNewerLocalState) {
                            LocalSyncStatus.PENDING_SYNC
                        } else {
                            LocalSyncStatus.SYNCED
                        }
                        val nextRev = outcome.confirmedInvoiceRevision ?: current.remoteRevision ?: 1
                        dao.upsertInvoice(
                            current.copy(
                                storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION.name,
                                schemaVersion = InvoiceV2Codec.SCHEMA_VERSION_V2,
                                remoteRevision = nextRev,
                                legacyFingerprint = null,
                                syncStatus = nextSyncStatus,
                                conflictMessage = null,
                            )
                        )

                        val committedRef = payload?.receiptRef
                        if (committedRef != null) {
                            // Propagate newly committed receipt reference onto the next pending mutating
                            // outbox operation for this invoice so it cannot be deleted before that edit resolves.
                            val nextMutatingOp = remainingForRecord.firstOrNull {
                                it.operationType == LocalOutboxOpType.UPDATE ||
                                    it.operationType == LocalOutboxOpType.UPGRADE_V1_TO_V2 ||
                                    it.operationType == LocalOutboxOpType.DELETE
                            }
                            if (nextMutatingOp != null) {
                                val nextDecoded = runCatching {
                                    LocalOperationCodec.decodeInvoicePayload(nextMutatingOp.payloadJson)
                                }.getOrNull()
                                if (nextDecoded != null &&
                                    nextDecoded.receiptRef != committedRef &&
                                    nextDecoded.previousCommittedReceiptRef == null
                                ) {
                                    val receiptMeta = dao.getReceipt(op.workspaceId, committedRef)
                                    val updatedJson = LocalOperationCodec.attachPreviousCommittedReceiptToInvoicePayload(
                                        payloadJson = nextMutatingOp.payloadJson,
                                        previousCommittedReceiptRef = committedRef,
                                        previousCommittedReceiptSha256 = receiptMeta?.sha256,
                                    )
                                    dao.updateOutboxPayloadJson(nextMutatingOp.operationId, updatedJson, now)
                                }
                            }
                            custodyMarksOut.add(
                                Triple(
                                    committedRef,
                                    if (hasNewerLocalState) LocalReceiptCustodyState.HELD_BY_OUTBOX else LocalReceiptCustodyState.COMMITTED,
                                    op.targetRecordId,
                                )
                            )
                        }

                        val prevCommitted = payload?.previousCommittedReceiptRef
                        if (prevCommitted != null && prevCommitted != committedRef) {
                            cleanupRefsOut.add(prevCommitted)
                        }
                    }
                }

                LocalOutboxTargetType.INCOME -> {
                    if (outcome.isIncomeDeleted) {
                        dao.deleteIncomeHard(op.workspaceId, op.targetRecordId)
                    } else {
                        val current = dao.getIncomeEntity(op.workspaceId, op.targetRecordId)
                        if (current != null) {
                            val nextSyncStatus = if (remainingForRecord.isNotEmpty()) {
                                LocalSyncStatus.PENDING_SYNC
                            } else {
                                LocalSyncStatus.SYNCED
                            }
                            dao.upsertIncome(
                                current.copy(
                                    syncStatus = nextSyncStatus,
                                    conflictMessage = null,
                                )
                            )
                        }
                        val followUpPeriod = outcome.followUpPeriodToEnqueue
                        if (followUpPeriod != null) {
                            val remainingWorkspaceOps = LocalOperationCodec.sortOutboxChronologically(
                                dao.getUnconfirmedOutbox(op.workspaceId)
                            )
                            val thisSeq = LocalOperationCodec.extractOutboxSequence(op) ?: 0L
                            val hasNewerPeriodIntent = remainingWorkspaceOps.any { other ->
                                val otherSeq = LocalOperationCodec.extractOutboxSequence(other) ?: 0L
                                otherSeq > thisSeq && (
                                    other.targetType == LocalOutboxTargetType.PROFILE_PERIOD ||
                                        (other.targetType == LocalOutboxTargetType.INCOME && other.operationType == LocalOutboxOpType.CREATE)
                                    )
                            }
                            if (!hasNewerPeriodIntent) {
                                val followUpSeq = localRepository.nextMonotonicOutboxSequenceInTx(op.workspaceId, now)
                                dao.upsertOutboxOperation(
                                    LocalOutboxOperationEntity(
                                        operationId = localRepository.generateSequencedOperationId(followUpSeq),
                                        workspaceId = op.workspaceId,
                                        accountUid = accountUid,
                                        targetType = LocalOutboxTargetType.PROFILE_PERIOD,
                                        operationType = LocalOutboxOpType.UPDATE_PERIOD,
                                        targetRecordId = accountUid,
                                        payloadJson = LocalOperationCodec.encodePeriodPayload(
                                            LocalOperationCodec.PeriodOperationPayload(
                                                period = followUpPeriod,
                                                clientSeq = followUpSeq,
                                            )
                                        ),
                                        expectedRemoteRevision = null,
                                        expectedLegacyFingerprint = null,
                                        expectedIncomeTargetJson = null,
                                        state = LocalOutboxState.PENDING,
                                        attemptCount = 0,
                                        lastAttemptMs = null,
                                        lastErrorMessage = null,
                                        conflictExistingId = null,
                                        createdAtMs = now,
                                        updatedAtMs = now,
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeSingleOutboxOp(
        op: LocalOutboxOperationEntity,
        accountUid: String,
        isAmbiguousRetry: Boolean,
        hasLaterPeriodSetter: Boolean,
    ): OpOutcome {
        if (!isAuthorizedFor(accountUid)) {
            return OpOutcome.AuthPaused("تسجيل الدخول مطلوب لإكمال المزامنة")
        }
        return try {
            when (op.targetType) {
                LocalOutboxTargetType.INVOICE -> executeInvoiceOp(op, accountUid, isAmbiguousRetry)
                LocalOutboxTargetType.INCOME -> executeIncomeOp(op, accountUid, isAmbiguousRetry, hasLaterPeriodSetter)
                LocalOutboxTargetType.PROFILE_PERIOD -> executePeriodOp(op, accountUid)
                else -> OpOutcome.Conflict("نوع عملية غير معروف", null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvoiceConflictException) {
            OpOutcome.Conflict(e.message ?: "تعارض في المزامنة", e.existingInvoiceId)
        } catch (e: InvoiceAuthoritativeReadException) {
            OpOutcome.RetryableFailure(e.message ?: "تعذر التحقق من الخادم")
        } catch (e: InvoiceDataIntegrityException) {
            OpOutcome.Conflict("تعذر التحقق من سلامة بيانات الفاتورة", null)
        } catch (e: IncomeDataIntegrityException) {
            OpOutcome.Conflict("تعذر التحقق من سلامة بيانات الدخل", null)
        } catch (e: IllegalStateException) {
            if (!isAuthorizedFor(accountUid)) {
                OpOutcome.AuthPaused("تغيّرت جلسة الحساب")
            } else {
                OpOutcome.RetryableFailure(e.message ?: "تعذر إكمال المزامنة")
            }
        } catch (e: Exception) {
            OpOutcome.RetryableFailure(e.message ?: "تعذر إكمال المزامنة")
        }
    }

    private suspend fun executeInvoiceOp(
        op: LocalOutboxOperationEntity,
        accountUid: String,
        isAmbiguousRetry: Boolean,
    ): OpOutcome {
        val payload = LocalOperationCodec.decodeInvoicePayload(op.payloadJson)
        val categories = payload.categories.map { InvoiceCategory.fromWire(it) }.distinct()
        val lineItems = payload.toInvoiceLineItems()

        return when (op.operationType) {
            LocalOutboxOpType.CREATE -> {
                val res = remoteRepository.addInvoice(
                    userId = accountUid,
                    title = payload.title,
                    amount = InvoiceDraftLogic.minorUnitsToDouble(payload.amountMinor),
                    categories = categories,
                    hasReceiptPhoto = payload.hasReceiptPhoto,
                    receiptPhotoUri = payload.receiptRef,
                    notes = payload.notes,
                    lineItems = lineItems,
                    invoiceDateMs = payload.invoiceDateMs,
                    currencyCode = payload.currencyCode,
                    customCurrencyLabel = payload.customCurrencyLabel,
                    pendingInvoiceId = op.targetRecordId,
                    expectedSubmittedIntent = payload.toNormalizedCreateIntent(),
                )
                res.fold(
                    onSuccess = {
                        OpOutcome.Confirmed(
                            confirmedInvoiceRevision = 1,
                            invoicePayload = payload,
                        )
                    },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            LocalOutboxOpType.UPDATE,
            LocalOutboxOpType.UPGRADE_V1_TO_V2 -> {
                val local = dao.getInvoiceEntity(op.workspaceId, op.targetRecordId)
                val depId = payload.dependsOnOperationId
                val resolvedBaseRev: Int? = if (depId != null) {
                    val depOp = dao.getOutboxOperation(depId)
                    if (depOp != null && depOp.state != LocalOutboxState.CONFIRMED) {
                        return OpOutcome.RetryableFailure("بانتظار تأكيد العملية السابقة للفاتورة")
                    }
                    local?.remoteRevision
                        ?: return OpOutcome.Conflict("لا يتوفر إصدار مؤكد من العملية السابقة للفاتورة", null)
                } else {
                    payload.baseRevision ?: local?.remoteRevision
                }

                val effectiveStorageFormat = if (op.operationType == LocalOutboxOpType.UPGRADE_V1_TO_V2) {
                    InvoiceStorageFormat.LEGACY_V1
                } else {
                    InvoiceStorageFormat.V2_SUBCOLLECTION
                }

                val base = payload.toEditBase().copy(
                    storageFormat = effectiveStorageFormat,
                    baseRevision = resolvedBaseRev,
                    legacyFingerprint = if (effectiveStorageFormat == InvoiceStorageFormat.LEGACY_V1) {
                        payload.legacyFingerprint ?: local?.legacyFingerprint
                    } else {
                        null
                    },
                )
                val res = remoteRepository.updateInvoice(
                    userId = accountUid,
                    invoiceId = op.targetRecordId,
                    title = payload.title,
                    amount = InvoiceDraftLogic.minorUnitsToDouble(payload.amountMinor),
                    categories = categories,
                    hasReceiptPhoto = payload.hasReceiptPhoto,
                    receiptPhotoUri = payload.receiptRef,
                    notes = payload.notes,
                    lineItems = lineItems,
                    invoiceDateMs = payload.invoiceDateMs,
                    currencyCode = payload.currencyCode,
                    customCurrencyLabel = payload.customCurrencyLabel,
                    editBase = base,
                    reconcileAmbiguous = isAmbiguousRetry,
                )
                res.fold(
                    onSuccess = {
                        val nextRev = if (op.operationType == LocalOutboxOpType.UPGRADE_V1_TO_V2) {
                            1
                        } else {
                            (resolvedBaseRev ?: local?.remoteRevision ?: 0) + 1
                        }
                        OpOutcome.Confirmed(
                            confirmedInvoiceRevision = nextRev,
                            invoicePayload = payload,
                        )
                    },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            LocalOutboxOpType.DELETE -> {
                val local = dao.getInvoiceEntity(op.workspaceId, op.targetRecordId)
                val depId = payload.dependsOnOperationId
                val resolvedBase = if (depId != null) {
                    val depOp = dao.getOutboxOperation(depId)
                    if (depOp != null && depOp.state != LocalOutboxState.CONFIRMED) {
                        return OpOutcome.RetryableFailure("بانتظار تأكيد العملية السابقة قبل الحذف")
                    }
                    val localFmt = local?.storageFormat?.let {
                        runCatching { InvoiceStorageFormat.valueOf(it) }.getOrNull()
                    } ?: payload.storageFormat
                    payload.toEditBase().copy(
                        storageFormat = localFmt,
                        baseRevision = local?.remoteRevision ?: payload.baseRevision,
                        baseItemCount = local?.remoteItemCount ?: payload.baseItemCount,
                        legacyFingerprint = if (localFmt == InvoiceStorageFormat.V2_SUBCOLLECTION) {
                            null
                        } else {
                            payload.legacyFingerprint ?: local?.legacyFingerprint
                        },
                    )
                } else {
                    payload.toEditBase()
                }
                val res = remoteRepository.deleteInvoice(
                    userId = accountUid,
                    invoiceId = op.targetRecordId,
                    editBase = resolvedBase,
                    reconcileAmbiguous = isAmbiguousRetry,
                )
                res.fold(
                    onSuccess = {
                        val tombstoneRev = resolvedBase.baseRevision?.plus(1)
                        OpOutcome.Confirmed(
                            confirmedInvoiceRevision = tombstoneRev,
                            invoicePayload = payload,
                            isInvoiceDeleted = true,
                        )
                    },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            else -> OpOutcome.Conflict("عملية فاتورة غير مدعومة", null)
        }
    }

    private suspend fun executeIncomeOp(
        op: LocalOutboxOperationEntity,
        accountUid: String,
        isAmbiguousRetry: Boolean,
        hasLaterPeriodSetter: Boolean,
    ): OpOutcome {
        return when (op.operationType) {
            LocalOutboxOpType.CREATE -> {
                val payload = LocalOperationCodec.decodeIncomePayload(op.payloadJson)
                val res = remoteRepository.addIncomeWithPeriod(
                    userId = accountUid,
                    amount = InvoiceDraftLogic.minorUnitsToDouble(payload.amountMinor),
                    periodType = payload.periodType,
                    cycleLabel = payload.cycleLabel,
                    cycleStartLabel = payload.cycleStartLabel,
                    source = payload.source,
                    recordedAtMs = payload.recordedAtMs,
                    pendingIncomeId = op.targetRecordId,
                    expectedSubmittedIntent = payload.toNormalizedCreateIntent(),
                    skipPeriodReplayIfIncomeAlreadyCommitted = isAmbiguousRetry && hasLaterPeriodSetter,
                )
                res.fold(
                    onSuccess = { outcome ->
                        when (outcome) {
                            is IncomeSaveOutcome.FullSuccess -> OpOutcome.Confirmed()
                            is IncomeSaveOutcome.IncomeSavedPeriodUpdateFailed -> OpOutcome.Confirmed(
                                followUpPeriodToEnqueue = outcome.periodType,
                            )
                        }
                    },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            LocalOutboxOpType.HISTORICAL_INCOME_CREATE -> {
                val payload = LocalOperationCodec.decodeIncomePayload(op.payloadJson)
                val res = remoteRepository.addHistoricalIncomeOnly(
                    userId = accountUid,
                    amount = InvoiceDraftLogic.minorUnitsToDouble(payload.amountMinor),
                    periodType = payload.periodType,
                    cycleLabel = payload.cycleLabel,
                    cycleStartLabel = payload.cycleStartLabel,
                    source = payload.source,
                    recordedAtMs = payload.recordedAtMs,
                    pendingIncomeId = op.targetRecordId,
                    expectedSubmittedIntent = payload.toNormalizedCreateIntent(),
                )
                res.fold(
                    onSuccess = { OpOutcome.Confirmed() },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            LocalOutboxOpType.DELETE -> {
                val target = op.expectedIncomeTargetJson?.let {
                    LocalOperationCodec.decodeIncomeDeleteTarget(it)
                }
                val res = remoteRepository.deleteIncome(
                    userId = accountUid,
                    incomeId = op.targetRecordId,
                    expectedTarget = target,
                    reconcileAmbiguous = isAmbiguousRetry,
                )
                res.fold(
                    onSuccess = { OpOutcome.Confirmed(isIncomeDeleted = true) },
                    onFailure = { mapFailureToOutcome(it, accountUid) },
                )
            }

            else -> OpOutcome.Conflict("عملية دخل غير مدعومة", null)
        }
    }

    private suspend fun executePeriodOp(
        op: LocalOutboxOperationEntity,
        accountUid: String,
    ): OpOutcome {
        val payload = LocalOperationCodec.decodePeriodPayload(op.payloadJson)
        val res = remoteRepository.updateSelectedPeriod(accountUid, payload.period)
        return res.fold(
            onSuccess = { OpOutcome.Confirmed() },
            onFailure = { mapFailureToOutcome(it, accountUid) },
        )
    }

    private fun mapFailureToOutcome(err: Throwable, accountUid: String): OpOutcome = when {
        !isAuthorizedFor(accountUid) -> OpOutcome.AuthPaused("تغيّرت جلسة الحساب")
        err is InvoiceConflictException -> OpOutcome.Conflict(
            message = err.message ?: "تعارض في المزامنة",
            existingId = err.existingInvoiceId,
        )
        err is InvoiceDataIntegrityException -> OpOutcome.Conflict("تعذر التحقق من سلامة بيانات الفاتورة", null)
        err is IncomeDataIntegrityException -> OpOutcome.Conflict("تعذر التحقق من سلامة بيانات الدخل", null)
        err is InvoiceAuthoritativeReadException -> OpOutcome.RetryableFailure(
            err.message ?: "تعذر التحقق من حالة الحفظ على الخادم"
        )
        else -> OpOutcome.RetryableFailure(err.message ?: "تعذر إكمال المزامنة؛ سيتم إعادة المحاولة")
    }

    private suspend fun markLocalRecordConflict(op: LocalOutboxOperationEntity, message: String) {
        when (op.targetType) {
            LocalOutboxTargetType.INVOICE -> {
                val inv = dao.getInvoiceEntity(op.workspaceId, op.targetRecordId) ?: return
                dao.upsertInvoice(
                    inv.copy(
                        syncStatus = LocalSyncStatus.CONFLICT,
                        conflictMessage = message,
                    )
                )
            }
            LocalOutboxTargetType.INCOME -> {
                val inc = dao.getIncomeEntity(op.workspaceId, op.targetRecordId) ?: return
                dao.upsertIncome(
                    inc.copy(
                        syncStatus = LocalSyncStatus.CONFLICT,
                        conflictMessage = message,
                    )
                )
            }
        }
    }

    private suspend fun markLocalRecordAmbiguous(op: LocalOutboxOperationEntity, message: String) {
        when (op.targetType) {
            LocalOutboxTargetType.INVOICE -> {
                val inv = dao.getInvoiceEntity(op.workspaceId, op.targetRecordId) ?: return
                dao.upsertInvoice(
                    inv.copy(
                        syncStatus = LocalSyncStatus.AMBIGUOUS,
                        conflictMessage = message,
                    )
                )
            }
            LocalOutboxTargetType.INCOME -> {
                val inc = dao.getIncomeEntity(op.workspaceId, op.targetRecordId) ?: return
                dao.upsertIncome(
                    inc.copy(
                        syncStatus = LocalSyncStatus.AMBIGUOUS,
                        conflictMessage = message,
                    )
                )
            }
        }
    }

    suspend fun refreshStatusFromRoom(
        workspaceId: String,
        overrideBadge: AccountSyncBadgeState? = null,
        overrideMessage: String? = null,
    ) {
        val snap = localRepository.readWorkspaceSnapshotAtomically(workspaceId)
        val ws = snap.workspace
        if (ws == null || ws.workspaceType == LocalWorkspaceType.GUEST) {
            setGuestLocalOnlyStatus()
            return
        }
        val pendingCount = snap.pendingSyncCount
        val conflictCount = snap.conflictCount
        val isHydrated = ws.cloudCoverageState == LocalCloudCoverageState.HYDRATED_CONFIRMED

        val badge = overrideBadge ?: when {
            conflictCount > 0 -> AccountSyncBadgeState.CONFLICT
            pendingCount > 0 -> AccountSyncBadgeState.PENDING_OFFLINE
            !isHydrated -> AccountSyncBadgeState.SYNCING
            else -> AccountSyncBadgeState.SYNCED
        }
        val msg = overrideMessage ?: when (badge) {
            AccountSyncBadgeState.SYNCED -> "متزامن"
            AccountSyncBadgeState.PENDING_OFFLINE -> "بانتظار المزامنة"
            AccountSyncBadgeState.CONFLICT -> "يوجد تعارض يحتاج مراجعة"
            AccountSyncBadgeState.SYNCING -> "جارٍ المزامنة..."
            AccountSyncBadgeState.ERROR_RETRYABLE -> "تعذر المزامنة • بياناتك محفوظة محلياً"
            AccountSyncBadgeState.LOCAL_ONLY_GUEST -> "تم الحفظ على هذا الجهاز"
            AccountSyncBadgeState.PAUSED_SIGNED_OUT -> null
        }

        _syncStatus.value = AccountSyncStatus(
            badge = badge,
            pendingCount = pendingCount,
            conflictCount = conflictCount,
            isHydratedFromServer = isHydrated,
            lastConfirmedSyncMs = ws.lastConfirmedSyncMs,
            message = msg,
        )
    }
}
