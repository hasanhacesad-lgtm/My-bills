package com.example.data.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.CyclePeriod
import com.example.data.FawateeriRepository
import com.example.data.IncomeDataSource
import com.example.data.IncomePreferenceUpdateException
import com.example.data.InvoiceBatchOp
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDataSource
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceStorageFormat
import com.example.data.RawCollectionSnapshot
import com.example.data.RawDocument
import com.example.data.RawDocumentLookupResult
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalCloudCoverageState
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalOutboxState
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalSyncStatus
import com.google.firebase.Timestamp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LedgerSyncContractTest {

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var filesDir: File
    private lateinit var db: FawateeriLocalDatabase
    private lateinit var localRepo: LocalLedgerRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "fawateeri_sync_contract_${UUID.randomUUID()}.db"
        filesDir = File(context.cacheDir, "sync_contract_files_${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        val custody = LocalReceiptCustody(db.localLedgerDao(), filesDir)
        localRepo = LocalLedgerRepository(db, custody)
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        filesDir.deleteRecursively()
    }

    private class SyncFakeInvoiceDataSource : InvoiceDataSource {
        val parents = LinkedHashMap<String, LinkedHashMap<String, Map<String, Any?>>>()
        val lines = LinkedHashMap<String, LinkedHashMap<Int, Map<String, Any?>>>()
        val parentFlows = LinkedHashMap<String, MutableStateFlow<RawCollectionSnapshot>>()
        private val idGen = AtomicInteger(0)

        var failNextBatchAfterWrite = false
        var failAllReadsAndWrites = false
        var failNextBatchBeforeWrite = false

        private fun userParents(uid: String) = parents.getOrPut(uid) { LinkedHashMap() }
        private fun key(uid: String, id: String) = "$uid/$id"

        fun emitParents(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false) {
            val docs = userParents(uid).entries.map { (id, data) ->
                RawDocument(id = id, data = data, isFromCache = isFromCache, hasPendingWrites = hasPendingWrites)
            }
            parentFlows.getOrPut(uid) {
                MutableStateFlow(RawCollectionSnapshot(emptyList(), isFromCache = true, hasPendingWrites = false))
            }.value = RawCollectionSnapshot(docs, isFromCache = isFromCache, hasPendingWrites = hasPendingWrites)
        }

        override fun generateInvoiceId(uid: String): String = "srv_inv_${idGen.incrementAndGet()}"

        override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> =
            parentFlows.getOrPut(uid) {
                MutableStateFlow(RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false))
            }

        override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? {
            if (failAllReadsAndWrites) throw IOException("Offline")
            val data = userParents(uid)[invoiceId] ?: return null
            return RawDocument(id = invoiceId, data = data)
        }

        override suspend fun getInvoiceParentResult(
            uid: String,
            invoiceId: String,
            fromServer: Boolean,
        ): RawDocumentLookupResult {
            if (failAllReadsAndWrites) throw IOException("Offline")
            val data = userParents(uid)[invoiceId]
            return RawDocumentLookupResult(
                document = data?.let { RawDocument(id = invoiceId, data = it) },
                isFromCache = false,
                hasPendingWrites = false,
            )
        }

        override suspend fun getInvoiceLineItems(
            uid: String,
            invoiceId: String,
            fromServer: Boolean,
        ): RawCollectionSnapshot {
            if (failAllReadsAndWrites) throw IOException("Offline")
            val slotMap = lines[key(uid, invoiceId)].orEmpty()
            val docs = slotMap.entries.sortedBy { it.key }.map { (slot, data) ->
                RawDocument(id = slot.toString(), data = data)
            }
            return RawCollectionSnapshot(docs, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {
            if (failAllReadsAndWrites || failNextBatchBeforeWrite) {
                failNextBatchBeforeWrite = false
                throw IOException("Network timeout before commit")
            }
            val nowTs = Timestamp(Date(1_750_000_000_000L))
            val uParents = userParents(uid)
            for (op in operations) {
                when (op) {
                    is InvoiceBatchOp.SetParent -> {
                        val normalized = op.payload.mapValues { (k, v) ->
                            if (k == "createdAt" || k == "updatedAt") nowTs else v
                        }
                        uParents[op.invoiceId] = normalized
                    }
                    is InvoiceBatchOp.SetLineItem -> {
                        val slotMap = lines.getOrPut(key(uid, op.invoiceId)) { LinkedHashMap() }
                        slotMap[op.slot] = op.payload.mapValues { (k, v) ->
                            if (k == "createdAt" || k == "updatedAt") nowTs else v
                        }
                    }
                    is InvoiceBatchOp.DeleteLineItem -> {
                        lines[key(uid, op.invoiceId)]?.remove(op.slot)
                    }
                }
            }
            emitParents(uid)
            if (failNextBatchAfterWrite) {
                failNextBatchAfterWrite = false
                throw IOException("Lost ack after server commit")
            }
        }

        override suspend fun deleteLegacyParent(uid: String, invoiceId: String) {
            if (failAllReadsAndWrites) throw IOException("Offline")
            userParents(uid).remove(invoiceId)
            emitParents(uid)
        }

        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) {
            if (failAllReadsAndWrites) throw IOException("Offline")
            val existing = userParents(uid)[invoiceId]?.let { RawDocument(invoiceId, it) }
            val (parentPayload, linePairs) = buildV2Upgrade(existing)
            userParents(uid)[invoiceId] = parentPayload
            val slotMap = lines.getOrPut(key(uid, invoiceId)) { LinkedHashMap() }
            slotMap.clear()
            linePairs.forEach { (slot, payload) -> slotMap[slot] = payload }
            emitParents(uid)
        }
    }

    private class SyncFakeIncomeDataSource : IncomeDataSource {
        val profiles = LinkedHashMap<String, Map<String, Any?>>()
        val incomes = LinkedHashMap<String, LinkedHashMap<String, Map<String, Any?>>>()
        val profileFlows = LinkedHashMap<String, MutableStateFlow<RawDocumentLookupResult>>()
        val incomeFlows = LinkedHashMap<String, MutableStateFlow<RawCollectionSnapshot>>()
        private val idGen = AtomicInteger(0)

        var failAll = false
        var failPeriodUpdateOnAtomicIncome = false
        var periodUpdateDelayMs: Long = 0L
        val recordedPeriodWriteOrder = mutableListOf<CyclePeriod>()

        private fun userIncomes(uid: String) = incomes.getOrPut(uid) { LinkedHashMap() }

        override fun generateIncomeId(uid: String): String = "srv_inc_${idGen.incrementAndGet()}"

        override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> =
            profileFlows.getOrPut(uid) {
                MutableStateFlow(RawDocumentLookupResult(null, isFromCache = false, hasPendingWrites = false))
            }

        override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> =
            incomeFlows.getOrPut(uid) {
                MutableStateFlow(RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false))
            }

        override suspend fun getUserProfileResult(uid: String, fromServer: Boolean): RawDocumentLookupResult {
            if (failAll) throw IOException("Offline")
            val doc = profiles[uid]?.let { RawDocument(uid, it) }
            return RawDocumentLookupResult(doc, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun getIncomeResult(
            uid: String,
            incomeId: String,
            fromServer: Boolean,
        ): RawDocumentLookupResult {
            if (failAll) throw IOException("Offline")
            val doc = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            return RawDocumentLookupResult(doc, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun ensureProfileInitializedCas(uid: String, buildInitialProfile: () -> Map<String, Any>) {
            if (failAll) throw IOException("Offline")
            if (!profiles.containsKey(uid)) {
                profiles[uid] = buildInitialProfile()
            }
        }

        override suspend fun updateSelectedPeriodCas(
            uid: String,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
        ) {
            if (failAll) throw IOException("Offline")
            if (periodUpdateDelayMs > 0L) delay(periodUpdateDelayMs)
            recordedPeriodWriteOrder.add(period)
            val existing = LinkedHashMap<String, Any?>().apply {
                putAll(profiles[uid] ?: buildInitialProfile(period))
            }
            existing["selectedPeriod"] = period.wireValue
            profiles[uid] = existing
            profileFlows.getOrPut(uid) {
                MutableStateFlow(RawDocumentLookupResult(null))
            }.value = RawDocumentLookupResult(RawDocument(uid, existing))
        }

        override suspend fun commitIncomeAndPeriodAtomic(
            uid: String,
            incomeId: String,
            incomePayload: Map<String, Any>,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
            verifyBeforeCommit: (RawDocument?) -> Boolean,
        ): Boolean {
            if (failAll) throw IOException("Offline")
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            val shouldWrite = verifyBeforeCommit(existing)
            if (shouldWrite) {
                userIncomes(uid)[incomeId] = incomePayload
                if (failPeriodUpdateOnAtomicIncome) {
                    failPeriodUpdateOnAtomicIncome = false
                    throw IncomePreferenceUpdateException(incomeId, period)
                }
                val prof = LinkedHashMap<String, Any?>().apply {
                    putAll(profiles[uid] ?: buildInitialProfile(period))
                }
                prof["selectedPeriod"] = period.wireValue
                profiles[uid] = prof
            }
            return shouldWrite
        }

        override suspend fun commitHistoricalIncomeOnly(
            uid: String,
            incomeId: String,
            incomePayload: Map<String, Any>,
            verifyBeforeCommit: (RawDocument?) -> Boolean,
        ): Boolean {
            if (failAll) throw IOException("Offline")
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            val shouldWrite = verifyBeforeCommit(existing)
            if (shouldWrite) {
                userIncomes(uid)[incomeId] = incomePayload
            }
            return shouldWrite
        }

        override suspend fun deleteIncomeCas(
            uid: String,
            incomeId: String,
            verifyBeforeDelete: (RawDocument?) -> Unit,
        ) {
            if (failAll) throw IOException("Offline")
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            verifyBeforeDelete(existing)
            userIncomes(uid).remove(incomeId)
        }
    }

    @Test
    fun offlineAccountSave_queuesDurableOutbox_andLostCreateAckReplaysWithoutDuplicate() = runBlocking {
        val uid = "uid_sync_a"
        val accountWs = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        var currentUid: String? = uid
        val remoteRepo = FawateeriRepository(
            db = null,
            auth = null,
            invoiceDataSource = invDs,
            currentUidProvider = { currentUid },
            incomeDataSource = incDs,
        )
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // 1. Offline save -> commits immediately to Room + enqueues PENDING outbox op
        invDs.failAllReadsAndWrites = true
        val invoiceId = localRepo.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            title = "بقالة",
            amount = 75.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "محلي أوفلاين",
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 75.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 3, unitPrice = 25.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        val offlineSummary = coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        assertEquals(0, offlineSummary.confirmedCount)
        assertEquals(1, offlineSummary.failedOrDeferredCount)
        assertEquals(AccountSyncBadgeState.PENDING_OFFLINE, coordinator.syncStatus.value.badge)

        // 2. Network returns, server commits but ack is LOST -> outbox becomes AMBIGUOUS (server has 1 doc)
        invDs.failAllReadsAndWrites = false
        invDs.failNextBatchAfterWrite = true
        val lostAckSummary = coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        assertEquals(0, lostAckSummary.confirmedCount)
        assertEquals(1, invDs.parents[uid]?.size)

        // Simulate crash recovery: force state to IN_FLIGHT and verify transitionOutboxStateBulk/recoverInterruptedInFlightOps -> AMBIGUOUS
        val op = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).single()
        db.localLedgerDao().updateOutboxOperationStatus(
            operationId = op.operationId,
            newState = LocalOutboxState.IN_FLIGHT,
            attemptCount = 1,
            lastAttemptMs = 1_750_000_000_500L,
            lastErrorMessage = null,
            conflictExistingId = null,
            updatedAtMs = 1_750_000_001_000L,
        )
        coordinator.reconcileInterruptedOperationsOnStartup(accountWs.workspaceId)
        assertEquals(LocalOutboxState.AMBIGUOUS, db.localLedgerDao().getOutboxOperation(op.operationId)?.state)

        // 3. Replay succeeds idempotently against existing server doc with ZERO duplicates
        val replaySummary = coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        assertEquals(1, replaySummary.confirmedCount)
        assertEquals(1, invDs.parents[uid]?.size)
        assertEquals(invoiceId, invDs.parents[uid]?.keys?.single())
        assertEquals(0, db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).size)
        assertEquals(
            LocalSyncStatus.SYNCED,
            db.localLedgerDao().getInvoiceEntity(accountWs.workspaceId, invoiceId)?.syncStatus,
        )
    }

    @Test
    fun authoritativeHydration_preservesPendingOutbox_preservesLegacyV1ReadOnly_andIgnoresUnconfirmedCache() = runBlocking {
        val uid = "uid_hydrate_1"
        val accountWs = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // Create a pending local invoice not yet on server
        val localPendingId = localRepo.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            title = "محلي معلق",
            amount = 40.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "حليب", price = 40.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 40.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        // Seed a server Legacy V1 invoice (read-only) + a server V2 invoice
        val legacyV1 = com.example.data.Invoice(
            id = "legacy_v1_doc",
            title = "فاتورة قديمة",
            amount = 99.50,
            amountMinor = 9_950L,
            categories = listOf(InvoiceCategory.OTHER.wireValue),
            invoiceDateMs = 1_749_000_000_000L,
            storageFormat = InvoiceStorageFormat.LEGACY_V1,
            schemaVersion = 1,
            revision = 0,
            itemCount = 0,
        )

        // Hydrate authoritative snapshot containing ONLY legacyV1 (server doesn't know about localPendingId yet)
        coordinator.hydrateConfirmedServerSnapshot(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            serverInvoices = listOf(legacyV1),
            serverIncomes = emptyList(),
            serverProfilePeriod = null,
        )

        val snap = localRepo.observeWorkspaceSnapshot(accountWs.workspaceId).first()
        // Pending local invoice MUST NOT be deleted or overwritten by server hydration!
        assertNotNull(snap.invoices.firstOrNull { it.id == localPendingId })
        // Legacy V1 invoice MUST be preserved read-only!
        val hydratedLegacy = snap.invoices.firstOrNull { it.id == "legacy_v1_doc" }
        assertNotNull(hydratedLegacy)
        assertEquals(InvoiceStorageFormat.LEGACY_V1, hydratedLegacy!!.storageFormat)
        assertEquals(9_950L, hydratedLegacy.amountMinor)
        assertEquals(
            LocalCloudCoverageState.HYDRATED_CONFIRMED,
            db.localLedgerDao().getWorkspace(accountWs.workspaceId)?.cloudCoverageState,
        )
    }

    @Test
    fun updateRevisionConflict_surfacesConflictWithoutSilentOverwrite_andIncomePartialFailureConvertsToPrefOnly() = runBlocking {
        val uid = "uid_conflict_1"
        val accountWs = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // 1. Create & sync invoice rev 1
        val invId = localRepo.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            title = "أصل",
            amount = 100.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "أصل", price = 100.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 100.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(1, coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid).confirmedCount)

        // 2. Simulate another device updating server doc to rev 2
        val currentServerDoc = invDs.parents[uid]!![invId]!!.toMutableMap()
        currentServerDoc["revision"] = 2L
        currentServerDoc["title"] = "تعديل من جهاز آخر"
        invDs.parents[uid]!![invId] = currentServerDoc

        // Local device updates expecting rev 1 -> must surface CONFLICT, NOT overwrite rev 2
        val localStored = localRepo.observeWorkspaceSnapshot(accountWs.workspaceId).first().invoices.single()
        localRepo.updateInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تعديل محلي متعارض",
            amount = 120.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "متعارض", price = 120.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 120.0)),
            invoiceDateMs = 1_750_000_000_000L,
            editBase = localStored.toEditBase(),
        ).getOrThrow()

        val conflictRes = coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        assertEquals(1, conflictRes.conflictCount)
        assertEquals(2L, invDs.parents[uid]!![invId]!!["revision"])
        assertEquals("تعديل من جهاز آخر", invDs.parents[uid]!![invId]!!["title"])
        assertEquals(AccountSyncBadgeState.CONFLICT, coordinator.syncStatus.value.badge)

        // 3. Income saved + selectedPeriod preference failure -> converts to INCOME_PREF_ONLY retry without duplicate income
        incDs.failPeriodUpdateOnAtomicIncome = true
        val incId = localRepo.addIncomeLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            amount = 1500.0,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "أسبوع 1",
            cycleStartLabel = "15 حزيران",
            source = null,
            recordedAtMs = 1_750_000_000_000L,
        ).getOrThrow()

        coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        val pendingPeriodOps = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId)
            .filter { it.operationType == LocalOutboxOpType.UPDATE_PERIOD }
        assertEquals(1, pendingPeriodOps.size)
        assertEquals(1, incDs.incomes[uid]?.size)

        // Retry preference-only -> succeeds cleanly without duplicating income
        coordinator.dispatchOutboxOnce(accountWs.workspaceId, uid)
        assertEquals(1, incDs.incomes[uid]?.size)
        assertEquals("WEEKLY", incDs.profiles[uid]?.get("selectedPeriod"))
    }

    @Test
    fun signOutPausesOutbox_andAccountBCannotReadOrDispatchAccountAQueue() = runBlocking {
        val uidA = "uid_alice_pause"
        val uidB = "uid_bob_pause"
        val wsA = localRepo.selectAccountMode(uidA)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        var activeUid: String? = uidA
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { activeUid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // Queue offline invoice for Account A
        localRepo.createInvoiceLocal(
            workspaceId = wsA.workspaceId,
            accountUid = uidA,
            title = "سر أليس",
            amount = 88.0,
            categories = listOf(InvoiceCategory.SERVICES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "سر أليس", price = 88.0, category = InvoiceCategory.SERVICES.wireValue, quantity = 1, unitPrice = 88.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        // Sign out Account A -> outbox paused
        coordinator.pauseForSignOut(wsA.workspaceId)
        val opAfterSignOut = db.localLedgerDao().getUnconfirmedOutbox(wsA.workspaceId).single()
        assertEquals(LocalOutboxState.PAUSED_AUTH, opAfterSignOut.state)
        assertEquals(AccountSyncBadgeState.PAUSED_SIGNED_OUT, coordinator.syncStatus.value.badge)

        // Switch to Account B -> Account B CANNOT dispatch Account A's queue
        activeUid = uidB
        val wsB = localRepo.selectAccountMode(uidB)
        assertEquals(0, db.localLedgerDao().getUnconfirmedOutbox(wsB.workspaceId).size)
        var refusedCrossDispatch = false
        try {
            coordinator.dispatchOutboxOnce(wsA.workspaceId, uidB)
        } catch (_: IllegalArgumentException) {
            refusedCrossDispatch = true
        }
        assertTrue("Account B must be refused from dispatching Account A outbox", refusedCrossDispatch)
        assertTrue(invDs.parents[uidA].isNullOrEmpty())
        assertTrue(invDs.parents[uidB].isNullOrEmpty())
    }

    @Test
    fun serializedPeriodPreferences_preserveLatestOrderInOutbox() = runBlocking {
        val uid = "uid_period_serial"
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.MONTHLY).getOrThrow()
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()

        val summary = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, summary.confirmedCount)
        assertEquals(listOf(CyclePeriod.WEEKLY), incDs.recordedPeriodWriteOrder)
        assertEquals("WEEKLY", incDs.profiles[uid]?.get("selectedPeriod"))
        assertFalse(db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId).any())
    }
}
