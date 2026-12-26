package com.example.data

import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic JVM contract tests for A04 (income exact create/retry/atomic period),
 * A05 (CAS income delete), and A10 (strict profile/income decoding, init race, and
 * sequenced period preference updates) exercising real FawateeriRepository + FawateeriViewModel
 * over a simulated test-only IncomeDataSource double.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IncomeOperationContractTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class NoopInvoiceDataSource : InvoiceDataSource {
        override fun generateInvoiceId(uid: String): String = "inv_unused"
        override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> = flowOf(
            RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false)
        )
        override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? = null
        override suspend fun getInvoiceLineItems(uid: String, invoiceId: String, fromServer: Boolean): RawCollectionSnapshot =
            RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false)
        override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {}
        override suspend fun deleteLegacyParent(uid: String, invoiceId: String) {}
        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (currentServerParent: RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) {}
    }

    private class FakeIncomeDataSource : IncomeDataSource {
        private val idCounter = AtomicInteger(1)
        private val tsSeconds = AtomicInteger(1_736_000_000)

        val profiles = ConcurrentHashMap<String, Map<String, Any?>>()
        val incomes = ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Any?>>>()

        private val profileFlows = ConcurrentHashMap<String, MutableSharedFlow<RawDocumentLookupResult>>()
        private val incomeFlows = ConcurrentHashMap<String, MutableSharedFlow<RawCollectionSnapshot>>()

        var failCommitAfterApply: Exception? = null
        var failPeriodUpdateInAtomicCommit: Boolean = false
        var failStandalonePeriodUpdateWith: Exception? = null
        var incomeLookupOverride: ((String, String) -> RawDocumentLookupResult?)? = null
        var onPeriodUpdate: (suspend (CyclePeriod) -> Unit)? = null
        var onBeforeDeleteIncome: ((String) -> Unit)? = null
        var deleteReadCached: Boolean = false
        val deleteCalls = AtomicInteger(0)
        val incomeCommitCount = AtomicInteger(0)

        private fun nextTs(): Timestamp = Timestamp(tsSeconds.incrementAndGet().toLong(), 0)

        private fun resolveTimestamps(payload: Map<String, Any>): Map<String, Any?> {
            val ts = nextTs()
            return payload.mapValues { (_, v) -> if (v is FieldValue) ts else v }
        }

        private fun profileFlow(uid: String): MutableSharedFlow<RawDocumentLookupResult> =
            profileFlows.computeIfAbsent(uid) {
                MutableSharedFlow<RawDocumentLookupResult>(replay = 1, extraBufferCapacity = 16).apply {
                    tryEmit(currentProfileLookup(uid))
                }
            }

        private fun incomeFlow(uid: String): MutableSharedFlow<RawCollectionSnapshot> =
            incomeFlows.computeIfAbsent(uid) {
                MutableSharedFlow<RawCollectionSnapshot>(replay = 1, extraBufferCapacity = 16).apply {
                    tryEmit(currentIncomeSnapshot(uid))
                }
            }

        private fun currentProfileLookup(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false): RawDocumentLookupResult {
            val map = profiles[uid]
            return RawDocumentLookupResult(
                document = map?.let { RawDocument(uid, it, isFromCache, hasPendingWrites) },
                isFromCache = isFromCache,
                hasPendingWrites = hasPendingWrites,
            )
        }

        private fun currentIncomeSnapshot(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false): RawCollectionSnapshot {
            val docs = incomes[uid].orEmpty().entries.map { (id, data) ->
                RawDocument(id, data, isFromCache, hasPendingWrites)
            }
            return RawCollectionSnapshot(docs, isFromCache, hasPendingWrites)
        }

        fun emitProfile(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false) {
            profileFlow(uid).tryEmit(currentProfileLookup(uid, isFromCache, hasPendingWrites))
        }

        fun emitIncomes(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false) {
            incomeFlow(uid).tryEmit(currentIncomeSnapshot(uid, isFromCache, hasPendingWrites))
        }

        fun seedProfile(uid: String, period: String = "MONTHLY", seededDefaults: Boolean = false) {
            val ts = nextTs()
            profiles[uid] = mapOf(
                "userId" to uid,
                "selectedPeriod" to period,
                "seededDefaults" to seededDefaults,
                "createdAt" to ts,
                "updatedAt" to ts,
            )
            emitProfile(uid)
        }

        fun seedIncome(
            uid: String,
            incomeId: String,
            amount: Any = 5000.0,
            periodType: String = "MONTHLY",
            cycleLabel: String = "مارس",
            cycleStartLabel: String = "1 مارس",
            recordedAtMs: Long = 1_736_000_000_000L,
            ownerUid: String = uid,
        ) {
            val ts = nextTs()
            incomes.computeIfAbsent(uid) { ConcurrentHashMap() }[incomeId] = mapOf(
                "userId" to ownerUid,
                "amount" to amount,
                "periodType" to periodType,
                "cycleLabel" to cycleLabel,
                "cycleStartLabel" to cycleStartLabel,
                "recordedAtMs" to recordedAtMs,
                "createdAt" to ts,
                "updatedAt" to ts,
            )
            emitIncomes(uid)
        }

        override fun generateIncomeId(uid: String): String = "inc_gen_${idCounter.getAndIncrement()}"

        override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> = profileFlow(uid)

        override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> = incomeFlow(uid)

        override suspend fun getUserProfileResult(uid: String, fromServer: Boolean): RawDocumentLookupResult =
            currentProfileLookup(uid)

        override suspend fun getIncomeResult(uid: String, incomeId: String, fromServer: Boolean): RawDocumentLookupResult {
            incomeLookupOverride?.invoke(uid, incomeId)?.let { return it }
            val existing = incomes[uid]?.get(incomeId)
            return RawDocumentLookupResult(
                document = existing?.let { RawDocument(incomeId, it, isFromCache = false, hasPendingWrites = false) },
                isFromCache = false,
                hasPendingWrites = false,
            )
        }

        override suspend fun ensureProfileInitializedCas(
            uid: String,
            buildInitialProfile: () -> Map<String, Any>,
        ) {
            if (!profiles.containsKey(uid)) {
                profiles[uid] = resolveTimestamps(buildInitialProfile())
                emitProfile(uid)
            }
        }

        override suspend fun updateSelectedPeriodCas(
            uid: String,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
        ) {
            onPeriodUpdate?.invoke(period)
            failStandalonePeriodUpdateWith?.let { err ->
                failStandalonePeriodUpdateWith = null
                throw err
            }
            val current = profiles[uid]
            if (current == null) {
                profiles[uid] = resolveTimestamps(buildInitialProfile(period))
            } else {
                val updated = current.toMutableMap()
                updated["selectedPeriod"] = period.wireValue
                updated["updatedAt"] = nextTs()
                profiles[uid] = updated
            }
            emitProfile(uid)
        }

        override suspend fun commitIncomeAndPeriodAtomic(
            uid: String,
            incomeId: String,
            incomePayload: Map<String, Any>,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
            verifyBeforeCommit: (existingIncome: RawDocument?) -> Boolean,
        ): Boolean {
            val existing = incomes[uid]?.get(incomeId)?.let { RawDocument(incomeId, it) }
            val shouldWriteIncome = verifyBeforeCommit(existing)
            if (shouldWriteIncome) {
                incomes.computeIfAbsent(uid) { ConcurrentHashMap() }[incomeId] = resolveTimestamps(incomePayload)
                incomeCommitCount.incrementAndGet()
                emitIncomes(uid)
            }
            if (failPeriodUpdateInAtomicCommit) {
                failPeriodUpdateInAtomicCommit = false
                throw IncomePreferenceUpdateException(
                    incomeId = incomeId,
                    periodType = period,
                    cause = IllegalStateException("simulated_period_write_failure"),
                )
            }
            val currentProfile = profiles[uid]
            if (currentProfile == null) {
                profiles[uid] = resolveTimestamps(buildInitialProfile(period))
            } else {
                val updated = currentProfile.toMutableMap()
                updated["selectedPeriod"] = period.wireValue
                updated["updatedAt"] = nextTs()
                profiles[uid] = updated
            }
            emitProfile(uid)

            failCommitAfterApply?.let { err ->
                failCommitAfterApply = null
                throw err
            }
            return shouldWriteIncome
        }

        override suspend fun deleteIncomeCas(
            uid: String,
            incomeId: String,
            verifyBeforeDelete: (currentServerIncome: RawDocument?) -> Unit,
        ) {
            deleteCalls.incrementAndGet()
            onBeforeDeleteIncome?.invoke(incomeId)
            val currentMap = incomes[uid]?.get(incomeId)
            val raw = currentMap?.let {
                RawDocument(incomeId, it, isFromCache = deleteReadCached, hasPendingWrites = false)
            }
            verifyBeforeDelete(raw)
            incomes[uid]?.remove(incomeId)
            emitIncomes(uid)
        }
    }

    @Test
    fun hAuditIncomeExactRetryAndPeriodFailure() = runTest {
        val uid = "alice_a04"
        var activeUid: String? = uid
        val incomeDs = FakeIncomeDataSource()
        incomeDs.seedProfile(uid, period = "MONTHLY")
        val repo = FawateeriRepository(
            db = null,
            auth = null,
            invoiceDataSource = NoopInvoiceDataSource(),
            incomeDataSource = incomeDs,
            currentUidProvider = { activeUid },
        )

        val fixedTs = 1_736_100_000_000L
        val stableId = "inc_stable_a04"

        // 1. Ambiguous commit-applied-then-throw: record persisted on server, client receives timeout
        incomeDs.failCommitAfterApply = RuntimeException("deadline_exceeded")
        val firstAttempt = repo.addIncomeWithPeriod(
            userId = uid,
            amount = 1234.56,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "الأسبوع الأول",
            cycleStartLabel = "1 مارس",
            source = "راتب",
            recordedAtMs = fixedTs,
            pendingIncomeId = stableId,
        )
        assertTrue(firstAttempt.isFailure)
        assertEquals(1, incomeDs.incomes[uid]?.size)
        assertEquals(1, incomeDs.incomeCommitCount.get())

        // 2. Cached lookup during retry MUST fail closed (no false success or duplicate)
        incomeDs.incomeLookupOverride = { _, _ ->
            RawDocumentLookupResult(document = null, isFromCache = true, hasPendingWrites = false)
        }
        val cachedRetry = repo.addIncomeWithPeriod(
            userId = uid,
            amount = 1234.56,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "الأسبوع الأول",
            cycleStartLabel = "1 مارس",
            source = "راتب",
            recordedAtMs = fixedTs,
            pendingIncomeId = stableId,
        )
        assertTrue(cachedRetry.isFailure)
        assertTrue(cachedRetry.exceptionOrNull() is InvoiceAuthoritativeReadException)
        assertEquals(1, incomeDs.incomeCommitCount.get())
        incomeDs.incomeLookupOverride = null

        // 3. Exact replay reconciles existing server income with ZERO duplicate writes
        val exactRetry = repo.addIncomeWithPeriod(
            userId = uid,
            amount = 1234.56,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "الأسبوع الأول",
            cycleStartLabel = "1 مارس",
            source = "راتب",
            recordedAtMs = fixedTs,
            pendingIncomeId = stableId,
        )
        assertTrue(exactRetry.isSuccess)
        assertEquals(IncomeSaveOutcome.FullSuccess(stableId), exactRetry.getOrThrow())
        assertEquals(1, incomeDs.incomes[uid]?.size)
        assertEquals("Zero duplicate income commits on exact retry", 1, incomeDs.incomeCommitCount.get())

        // 4. Conflicting retry under same ID with different amount MUST conflict
        val conflictRetry = repo.addIncomeWithPeriod(
            userId = uid,
            amount = 9999.00,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "الأسبوع الأول",
            cycleStartLabel = "1 مارس",
            source = "راتب",
            recordedAtMs = fixedTs,
            pendingIncomeId = stableId,
        )
        assertTrue(conflictRetry.isFailure)
        assertTrue(conflictRetry.exceptionOrNull() is InvoiceConflictException)
        assertEquals(1234.56, incomeDs.incomes[uid]?.get(stableId)?.get("amount"))

        // 5. Partial preference failure reports IncomeSavedPeriodUpdateFailed, and ViewModel retries
        //    ONLY the preference without duplicating the income record.
        val vm = FawateeriViewModel(repo, uid, clockMs = { fixedTs + 10_000L })
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        vm.openIncomeEntry(CyclePeriod.MONTHLY)
        incomeDs.failPeriodUpdateInAtomicCommit = true
        var callbackFired = false
        vm.saveIncome(
            amount = 2500.75,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "مارس",
            cycleStartLabel = "2 مارس",
            source = "مكافأة",
            recordedAtMs = fixedTs + 5_000L,
            routeOwnerId = vm.incomeEntryDraft.value.incomeRouteId,
            submittedDraftVersion = vm.incomeEntryDraft.value.draftVersion,
            onComplete = { callbackFired = true },
        )
        advanceUntilIdle()

        assertFalse("Partial failure must NOT invoke full-success navigation callback", callbackFired)
        assertEquals("Income persisted once", 2, incomeDs.incomes[uid]?.size)
        val pendingStatus = vm.pendingIncomeStatusState.value
        assertNotNull("Pending preference retry status must be surfaced", pendingStatus)
        assertTrue(pendingStatus!!.canRetryPreferenceOnly)

        // Retry preference ONLY -> succeeds with ZERO additional income records
        val commitsBeforePrefRetry = incomeDs.incomeCommitCount.get()
        var prefRetrySuccess = false
        vm.retryPendingIncomePreferenceOnly(onComplete = { prefRetrySuccess = true })
        advanceUntilIdle()

        assertTrue(prefRetrySuccess)
        assertNull(vm.pendingIncomeStatusState.value)
        assertEquals("Preference-only retry must NEVER create a duplicate income", commitsBeforePrefRetry, incomeDs.incomeCommitCount.get())
        assertEquals("MONTHLY", incomeDs.profiles[uid]?.get("selectedPeriod"))

        // 6. Account switched during mutation -> rejected before writing to wrong UID
        activeUid = "bob_other"
        val wrongAccountRes = repo.addIncomeWithPeriod(
            userId = uid,
            amount = 500.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "أبريل",
            cycleStartLabel = "1 أبريل",
            source = null,
            recordedAtMs = fixedTs + 20_000L,
        )
        assertTrue(wrongAccountRes.isFailure)
        assertEquals(2, incomeDs.incomes[uid]?.size)

        vm.invalidateSession()
        collectJob.cancel()
    }

    @Test
    fun hAuditIncomeDeleteSafety() = runTest {
        val uid = "alice_a05"
        val incomeDs = FakeIncomeDataSource()
        incomeDs.seedProfile(uid, period = "MONTHLY")
        val oldTs = 1_736_000_000_000L
        val curTs = 1_736_500_000_000L
        incomeDs.seedIncome(uid, "inc_old", amount = 4000.0, periodType = "MONTHLY", cycleLabel = "فبراير", recordedAtMs = oldTs)
        incomeDs.seedIncome(uid, "inc_cur", amount = 6000.25, periodType = "MONTHLY", cycleLabel = "مارس", recordedAtMs = curTs)

        val repo = FawateeriRepository(
            db = null,
            auth = null,
            invoiceDataSource = NoopInvoiceDataSource(),
            incomeDataSource = incomeDs,
            currentUidProvider = { uid },
        )

        // 1. Concurrent remote modification before delete -> CAS rejects and preserves modified record
        incomeDs.onBeforeDeleteIncome = { id ->
            if (id == "inc_cur") {
                incomeDs.seedIncome(uid, "inc_cur", amount = 7500.00, periodType = "MONTHLY", cycleLabel = "مارس", recordedAtMs = curTs)
            }
        }
        val staleDelete = repo.deleteIncome(
            userId = uid,
            incomeId = "inc_cur",
            expectedTarget = IncomeDeleteTarget(
                incomeId = "inc_cur",
                amountMinor = 600_025L,
                periodType = CyclePeriod.MONTHLY,
                recordedAtMs = curTs,
                cycleLabel = "مارس",
            ),
        )
        assertTrue(staleDelete.isFailure)
        assertTrue(staleDelete.exceptionOrNull() is InvoiceConflictException)
        assertEquals(7500.00, incomeDs.incomes[uid]?.get("inc_cur")?.get("amount"))
        incomeDs.onBeforeDeleteIncome = null

        // 2. Cached read before delete -> fails closed with InvoiceAuthoritativeReadException
        incomeDs.deleteReadCached = true
        val cachedDelete = repo.deleteIncome(uid, "inc_old")
        assertTrue(cachedDelete.isFailure)
        assertTrue(cachedDelete.exceptionOrNull() is InvoiceAuthoritativeReadException)
        assertNotNull(incomeDs.incomes[uid]?.get("inc_old"))
        incomeDs.deleteReadCached = false

        // 3. Valid CAS deletion of active cycle falls back dashboard to previous cycle cleanly
        val vm = FawateeriViewModel(repo, uid, clockMs = { curTs + 10_000L })
        val states = mutableListOf<FawateeriUiState>()
        val collectJob = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()

        val beforeDel = states.last() as FawateeriUiState.Success
        assertEquals(750_000L, beforeDel.data.cycleIncomeMinor)

        vm.deleteIncome(
            incomeId = "inc_cur",
            expectedTarget = IncomeDeleteTarget(
                incomeId = "inc_cur",
                amountMinor = 750_000L,
                periodType = CyclePeriod.MONTHLY,
                recordedAtMs = curTs,
                cycleLabel = "مارس",
            ),
        )
        advanceUntilIdle()

        val afterDel = states.last() as FawateeriUiState.Success
        assertEquals("Deleting active cycle falls back to previous cycle income", 400_000L, afterDel.data.cycleIncomeMinor)
        assertNull(incomeDs.incomes[uid]?.get("inc_cur"))

        // 4. Deleting already-missing record fails with InvoiceConflictException
        val missingRes = repo.deleteIncome(uid, "inc_cur")
        assertTrue(missingRes.isFailure)
        assertTrue(missingRes.exceptionOrNull() is InvoiceConflictException)

        vm.invalidateSession()
        collectJob.cancel()
    }

    @Test
    fun hAuditProfileAndIncomeAuthority() = runTest {
        val uid = "alice_a10"
        val incomeDs = FakeIncomeDataSource()
        val repo = FawateeriRepository(
            db = null,
            auth = null,
            invoiceDataSource = NoopInvoiceDataSource(),
            incomeDataSource = incomeDs,
            currentUidProvider = { uid },
        )

        // 1. Concurrent init does NOT overwrite an existing WEEKLY profile with MONTHLY
        incomeDs.seedProfile(uid, period = "WEEKLY")
        val initRes = repo.ensureWorkspaceInitialized(uid)
        assertTrue(initRes.isSuccess)
        assertEquals("WEEKLY", incomeDs.profiles[uid]?.get("selectedPeriod"))

        // 2. Rapid period choices: slow older MONTHLY response must NOT override newer WEEKLY choice
        val vm = FawateeriViewModel(repo, uid)
        val states = mutableListOf<FawateeriUiState>()
        val collectJob = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()
        assertEquals(CyclePeriod.WEEKLY, (states.last() as FawateeriUiState.Success).data.selectedPeriod)

        val firstPeriodGate = CompletableDeferred<Unit>()
        incomeDs.onPeriodUpdate = { period ->
            if (period == CyclePeriod.MONTHLY) {
                firstPeriodGate.await()
            }
        }
        vm.onPeriodSelected(CyclePeriod.MONTHLY)
        advanceUntilIdle()
        vm.onPeriodSelected(CyclePeriod.WEEKLY)
        advanceUntilIdle()
        firstPeriodGate.complete(Unit)
        advanceUntilIdle()
        incomeDs.onPeriodUpdate = null

        assertEquals(
            "Latest period intent (WEEKLY) must win over stale earlier response",
            CyclePeriod.WEEKLY,
            (states.last() as FawateeriUiState.Success).data.selectedPeriod,
        )

        // 3. Period update failure reverts selected period
        incomeDs.failStandalonePeriodUpdateWith = RuntimeException("network_down")
        vm.onPeriodSelected(CyclePeriod.MONTHLY)
        advanceUntilIdle()
        assertEquals(CyclePeriod.WEEKLY, (states.last() as FawateeriUiState.Success).data.selectedPeriod)

        // 4. Invalid profile period on backend MUST fail closed (never silently fallback to MONTHLY)
        incomeDs.seedProfile(uid, period = "YEARLY_CORRUPT")
        advanceUntilIdle()
        assertTrue(
            "Invalid profile period must surface actionable error state",
            states.last() is FawateeriUiState.Error,
        )

        // 5. Recover profile via explicit retry, then inject invalid non-cent income amount -> fails closed without silent drop
        incomeDs.seedProfile(uid, period = "WEEKLY")
        vm.retry()
        advanceUntilIdle()
        assertTrue(states.last() is FawateeriUiState.Success)

        incomeDs.seedIncome(uid, "inc_bad_cents", amount = 10.555, periodType = "WEEKLY")
        advanceUntilIdle()
        assertTrue(
            "Invalid non-exact-cent income must fail closed with Error state",
            states.last() is FawateeriUiState.Error,
        )

        vm.invalidateSession()
        collectJob.cancel()
    }
}
