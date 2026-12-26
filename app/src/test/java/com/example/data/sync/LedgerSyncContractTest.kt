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
import com.example.data.local.LocalOperationCodec
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalOutboxState
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalSyncStatus
import com.google.firebase.Timestamp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        var failNextUpgradeAfterWrite = false
        var failNextDeleteLegacyAfterWrite = false
        var returnCacheOnNextParentLookup = false
        var returnPendingWritesOnNextParentLookup = false
        var commitBatchCount = 0
        var upgradeCallCount = 0
        var deleteLegacyCallCount = 0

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
            val fromCache = returnCacheOnNextParentLookup.also { returnCacheOnNextParentLookup = false }
            val pendingWrites = returnPendingWritesOnNextParentLookup.also { returnPendingWritesOnNextParentLookup = false }
            val data = userParents(uid)[invoiceId]
            return RawDocumentLookupResult(
                document = data?.let { RawDocument(id = invoiceId, data = it, isFromCache = fromCache, hasPendingWrites = pendingWrites) },
                isFromCache = fromCache,
                hasPendingWrites = pendingWrites,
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
            commitBatchCount++
            val nowTs = Timestamp(Date(1_750_000_000_000L))
            val uParents = userParents(uid)
            for (op in operations) {
                when (op) {
                    is InvoiceBatchOp.SetParent -> {
                        val normalized = op.payload.mapValues { (k, v) ->
                            if ((k == "createdAt" || k == "updatedAt" || k == "deletedAt") && v !is Timestamp) nowTs else v
                        }
                        uParents[op.invoiceId] = normalized
                    }
                    is InvoiceBatchOp.SetLineItem -> {
                        val slotMap = lines.getOrPut(key(uid, op.invoiceId)) { LinkedHashMap() }
                        slotMap[op.slot] = op.payload.mapValues { (k, v) ->
                            if ((k == "createdAt" || k == "updatedAt") && v !is Timestamp) nowTs else v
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
            deleteLegacyCallCount++
            userParents(uid).remove(invoiceId)
            emitParents(uid)
            if (failNextDeleteLegacyAfterWrite) {
                failNextDeleteLegacyAfterWrite = false
                throw IOException("Lost ack after legacy delete")
            }
        }

        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) {
            if (failAllReadsAndWrites) throw IOException("Offline")
            upgradeCallCount++
            val nowTs = Timestamp(Date(1_750_000_000_000L))
            val existing = userParents(uid)[invoiceId]?.let { RawDocument(invoiceId, it) }
            val (parentPayload, linePairs) = buildV2Upgrade(existing)
            userParents(uid)[invoiceId] = parentPayload.mapValues { (k, v) ->
                if ((k == "createdAt" || k == "updatedAt") && v !is Timestamp) nowTs else v
            }
            val slotMap = lines.getOrPut(key(uid, invoiceId)) { LinkedHashMap() }
            slotMap.clear()
            linePairs.forEach { (slot, payload) ->
                slotMap[slot] = payload.mapValues { (k, v) ->
                    if ((k == "createdAt" || k == "updatedAt") && v !is Timestamp) nowTs else v
                }
            }
            emitParents(uid)
            if (failNextUpgradeAfterWrite) {
                failNextUpgradeAfterWrite = false
                throw IOException("Lost ack after V1->V2 upgrade")
            }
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
        var failNextAtomicIncomeAfterWrite = false
        var failNextDeleteAfterWrite = false
        var periodUpdateDelayMs: Long = 0L
        var incomeWriteCount = 0
        var deleteIncomeCallCount = 0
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
                incomeWriteCount++
                val nowTs = Timestamp(Date(1_750_000_000_000L))
                userIncomes(uid)[incomeId] = incomePayload.mapValues { (k, v) ->
                    if ((k == "createdAt" || k == "updatedAt") && v !is Timestamp) nowTs else v
                }
                if (failPeriodUpdateOnAtomicIncome) {
                    failPeriodUpdateOnAtomicIncome = false
                    throw IncomePreferenceUpdateException(incomeId, period)
                }
                val prof = LinkedHashMap<String, Any?>().apply {
                    putAll(profiles[uid] ?: buildInitialProfile(period))
                }
                prof["selectedPeriod"] = period.wireValue
                profiles[uid] = prof
                if (failNextAtomicIncomeAfterWrite) {
                    failNextAtomicIncomeAfterWrite = false
                    throw IOException("Lost ack after income+period commit")
                }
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
                incomeWriteCount++
                val nowTs = Timestamp(Date(1_750_000_000_000L))
                userIncomes(uid)[incomeId] = incomePayload.mapValues { (k, v) ->
                    if ((k == "createdAt" || k == "updatedAt") && v !is Timestamp) nowTs else v
                }
            }
            return shouldWrite
        }

        override suspend fun deleteIncomeCas(
            uid: String,
            incomeId: String,
            verifyBeforeDelete: (RawDocument?) -> Unit,
        ) {
            if (failAll) throw IOException("Offline")
            deleteIncomeCallCount++
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            verifyBeforeDelete(existing)
            userIncomes(uid).remove(incomeId)
            if (failNextDeleteAfterWrite) {
                failNextDeleteAfterWrite = false
                throw IOException("Lost ack after income delete")
            }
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

    @Test
    fun a1_pausedHydration_doesNotClobberInterveningLocalCreateEditDeleteOrPeriod() = runBlocking {
        val uid = "uid_a1_paused"
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // Seed two synced invoices (editTarget & deleteTarget) at rev 1
        val editTargetId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "هدف التعديل",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        val deleteTargetId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "هدف الحذف",
            amount = 30.0,
            categories = listOf(InvoiceCategory.TRANSPORT),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "تذكرة", price = 30.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 30.0)),
            invoiceDateMs = 1_750_000_001_000L,
        ).getOrThrow()
        assertEquals(2, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)

        // Build stale server snapshot representing pre-mutation server state (both rev 1, MONTHLY)
        val staleServerEdit = com.example.data.Invoice(
            id = editTargetId,
            title = "هدف التعديل",
            amount = 50.0,
            amountMinor = 5_000L,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_750_000_000_000L,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 1,
            itemCount = 1,
        )
        val staleServerDelete = com.example.data.Invoice(
            id = deleteTargetId,
            title = "هدف الحذف",
            amount = 30.0,
            amountMinor = 3_000L,
            categories = listOf(InvoiceCategory.TRANSPORT.wireValue),
            invoiceDateMs = 1_750_000_001_000L,
            lineItems = listOf(InvoiceLineItem(name = "تذكرة", price = 30.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 30.0)),
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 1,
            itemCount = 1,
        )

        val reachedCommit = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        coordinator.onBeforeHydrationCommit = {
            reachedCommit.complete(Unit)
            releaseCommit.await()
        }

        val staleFence = coordinator.currentHydrationFence(ws.workspaceId)
        val hydrationTask = async {
            coordinator.hydrateConfirmedServerSnapshot(
                workspaceId = ws.workspaceId,
                accountUid = uid,
                serverInvoices = listOf(staleServerEdit, staleServerDelete),
                serverIncomes = emptyList(),
                serverProfilePeriod = CyclePeriod.MONTHLY,
                snapshotFence = staleFence,
            )
        }
        reachedCommit.await()

        // Intervening local mutations while hydration is paused right before commit:
        // 1. Local create
        val newLocalId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "جديد أثناء المزامنة",
            amount = 15.0,
            categories = listOf(InvoiceCategory.OTHER),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "قلم", price = 15.0, category = InvoiceCategory.OTHER.wireValue, quantity = 1, unitPrice = 15.0)),
            invoiceDateMs = 1_750_000_002_000L,
        ).getOrThrow()
        // 2. Local edit of editTargetId
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = editTargetId,
            title = "تعديل محلي معلق",
            amount = 65.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "محدث",
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 65.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 65.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        // 3. Local delete of deleteTargetId
        localRepo.deleteInvoiceLocal(ws.workspaceId, uid, deleteTargetId).getOrThrow()
        // 4. Local selectedPeriod change to WEEKLY
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()

        releaseCommit.complete(Unit)
        hydrationTask.await()
        coordinator.onBeforeHydrationCommit = null

        val snap = localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid)
        assertEquals(CyclePeriod.WEEKLY, CyclePeriod.fromWire(snap.workspace?.selectedPeriod))
        assertNotNull("Pending local create must survive hydration", snap.invoices.firstOrNull { it.id == newLocalId })
        val edited = snap.invoices.first { it.id == editTargetId }
        assertEquals("تعديل محلي معلق", edited.title)
        assertEquals(6_500L, edited.amountMinor)
        assertNull("Locally deleted invoice must never be resurrected by hydration", snap.invoices.firstOrNull { it.id == deleteTargetId })
        assertTrue(db.localLedgerDao().getInvoiceEntity(ws.workspaceId, deleteTargetId)!!.deletedLocally)
    }

    @Test
    fun a1_stalePreAckServerSnapshot_arrivingAfterAck_neverDeletesFreshlySyncedInvoiceOrDowngradesRevision() = runBlocking {
        val uid = "uid_a1_stale_fence"
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // Capture fence BEFORE creating/updating/syncing
        val preAckFence = coordinator.currentHydrationFence(ws.workspaceId)

        val invId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "إصدار 1",
            amount = 40.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 40.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 40.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(1, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)

        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "إصدار 2",
            amount = 70.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 70.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 70.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()
        assertEquals(2, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)

        // Stale pre-ack snapshot arrives missing the invoice entirely & carrying old MONTHLY period
        coordinator.hydrateConfirmedServerSnapshot(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            serverInvoices = emptyList(),
            serverIncomes = emptyList(),
            serverProfilePeriod = CyclePeriod.MONTHLY,
            snapshotFence = preAckFence,
        )

        // Also test a fresh-fence snapshot with lower revision (rev 1) -> MUST NOT downgrade rev 2!
        val lowerRevServerInv = com.example.data.Invoice(
            id = invId,
            title = "إصدار 1 قديم",
            amount = 40.0,
            amountMinor = 4_000L,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_750_000_000_000L,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 40.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 40.0)),
            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
            schemaVersion = 2,
            revision = 1,
            itemCount = 1,
        )
        coordinator.hydrateConfirmedServerSnapshot(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            serverInvoices = listOf(lowerRevServerInv),
            serverIncomes = emptyList(),
            serverProfilePeriod = CyclePeriod.WEEKLY,
            snapshotFence = coordinator.currentHydrationFence(ws.workspaceId),
        )

        // Close and reopen real SQLite DB -> verify rev 2, title "إصدار 2", and WEEKLY period survived untouched!
        db.close()
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir))

        val reopened = localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid)
        assertEquals(CyclePeriod.WEEKLY, CyclePeriod.fromWire(reopened.workspace?.selectedPeriod))
        assertEquals(1, reopened.invoices.size)
        assertEquals("إصدار 2", reopened.invoices.single().title)
        assertEquals(7_000L, reopened.invoices.single().amountMinor)
        assertEquals(2, reopened.invoices.single().revision)
    }

    @Test
    fun b1_sameTimestampAndBackwardClock_offlineCreateEditEdit_chainsRevisions_andCrossDeviceConflictStopsSilentOverwrite() = runBlocking {
        val uid = "uid_b1_order"
        var clock = 1_750_000_000_000L
        localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir) { clock }) { clock }
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)

        // 1. Offline CREATE at T
        val invId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "خطوة 1",
            amount = 10.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "أول",
            lineItems = listOf(InvoiceLineItem(name = "صنف 1", price = 10.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 10.0)),
            invoiceDateMs = clock,
        ).getOrThrow()

        // 2. Offline EDIT #1 at IDENTICAL millisecond T
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "خطوة 2",
            amount = 35.50,
            categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ثان",
            lineItems = listOf(
                InvoiceLineItem(name = "صنف 1", price = 10.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 10.0),
                InvoiceLineItem(name = "صنف 2", price = 25.50, category = InvoiceCategory.CLEANING.wireValue, quantity = 1, unitPrice = 25.50),
            ),
            invoiceDateMs = clock,
        ).getOrThrow()

        // 3. Offline EDIT #2 after BACKWARD clock jump (T - 60s)
        clock -= 60_000L
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "خطوة 3 نهائية",
            amount = 65.75,
            categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING, InvoiceCategory.SERVICES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ثالث",
            lineItems = listOf(
                InvoiceLineItem(name = "أ", price = 10.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 10.0),
                InvoiceLineItem(name = "ب", price = 25.50, category = InvoiceCategory.CLEANING.wireValue, quantity = 1, unitPrice = 25.50),
                InvoiceLineItem(name = "ج", price = 30.25, category = InvoiceCategory.SERVICES.wireValue, quantity = 1, unitPrice = 30.25),
            ),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        // Close and reopen real SQLite DB before dispatch!
        db.close()
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir) { clock }) { clock }
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo, clockMs = { clock })

        val sortedOps = LocalOperationCodec.sortOutboxChronologically(
            db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId)
        )
        assertEquals(3, sortedOps.size)
        assertEquals(listOf(LocalOutboxOpType.CREATE, LocalOutboxOpType.UPDATE, LocalOutboxOpType.UPDATE), sortedOps.map { it.operationType })
        val seq0 = LocalOperationCodec.extractOutboxSequence(sortedOps[0])!!
        val seq1 = LocalOperationCodec.extractOutboxSequence(sortedOps[1])!!
        val seq2 = LocalOperationCodec.extractOutboxSequence(sortedOps[2])!!
        assertTrue(seq0 < seq1)
        assertTrue(seq1 < seq2)

        // Fail 2nd op once so 1st op confirms while 2nd & 3rd remain queued -> entity MUST stay PENDING_SYNC right after op 1 ack!
        var seenCount = 0
        var statusRightAfterFirstAck: String? = null
        coordinator.onBeforeOutboxClaim = { _ ->
            seenCount++
            if (seenCount == 2) {
                statusRightAfterFirstAck = db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)?.syncStatus
                invDs.failNextBatchBeforeWrite = true
            }
        }
        val partialSummary = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        coordinator.onBeforeOutboxClaim = null
        assertEquals(1, partialSummary.confirmedCount)
        assertEquals(LocalSyncStatus.PENDING_SYNC, statusRightAfterFirstAck)
        val afterFirstAck = db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)!!
        assertEquals(1, afterFirstAck.remoteRevision)
        assertEquals(LocalSyncStatus.AMBIGUOUS, afterFirstAck.syncStatus)

        // Dispatch remaining 2 chained updates -> rev 2 -> rev 3 with exact 3 ordered line items
        val finalSummary = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(2, finalSummary.confirmedCount)
        assertEquals(0, db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId).size)

        val serverParent = invDs.parents[uid]!![invId]!!
        assertEquals(3, (serverParent["revision"] as Number).toInt())
        assertEquals(3, (serverParent["itemCount"] as Number).toInt())
        assertEquals("ثالث", serverParent["notes"])
        val serverLines = invDs.lines["$uid/$invId"]!!
        assertEquals(listOf("أ", "ب", "ج"), (0..2).map { serverLines[it]!!["name"] })
        assertEquals(
            6_575L,
            (0..2).sumOf {
                (serverLines[it]!!["quantity"] as Number).toLong() *
                    (serverLines[it]!!["unitPriceMinor"] as Number).toLong()
            },
        )

        val localSynced = localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).invoices.single()
        assertEquals(3, localSynced.revision)
        assertEquals(6_575L, localSynced.amountMinor)
        assertEquals(listOf("أ", "ب", "ج"), localSynced.lineItems.map { it.name })
        assertEquals(LocalSyncStatus.SYNCED, db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)!!.syncStatus)

        // Two sequential offline edits on already-synced rev 3 -> chains cleanly to rev 4 -> rev 5
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تحرير 4",
            amount = 40.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "د", price = 40.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 40.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تحرير 5",
            amount = 55.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "هـ", price = 55.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 55.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(2, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        assertEquals(5, (invDs.parents[uid]!![invId]!!["revision"] as Number).toInt())

        // Cross-device foreign revision bump (rev 5 -> 6) -> local edit MUST surface CONFLICT (never rebase/overwrite!)
        val foreignDoc = invDs.parents[uid]!![invId]!!.toMutableMap()
        foreignDoc["revision"] = 6
        foreignDoc["notes"] = "جهاز آخر 6"
        invDs.parents[uid]!![invId] = foreignDoc
        val foreignLine = invDs.lines["$uid/$invId"]!![0]!!.toMutableMap()
        foreignLine["revision"] = 6
        invDs.lines["$uid/$invId"]!![0] = foreignLine

        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تعديل محلي متعارض",
            amount = 99.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "محلي متعارض",
            lineItems = listOf(InvoiceLineItem(name = "ص", price = 99.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 99.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        val conflictRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, conflictRes.conflictCount)
        assertEquals("جهاز آخر 6", invDs.parents[uid]!![invId]!!["notes"])
        assertEquals(6, (invDs.parents[uid]!![invId]!!["revision"] as Number).toInt())
    }

    @Test
    fun b2_ambiguousLostAckRetries_reconcileAuthoritativelyWithZeroExtraWrites_andHandleConflictOrCache() = runBlocking {
        val uid = "uid_b2_ambig"
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        var coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // Helper to reopen SQLite DB simulating app restart
        fun reopenDbAndCoordinator() {
            db.close()
            db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .build()
            localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir))
            coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)
        }

        // --- Case 1: UPDATE lost ack -> cache read deferred -> authoritative server read confirms with ZERO extra writes ---
        val invId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "أصل",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(1, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)

        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تعديل مفقود التأكيد",
            amount = 75.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة",
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 75.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 75.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        invDs.failNextBatchAfterWrite = true
        val lostUpdate = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(0, lostUpdate.confirmedCount)
        val batchCountAfterLostUpdate = invDs.commitBatchCount

        reopenDbAndCoordinator()
        // First retry encounters cached/unconfirmed read -> MUST defer as AMBIGUOUS (no confirm, no conflict, no write!)
        invDs.returnCacheOnNextParentLookup = true
        val cacheRetry = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(0, cacheRetry.confirmedCount)
        assertEquals(0, cacheRetry.conflictCount)
        assertEquals(1, cacheRetry.failedOrDeferredCount)
        assertEquals(batchCountAfterLostUpdate, invDs.commitBatchCount)

        // Second retry encounters hasPendingWrites -> MUST also defer!
        invDs.returnPendingWritesOnNextParentLookup = true
        val pendingRetry = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(0, pendingRetry.confirmedCount)
        assertEquals(0, pendingRetry.conflictCount)
        assertEquals(batchCountAfterLostUpdate, invDs.commitBatchCount)

        // Authoritative server read matches exact payload at rev 2 -> confirms with ZERO extra remote writes!
        val confirmedUpdate = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, confirmedUpdate.confirmedCount)
        assertEquals(batchCountAfterLostUpdate, invDs.commitBatchCount)
        assertEquals(2, db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)!!.remoteRevision)

        // --- Case 2: Ambiguous UPDATE where server at expectedBaseRev+1 has DIFFERENT content -> CONFLICT (0 extra writes) ---
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = invId,
            title = "تعديل مختلف",
            amount = 90.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 90.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 90.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        val diffOp = db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId).single()
        db.localLedgerDao().updateOutboxOperationStatus(
            operationId = diffOp.operationId,
            newState = LocalOutboxState.AMBIGUOUS,
            attemptCount = 1,
            lastAttemptMs = 1_750_000_000_000L,
            lastErrorMessage = "Simulated lost ack",
            conflictExistingId = null,
            updatedAtMs = 1_750_000_000_000L,
        )
        // Server has valid V2 rev 3 from another device with different line item amount/name
        val serverRev3 = invDs.parents[uid]!![invId]!!.toMutableMap()
        serverRev3["revision"] = 3
        serverRev3["notes"] = "مختلف من جهاز آخر"
        invDs.parents[uid]!![invId] = serverRev3
        val serverLineRev3 = invDs.lines["$uid/$invId"]!![0]!!.toMutableMap()
        serverLineRev3["revision"] = 3
        serverLineRev3["name"] = "مختلف"
        serverLineRev3["unitPriceMinor"] = 11_100L
        invDs.lines["$uid/$invId"]!![0] = serverLineRev3

        val batchBeforeDiff = invDs.commitBatchCount
        val diffRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, diffRes.conflictCount)
        assertEquals(batchBeforeDiff, invDs.commitBatchCount)
        // Clear conflict op so remaining cases run cleanly
        db.localLedgerDao().deleteOutboxOperation(diffOp.operationId)

        // --- Case 3: DELETE V2 tombstone lost ack -> authoritative retry confirms with ZERO extra writes ---
        // Align local remoteRevision to 3 so delete expects rev 3 -> 4
        val syncedRev3 = db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)!!
        db.localLedgerDao().upsertInvoice(syncedRev3.copy(remoteRevision = 3, syncStatus = LocalSyncStatus.SYNCED))
        localRepo.deleteInvoiceLocal(ws.workspaceId, uid, invId).getOrThrow()
        invDs.failNextBatchAfterWrite = true
        assertEquals(0, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        val batchAfterLostDelete = invDs.commitBatchCount

        reopenDbAndCoordinator()
        val delConfirm = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, delConfirm.confirmedCount)
        assertEquals(batchAfterLostDelete, invDs.commitBatchCount)
        val delTomb = db.localLedgerDao().getInvoiceEntity(ws.workspaceId, invId)!!
        assertTrue(delTomb.deletedLocally && delTomb.remoteDeletedTombstone)
        assertEquals(LocalSyncStatus.SYNCED, delTomb.syncStatus)
        assertNull(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).invoices.firstOrNull { it.id == invId })

        // --- Case 4: UPGRADE_V1_TO_V2 lost ack -> authoritative retry confirms with ZERO extra upgrade writes ---
        val legacyUpgradeId = "legacy_upgrade_1"
        val legacyTs = Timestamp(Date(1_749_000_000_000L))
        val legacyServerMap = mapOf<String, Any?>(
            "userId" to uid,
            "title" to "قديمة V1",
            "amount" to 45.0,
            "categories" to listOf(InvoiceCategory.GROCERIES.wireValue),
            "createdAt" to legacyTs,
            "updatedAt" to legacyTs,
            "invoiceDateMs" to 1_749_000_000_000L,
            "hasReceiptPhoto" to false,
        )
        invDs.parents.getOrPut(uid) { LinkedHashMap() }[legacyUpgradeId] = legacyServerMap
        val legacyInvoice = com.example.data.Invoice(
            id = legacyUpgradeId,
            title = "قديمة V1",
            amount = 45.0,
            amountMinor = 4_500L,
            categories = listOf(InvoiceCategory.GROCERIES.wireValue),
            invoiceDateMs = 1_749_000_000_000L,
            storageFormat = InvoiceStorageFormat.LEGACY_V1,
            schemaVersion = 1,
            revision = 0,
            itemCount = 0,
            createdAt = legacyTs,
            legacyFingerprint = com.example.data.InvoiceV2Codec.computeLegacyFingerprint(
                docId = legacyUpgradeId,
                data = legacyServerMap,
            ),
        )
        coordinator.hydrateConfirmedServerSnapshot(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            serverInvoices = listOf(legacyInvoice),
            serverIncomes = emptyList(),
            serverProfilePeriod = null,
        )
        val localLegacy = localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).invoices.first { it.id == legacyUpgradeId }
        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = legacyUpgradeId,
            title = "مرقاة V2",
            amount = 55.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "تمت الترقية",
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 55.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 55.0)),
            invoiceDateMs = 1_749_000_000_000L,
            editBase = localLegacy.toEditBase(),
        ).getOrThrow()

        invDs.failNextUpgradeAfterWrite = true
        val lostUpgradeRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(0, lostUpgradeRes.confirmedCount)
        assertEquals(0, lostUpgradeRes.conflictCount)
        val upgradeCountAfterLostAck = invDs.upgradeCallCount
        assertEquals(1, upgradeCountAfterLostAck)

        reopenDbAndCoordinator()
        val upgradeConfirm = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, upgradeConfirm.confirmedCount)
        assertEquals(upgradeCountAfterLostAck, invDs.upgradeCallCount)
        assertEquals(1, db.localLedgerDao().getInvoiceEntity(ws.workspaceId, legacyUpgradeId)!!.remoteRevision)

        // --- Case 5: DELETE Legacy V1 lost ack -> authoritative absence confirms with ZERO extra delete calls ---
        val legacyDelId = "legacy_del_1"
        invDs.parents.getOrPut(uid) { LinkedHashMap() }[legacyDelId] = legacyServerMap
        val legacyDelInvoice = legacyInvoice.copy(
            id = legacyDelId,
            legacyFingerprint = com.example.data.InvoiceV2Codec.computeLegacyFingerprint(
                docId = legacyDelId,
                data = legacyServerMap,
            ),
        )
        coordinator.hydrateConfirmedServerSnapshot(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            serverInvoices = listOf(legacyDelInvoice),
            serverIncomes = emptyList(),
            serverProfilePeriod = null,
        )
        localRepo.deleteInvoiceLocal(ws.workspaceId, uid, legacyDelId).getOrThrow()
        invDs.failNextDeleteLegacyAfterWrite = true
        assertEquals(0, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        val legacyDelCountAfterLostAck = invDs.deleteLegacyCallCount
        assertEquals(1, legacyDelCountAfterLostAck)

        reopenDbAndCoordinator()
        val legacyDelConfirm = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, legacyDelConfirm.confirmedCount)
        assertEquals(legacyDelCountAfterLostAck, invDs.deleteLegacyCallCount)
        assertNull(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).invoices.firstOrNull { it.id == legacyDelId })

        // --- Case 6: DELETE Income lost ack -> authoritative absence confirms with ZERO extra delete calls ---
        val incId = localRepo.addIncomeLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            amount = 600.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "حزيران",
            cycleStartLabel = "15 حزيران",
            source = null,
            recordedAtMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(1, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        localRepo.deleteIncomeLocal(ws.workspaceId, uid, incId).getOrThrow()
        incDs.failNextDeleteAfterWrite = true
        assertEquals(0, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        val incDelCountAfterLostAck = incDs.deleteIncomeCallCount
        assertEquals(1, incDelCountAfterLostAck)

        reopenDbAndCoordinator()
        val incDelConfirm = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, incDelConfirm.confirmedCount)
        assertEquals(incDelCountAfterLostAck, incDs.deleteIncomeCallCount)
        assertNull(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).incomes.firstOrNull { it.id == incId })
    }

    @Test
    fun b2_cancelUnsentCreateRightBeforeClaim_zeroRemoteWrites_andUpdateThenDeleteChains_andDeleteAfterAttemptedCreatePreservesCloudDelete() = runBlocking {
        val uid = "uid_b2_claim"
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val coordinator = LedgerSyncCoordinator(localRepo, remoteRepo)

        // 1. Cancel unsent CREATE right AFTER queue read and BEFORE atomic claim -> ZERO remote writes!
        val cancelInvId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "سيلغى قبل المطالبة",
            amount = 22.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 22.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 22.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        coordinator.onBeforeOutboxClaim = { op ->
            if (op.targetRecordId == cancelInvId) {
                localRepo.deleteInvoiceLocal(ws.workspaceId, uid, cancelInvId).getOrThrow()
            }
        }
        val cancelSummary = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        coordinator.onBeforeOutboxClaim = null
        assertEquals(0, cancelSummary.confirmedCount)
        assertEquals(0, invDs.commitBatchCount)
        assertTrue(invDs.parents[uid].isNullOrEmpty())
        assertNull(db.localLedgerDao().getInvoiceEntity(ws.workspaceId, cancelInvId))
        assertEquals(0, db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId).size)

        // 2. Synced invoice (rev 1) -> offline UPDATE + offline DELETE -> chains cleanly to rev 2 then tombstone rev 3!
        val chainId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "تسلسل تعديل ثم حذف",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        assertEquals(1, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)

        localRepo.updateInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            invoiceId = chainId,
            title = "معدل قبل الحذف",
            amount = 60.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 60.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 60.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        localRepo.deleteInvoiceLocal(ws.workspaceId, uid, chainId).getOrThrow()

        val chainRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(0, chainRes.conflictCount)
        assertEquals(2, chainRes.confirmedCount)
        assertEquals(3, (invDs.parents[uid]!![chainId]!!["revision"] as Number).toInt())
        assertEquals("DELETED", invDs.parents[uid]!![chainId]!!["state"])
        val chainTomb = db.localLedgerDao().getInvoiceEntity(ws.workspaceId, chainId)!!
        assertTrue(chainTomb.deletedLocally && chainTomb.remoteDeletedTombstone)
        assertEquals(LocalSyncStatus.SYNCED, chainTomb.syncStatus)
        assertNull(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).invoices.firstOrNull { it.id == chainId })

        // 3. Attempted/ambiguous CREATE (server already committed) + local delete -> MUST preserve cloud delete!
        val ambigCreateId = localRepo.createInvoiceLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            title = "إنشاء ثم حذف",
            amount = 33.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "حليب", price = 33.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 33.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        invDs.failNextBatchAfterWrite = true
        assertEquals(0, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        assertNotNull(invDs.parents[uid]!![ambigCreateId])

        // User deletes locally while CREATE is already AMBIGUOUS (attemptCount == 1)
        localRepo.deleteInvoiceLocal(ws.workspaceId, uid, ambigCreateId).getOrThrow()
        val opsAfterDel = db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId)
        assertEquals(2, opsAfterDel.size)
        assertTrue(opsAfterDel.any { it.operationType == LocalOutboxOpType.CREATE })
        assertTrue(opsAfterDel.any { it.operationType == LocalOutboxOpType.DELETE })

        // Dispatch reconciles CREATE (rev 1) and then executes DELETE (tombstone rev 2) cleanly!
        val cleanupRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(2, cleanupRes.confirmedCount)
        assertEquals("DELETED", invDs.parents[uid]!![ambigCreateId]!!["state"])
        assertEquals(2, (invDs.parents[uid]!![ambigCreateId]!!["revision"] as Number).toInt())
    }

    @Test
    fun b2_b3_ambiguousIncomeAndPartialPeriodFailure_neverClobberNewerManualPeriod_andSameMsClockRollbackWinsLatest() = runBlocking {
        val uid = "uid_b3_period_interleave"
        var clock = 1_750_000_000_000L
        localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir) { clock }) { clock }
        val ws = localRepo.selectAccountMode(uid)
        val invDs = SyncFakeInvoiceDataSource()
        val incDs = SyncFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        var coordinator = LedgerSyncCoordinator(localRepo, remoteRepo, clockMs = { clock })

        // 1. Ambiguous INCOME CREATE (WEEKLY, committed on server + ack lost) followed by newer manual MONTHLY selection
        incDs.failNextAtomicIncomeAfterWrite = true
        localRepo.addIncomeLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            amount = 1200.0,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "أسبوع",
            cycleStartLabel = "15 حزيران",
            source = null,
            recordedAtMs = clock,
        ).getOrThrow()
        assertEquals(0, coordinator.dispatchOutboxOnce(ws.workspaceId, uid).confirmedCount)
        assertEquals(1, incDs.incomes[uid]?.size)

        // User manually switches to MONTHLY BEFORE ambiguous income retries
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.MONTHLY).getOrThrow()

        val interleaveRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(2, interleaveRes.confirmedCount)
        assertEquals("MONTHLY", incDs.profiles[uid]?.get("selectedPeriod"))
        assertEquals(CyclePeriod.MONTHLY, CyclePeriod.fromWire(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).workspace?.selectedPeriod))

        // 2. Partial IncomeSavedPeriodUpdateFailed (WEEKLY) when user ALREADY queued a newer manual MONTHLY selection
        incDs.failPeriodUpdateOnAtomicIncome = true
        localRepo.addIncomeLocal(
            workspaceId = ws.workspaceId,
            accountUid = uid,
            amount = 1400.0,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "أسبوع 2",
            cycleStartLabel = "22 حزيران",
            source = null,
            recordedAtMs = clock + 1_000L,
        ).getOrThrow()
        // Queue a newer manual MONTHLY right behind the income op before dispatch
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.MONTHLY).getOrThrow()

        coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals("MONTHLY", incDs.profiles[uid]?.get("selectedPeriod"))
        assertEquals(0, db.localLedgerDao().getUnconfirmedOutbox(ws.workspaceId).size)

        // 3. Two same-ms period updates + backward clock jump + real SQLite DB close/reopen -> latest user choice wins!
        incDs.recordedPeriodWriteOrder.clear()
        val fixedT = 1_750_000_500_000L
        clock = fixedT
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.MONTHLY).getOrThrow()
        clock = fixedT - 120_000L // backward clock jump!
        localRepo.updateSelectedPeriodLocal(ws.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()

        // Close and reopen real SQLite DB
        db.close()
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        localRepo = LocalLedgerRepository(db, LocalReceiptCustody(db.localLedgerDao(), filesDir) { clock }) { clock }
        coordinator = LedgerSyncCoordinator(localRepo, remoteRepo, clockMs = { clock })

        val finalPeriodRes = coordinator.dispatchOutboxOnce(ws.workspaceId, uid)
        assertEquals(1, finalPeriodRes.confirmedCount)
        assertEquals(listOf(CyclePeriod.WEEKLY), incDs.recordedPeriodWriteOrder)
        assertEquals("WEEKLY", incDs.profiles[uid]?.get("selectedPeriod"))
        assertEquals(CyclePeriod.WEEKLY, CyclePeriod.fromWire(localRepo.readWorkspaceSnapshotAtomically(ws.workspaceId, expectedAccountUid = uid).workspace?.selectedPeriod))
    }
}
