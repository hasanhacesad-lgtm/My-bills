package com.example.data.sync

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.FawateeriRepository
import com.example.data.IncomeDataSource
import com.example.data.InvoiceBatchOp
import com.example.data.InvoiceCategory
import com.example.data.InvoiceDataSource
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import com.example.data.RawCollectionSnapshot
import com.example.data.RawDocument
import com.example.data.RawDocumentLookupResult
import com.example.data.ReceiptAttachmentStore
import com.example.data.local.FawateeriLocalDatabase
import com.example.data.local.LocalLedgerRepository
import com.example.data.local.LocalOperationCodec
import com.example.data.local.LocalOutboxOpType
import com.example.data.local.LocalReceiptCustody
import com.example.data.local.LocalTransferBatchState
import com.google.firebase.Timestamp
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuestTransferContractTest {

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var filesDir: File
    private var db: FawateeriLocalDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "fawateeri_guest_transfer_${UUID.randomUUID()}.db"
        filesDir = File(context.cacheDir, "guest_transfer_files_${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
        filesDir.deleteRecursively()
    }

    private fun openFileDb(): FawateeriLocalDatabase =
        Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
            .also { db = it }

    private fun pngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.MAGENTA)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private class TransferFakeInvoiceDataSource : InvoiceDataSource {
        val parents = LinkedHashMap<String, LinkedHashMap<String, Map<String, Any?>>>()
        val lines = LinkedHashMap<String, LinkedHashMap<Int, Map<String, Any?>>>()
        var failNextWriteAfterCommit = false
        private val writeCount = AtomicInteger(0)

        private fun userParents(uid: String) = parents.getOrPut(uid) { LinkedHashMap() }
        private fun key(uid: String, id: String) = "$uid/$id"

        override fun generateInvoiceId(uid: String): String = "gen_inv_${writeCount.incrementAndGet()}"
        override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> =
            MutableStateFlow(RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false))

        override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? =
            userParents(uid)[invoiceId]?.let { RawDocument(invoiceId, it) }

        override suspend fun getInvoiceParentResult(uid: String, invoiceId: String, fromServer: Boolean): RawDocumentLookupResult =
            RawDocumentLookupResult(getInvoiceParent(uid, invoiceId, fromServer), isFromCache = false, hasPendingWrites = false)

        override suspend fun getInvoiceLineItems(uid: String, invoiceId: String, fromServer: Boolean): RawCollectionSnapshot {
            val docs = lines[key(uid, invoiceId)].orEmpty().entries.sortedBy { it.key }.map { (slot, d) ->
                RawDocument(slot.toString(), d)
            }
            return RawCollectionSnapshot(docs, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {
            val nowTs = Timestamp(Date(1_750_000_000_000L))
            val uParents = userParents(uid)
            for (op in operations) {
                when (op) {
                    is InvoiceBatchOp.SetParent -> {
                        uParents[op.invoiceId] = op.payload.mapValues { (k, v) ->
                            if (k == "createdAt" || k == "updatedAt") nowTs else v
                        }
                    }
                    is InvoiceBatchOp.SetLineItem -> {
                        lines.getOrPut(key(uid, op.invoiceId)) { LinkedHashMap() }[op.slot] = op.payload.mapValues { (k, v) ->
                            if (k == "createdAt" || k == "updatedAt") nowTs else v
                        }
                    }
                    is InvoiceBatchOp.DeleteLineItem -> {
                        lines[key(uid, op.invoiceId)]?.remove(op.slot)
                    }
                }
            }
            writeCount.incrementAndGet()
            if (failNextWriteAfterCommit) {
                failNextWriteAfterCommit = false
                throw IOException("Simulated interrupted ack after transfer write")
            }
        }

        override suspend fun deleteLegacyParent(uid: String, invoiceId: String) {
            userParents(uid).remove(invoiceId)
        }

        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) = Unit
    }

    private class TransferFakeIncomeDataSource : IncomeDataSource {
        val profiles = LinkedHashMap<String, Map<String, Any?>>()
        val incomes = LinkedHashMap<String, LinkedHashMap<String, Map<String, Any?>>>()
        var selectedPeriodWriteCount = 0

        private fun userIncomes(uid: String) = incomes.getOrPut(uid) { LinkedHashMap() }

        override fun generateIncomeId(uid: String): String = "gen_inc_${UUID.randomUUID()}"
        override fun observeUserProfile(uid: String): Flow<RawDocumentLookupResult> =
            MutableStateFlow(RawDocumentLookupResult(profiles[uid]?.let { RawDocument(uid, it) }))

        override fun observeIncomes(uid: String): Flow<RawCollectionSnapshot> =
            MutableStateFlow(RawCollectionSnapshot(emptyList(), isFromCache = false, hasPendingWrites = false))

        override suspend fun getUserProfileResult(uid: String, fromServer: Boolean): RawDocumentLookupResult =
            RawDocumentLookupResult(profiles[uid]?.let { RawDocument(uid, it) })

        override suspend fun getIncomeResult(uid: String, incomeId: String, fromServer: Boolean): RawDocumentLookupResult =
            RawDocumentLookupResult(userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) })

        override suspend fun ensureProfileInitializedCas(uid: String, buildInitialProfile: () -> Map<String, Any>) {
            if (!profiles.containsKey(uid)) profiles[uid] = buildInitialProfile()
        }

        override suspend fun updateSelectedPeriodCas(
            uid: String,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
        ) {
            selectedPeriodWriteCount++
            val next = LinkedHashMap<String, Any?>().apply {
                putAll(profiles[uid] ?: buildInitialProfile(period))
            }
            next["selectedPeriod"] = period.wireValue
            profiles[uid] = next
        }

        override suspend fun commitIncomeAndPeriodAtomic(
            uid: String,
            incomeId: String,
            incomePayload: Map<String, Any>,
            period: CyclePeriod,
            buildInitialProfile: (CyclePeriod) -> Map<String, Any>,
            verifyBeforeCommit: (RawDocument?) -> Boolean,
        ): Boolean {
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            val shouldWrite = verifyBeforeCommit(existing)
            if (shouldWrite) {
                userIncomes(uid)[incomeId] = incomePayload
                selectedPeriodWriteCount++
                val next = LinkedHashMap<String, Any?>().apply {
                    putAll(profiles[uid] ?: buildInitialProfile(period))
                }
                next["selectedPeriod"] = period.wireValue
                profiles[uid] = next
            }
            return shouldWrite
        }

        override suspend fun commitHistoricalIncomeOnly(
            uid: String,
            incomeId: String,
            incomePayload: Map<String, Any>,
            verifyBeforeCommit: (RawDocument?) -> Boolean,
        ): Boolean {
            val existing = userIncomes(uid)[incomeId]?.let { RawDocument(incomeId, it) }
            val shouldWrite = verifyBeforeCommit(existing)
            if (shouldWrite) {
                userIncomes(uid)[incomeId] = incomePayload
            }
            // Deliberately NEVER modifies profiles[uid]["selectedPeriod"]
            return shouldWrite
        }

        override suspend fun deleteIncomeCas(
            uid: String,
            incomeId: String,
            verifyBeforeDelete: (RawDocument?) -> Unit,
        ) {
            userIncomes(uid).remove(incomeId)
        }
    }

    @Test
    fun mandatoryChronologyAndCycleIntegrity_interruptedAckAndDbReopen_zeroDuplicatesAndPreservesActiveCycle() = runBlocking {
        // Explicit contract test scenario:
        // Guest: MONTHLY ₺1,000 on day 1 + invoice ₺120 on day 2
        // Account: MONTHLY ₺900 on day 4 + invoice ₺70 on day 5
        // Transfer runs on day 6 ->
        //   - active cycle remains day 4
        //   - remaining balance is ₺830 (83_000 minor)
        //   - older Guest history is present with original day 1 / day 2 dates intact
        //   - target selectedPeriod is NOT overwritten
        //   - simulate interrupted ack + REAL Room DB close/reopen + rerun -> identical IDs, counts, amounts, dates, balance!

        val dayMs = 86_400_000L
        val day1 = 1_750_000_000_000L
        val day2 = day1 + 1 * dayMs
        val day4 = day1 + 3 * dayMs
        val day5 = day1 + 4 * dayMs
        val day6 = day1 + 5 * dayMs

        val uid = "uid_chronology_user"
        val invDs = TransferFakeInvoiceDataSource()
        val incDs = TransferFakeIncomeDataSource()
        val remoteRepo = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)

        // Phase 1: Seed Guest and Account in real file-backed Room DB
        val db1 = openFileDb()
        val custody1 = LocalReceiptCustody(db1.localLedgerDao(), filesDir) { day6 }
        val localRepo1 = LocalLedgerRepository(db1, custody1) { day6 }
        val syncCoord1 = LedgerSyncCoordinator(localRepo1, remoteRepo, clockMs = { day6 })
        val transferCoord1 = GuestTransferCoordinator(localRepo1, syncCoord1, clockMs = { day6 })

        val guestWs = localRepo1.selectGuestMode()
        // Guest receipt image on day 2 invoice
        val guestReceiptRef = custody1.stageFromInputStream(
            workspaceId = guestWs.workspaceId,
            ownerScopeId = guestWs.workspaceId,
            stream = ByteArrayInputStream(pngBytes()),
        ).getOrThrow()

        // Guest: MONTHLY ₺1,000 on day 1 + invoice ₺120 on day 2
        localRepo1.addIncomeLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            amount = 1000.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "دورة الضيف",
            cycleStartLabel = "اليوم 1",
            source = "ضيف",
            recordedAtMs = day1,
        ).getOrThrow()
        localRepo1.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            title = "فاتورة ضيف يوم 2",
            amount = 120.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = guestReceiptRef,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "مواد", price = 120.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 120.0)),
            invoiceDateMs = day2,
        ).getOrThrow()

        // Account: MONTHLY ₺900 on day 4 + invoice ₺70 on day 5 (synced)
        val accountWs = localRepo1.selectAccountMode(uid)
        localRepo1.addIncomeLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            amount = 900.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "دورة الحساب النشطة",
            cycleStartLabel = "اليوم 4",
            source = "حساب",
            recordedAtMs = day4,
        ).getOrThrow()
        localRepo1.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            title = "فاتورة حساب يوم 5",
            amount = 70.0,
            categories = listOf(InvoiceCategory.TRANSPORT),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "مواصلات", price = 70.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 70.0)),
            invoiceDateMs = day5,
        ).getOrThrow()
        syncCoord1.dispatchOutboxOnce(accountWs.workspaceId, uid)
        val periodWritesBeforeTransfer = incDs.selectedPeriodWriteCount

        // Inspect candidate: 1 invoice, 1 income, 1 receipt
        val candidate = transferCoord1.inspectTransferCandidate(guestWs.workspaceId, uid)
        assertEquals(1, candidate.invoiceCount)
        assertEquals(1, candidate.incomeCount)
        assertEquals(1, candidate.receiptCount)

        // Simulate interrupted ack during transfer upload
        invDs.failNextWriteAfterCommit = true
        val interruptedResult = transferCoord1.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = uid,
            targetAccountWorkspaceId = accountWs.workspaceId,
        )
        assertEquals(2, interruptedResult.totalItems)
        assertEquals(LocalTransferBatchState.PARTIAL_PAUSED, interruptedResult.finalState)

        // REAL Room database close + reopen before resuming!
        db1.close()
        db = null

        val db2 = openFileDb()
        val custody2 = LocalReceiptCustody(db2.localLedgerDao(), filesDir) { day6 + 10_000L }
        val localRepo2 = LocalLedgerRepository(db2, custody2) { day6 + 10_000L }
        val syncCoord2 = LedgerSyncCoordinator(localRepo2, remoteRepo, clockMs = { day6 + 10_000L })
        val transferCoord2 = GuestTransferCoordinator(localRepo2, syncCoord2, clockMs = { day6 + 10_000L })

        // Resume transfer after DB reopen
        val resumedResult = transferCoord2.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = uid,
            targetAccountWorkspaceId = accountWs.workspaceId,
        )
        assertEquals(LocalTransferBatchState.COMPLETED, resumedResult.finalState)
        assertEquals(2, resumedResult.completedItems)
        assertEquals(0, resumedResult.queuedPendingSyncItems)

        // Rerun once more to verify idempotency -> 0 new records!
        val rerunSummary = transferCoord2.inspectTransferCandidate(guestWs.workspaceId, uid)
        assertFalse("Already transferred records must not re-appear as candidates", rerunSummary.hasTransferableData)

        // Verify Account Room snapshot & dashboard projection on day 6
        val accountSnap = localRepo2.observeWorkspaceSnapshot(accountWs.workspaceId).first()
        assertEquals(2, accountSnap.invoices.size)
        assertEquals(2, accountSnap.incomes.size)

        // Verify server also has exact 2 invoices and 2 incomes (ZERO duplicates!)
        assertEquals(2, invDs.parents[uid]?.size)
        assertEquals(2, incDs.incomes[uid]?.size)
        // Verify target selectedPeriod was NEVER overwritten during historical transfer
        assertEquals(periodWritesBeforeTransfer, incDs.selectedPeriodWriteCount)

        // Verify original dates preserved
        val transferredGuestInv = accountSnap.invoices.first { it.title == "فاتورة ضيف يوم 2" }
        val transferredGuestInc = accountSnap.incomes.first { it.cycleLabel == "دورة الضيف" }
        assertEquals(day2, transferredGuestInv.invoiceDateMs)
        assertEquals(day1, transferredGuestInc.recordedAtMs)

        // Verify receipt custody: BOTH Guest source receipt AND Account target receipt copy are intact
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guestWs.workspaceId, guestReceiptRef))
        assertNotNull(
            ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, transferredGuestInv.receiptPhotoUri!!),
        )

        // Verify active cycle remains Day 4 (₺900) and remaining balance = ₺900 - ₺70 = ₺830 (83_000 minor)
        val projectedDay6 = DashboardProjection.project(
            invoices = accountSnap.invoices,
            incomes = accountSnap.incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = day6,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )
        assertEquals(day4, projectedDay6.cycleStartMs)
        assertEquals(90_000L, projectedDay6.cycleIncomeMinor)
        assertEquals(7_000L, projectedDay6.cycleExpensesMinor)
        assertEquals(83_000L, projectedDay6.remainingBalanceMinor)
    }

    @Test
    fun equalValueDistinctGuestInvoicesStayDistinct_andAccountBCannotTakeOverAccountABatch() = runBlocking {
        val t0 = 1_750_000_000_000L
        val database = openFileDb()
        val custody = LocalReceiptCustody(database.localLedgerDao(), filesDir) { t0 }
        val localRepo = LocalLedgerRepository(database, custody) { t0 }
        val invDs = TransferFakeInvoiceDataSource()
        val incDs = TransferFakeIncomeDataSource()
        val remoteA = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { "uid_alice" }, incomeDataSource = incDs)
        val syncA = LedgerSyncCoordinator(localRepo, remoteA, clockMs = { t0 })
        val transferA = GuestTransferCoordinator(localRepo, syncA, clockMs = { t0 })

        val guestWs = localRepo.selectGuestMode()
        val wsAlice = localRepo.ensureAccountWorkspace("uid_alice")
        val wsBob = localRepo.ensureAccountWorkspace("uid_bob")

        // Two equal-value distinct Guest invoices on the exact same date
        localRepo.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            title = "قهوة صباحية",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "قهوة", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = t0,
        ).getOrThrow()
        localRepo.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            title = "قهوة صباحية",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "قهوة", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = t0,
        ).getOrThrow()

        // Explicit consent NOT granted -> 0 records copied to Alice or Bob
        assertEquals(0, localRepo.observeWorkspaceSnapshot(wsAlice.workspaceId).first().invoices.size)
        assertEquals(0, localRepo.observeWorkspaceSnapshot(wsBob.workspaceId).first().invoices.size)

        // Start transfer for Alice and pause after first item via shouldContinue
        var ticks = 0
        val partialAlice = transferA.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = "uid_alice",
            targetAccountWorkspaceId = wsAlice.workspaceId,
            shouldContinue = { ++ticks <= 1 },
        )
        assertEquals(2, partialAlice.totalItems)
        // Both distinct source records were frozen with distinct deterministic target IDs
        val aliceBatchItems = database.localLedgerDao().getTransferItemsForBatch(partialAlice.batchId)
        assertEquals(2, aliceBatchItems.map { it.targetRecordId }.toSet().size)

        // Account B inspects transfer candidate: MUST NOT see or take over Alice's batch ID
        val bobCandidate = transferA.inspectTransferCandidate(guestWs.workspaceId, "uid_bob")
        assertEquals(null, bobCandidate.resumableBatchId)
        assertEquals(2, bobCandidate.invoiceCount)

        // Resume Alice to completion -> Alice receives BOTH distinct equal-value invoices
        val completeAlice = transferA.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = "uid_alice",
            targetAccountWorkspaceId = wsAlice.workspaceId,
        )
        assertEquals(LocalTransferBatchState.COMPLETED, completeAlice.finalState)
        assertEquals(2, localRepo.observeWorkspaceSnapshot(wsAlice.workspaceId).first().invoices.size)
        assertEquals(0, localRepo.observeWorkspaceSnapshot(wsBob.workspaceId).first().invoices.size)
    }

    @Test
    fun b3_guestTransferEnqueuesMonotonicIntentSeq_andPreservesConcurrentManualPeriodSelection() = runBlocking {
        val day1 = 1_750_000_000_000L
        val uid = "uid_transfer_seq"
        val database = openFileDb()
        val custody = LocalReceiptCustody(database.localLedgerDao(), filesDir) { day1 }
        val localRepo = LocalLedgerRepository(database, custody) { day1 }
        val invDs = TransferFakeInvoiceDataSource()
        val incDs = TransferFakeIncomeDataSource()
        val remote = FawateeriRepository(db = null, auth = null, invoiceDataSource = invDs, currentUidProvider = { uid }, incomeDataSource = incDs)
        val sync = LedgerSyncCoordinator(localRepo, remote, clockMs = { day1 })
        val transfer = GuestTransferCoordinator(localRepo, sync, clockMs = { day1 })

        val guestWs = localRepo.selectGuestMode()
        localRepo.addIncomeLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            amount = 800.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "ضيف قديم",
            cycleStartLabel = "1 حزيران",
            source = null,
            recordedAtMs = day1,
        ).getOrThrow()
        localRepo.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            title = "فاتورة منقولة",
            amount = 45.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 45.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 45.0)),
            invoiceDateMs = day1 + 1_000L,
        ).getOrThrow()

        // Account selects WEEKLY manually offline before transfer
        val accountWs = localRepo.selectAccountMode(uid)
        localRepo.updateSelectedPeriodLocal(accountWs.workspaceId, uid, CyclePeriod.WEEKLY).getOrThrow()

        // Pause transfer right after enqueuing by failing remote batch temporarily
        invDs.failNextWriteAfterCommit = true
        val partial = transfer.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = uid,
            targetAccountWorkspaceId = accountWs.workspaceId,
        )
        assertEquals(LocalTransferBatchState.PARTIAL_PAUSED, partial.finalState)

        // Inspect queued transfer outbox op: must carry deterministic op_tr_ ID + positive monotonic intentSeq + explicit prev receipt metadata
        val remainingOps = database.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId)
        assertTrue(remainingOps.any { it.operationId.startsWith("op_tr_") })
        val trInvOp = remainingOps.first { it.operationId.startsWith("op_tr_") && it.operationType == LocalOutboxOpType.CREATE }
        val decodedTr = LocalOperationCodec.decodeInvoicePayload(trInvOp.payloadJson)
        assertTrue("Transferred outbox op must stamp monotonic intentSeq", (decodedTr.intentSeq ?: 0L) > 0L)
        assertTrue(decodedTr.hasExplicitPreviousReceiptMetadata)

        // Resume transfer to completion
        val completed = transfer.executeConsentedTransfer(
            guestWorkspaceId = guestWs.workspaceId,
            targetAccountUid = uid,
            targetAccountWorkspaceId = accountWs.workspaceId,
        )
        assertEquals(LocalTransferBatchState.COMPLETED, completed.finalState)
        assertEquals("WEEKLY", incDs.profiles[uid]?.get("selectedPeriod"))
        assertEquals(1, invDs.parents[uid]?.size)
        assertEquals(1, incDs.incomes[uid]?.size)
    }
}
