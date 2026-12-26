package com.example.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.data.CyclePeriod
import com.example.data.DashboardProjection
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceSortOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.TimeZone
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomLedgerContractTest {

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var filesDir: File
    private var db: FawateeriLocalDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "fawateeri_room_contract_${UUID.randomUUID()}.db"
        filesDir = File(context.cacheDir, "room_contract_files_${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(dbName)
        filesDir.deleteRecursively()
    }

    private fun openFileBackedDb(): FawateeriLocalDatabase {
        return Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
            .also { db = it }
    }

    private fun createRepo(
        database: FawateeriLocalDatabase,
        clockMs: () -> Long = { 1_750_000_000_000L },
    ): LocalLedgerRepository {
        val custody = LocalReceiptCustody(
            dao = database.localLedgerDao(),
            filesDir = filesDir,
            clockMs = clockMs,
        )
        return LocalLedgerRepository(
            database = database,
            receiptCustody = custody,
            clockMs = clockMs,
        )
    }

    @Test
    fun offlineGuestStartup_crudAndCloseReopen_persistsWithZeroOutbox() = runBlocking {
        val t0 = 1_750_000_000_000L
        val db1 = openFileBackedDb()
        val repo1 = createRepo(db1) { t0 }

        val guestWs = repo1.selectGuestMode()
        assertTrue(LocalLedgerRepository.isGuestWorkspaceId(guestWs.workspaceId))
        assertEquals(LocalWorkspaceType.GUEST, guestWs.workspaceType)

        // Add income (₺2,500.00 MONTHLY)
        val incRes = repo1.addIncomeLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            amount = 2500.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "حزيران",
            cycleStartLabel = "15 حزيران",
            source = "راتب",
            recordedAtMs = t0,
        )
        assertTrue(incRes.isSuccess)

        // Add multi-item TRY invoice (1 and 30 line items tested below; here 2 items = ₺135.50)
        val invRes = repo1.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = null,
            title = "خبز وحليب",
            amount = 135.50,
            categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "فاتورة ضيف محلية",
            lineItems = listOf(
                InvoiceLineItem(name = "خبز", price = 25.50, category = InvoiceCategory.GROCERIES.wireValue, quantity = 2, unitPrice = 12.75),
                InvoiceLineItem(name = "صابون", price = 110.0, category = InvoiceCategory.CLEANING.wireValue, quantity = 1, unitPrice = 110.0),
            ),
            invoiceDateMs = t0 + 3_600_000L,
            currencyCode = InvoiceCurrencyCode.TRY,
        )
        assertTrue(invRes.isSuccess)
        val invId = invRes.getOrThrow()

        // Guest mode must NEVER enqueue any cloud outbox operations
        assertEquals(0, db1.localLedgerDao().getUnconfirmedOutbox(guestWs.workspaceId).size)

        // Close Room database completely and reopen from SQLite file
        db1.close()
        db = null

        val db2 = openFileBackedDb()
        val repo2 = createRepo(db2) { t0 + 5_000_000L }

        val choice = repo2.getOrInitWorkspaceChoice()
        assertEquals(LocalWorkspaceMode.GUEST, choice.activeMode)
        assertEquals(guestWs.workspaceId, choice.guestWorkspaceId)

        val snap = repo2.observeWorkspaceSnapshot(guestWs.workspaceId).first()
        assertEquals(1, snap.invoices.size)
        assertEquals(1, snap.incomes.size)
        assertEquals(invId, snap.invoices.first().id)
        assertEquals(13_550L, snap.invoices.first().amountMinor)
        assertEquals(2, snap.invoices.first().lineItems.size)
        assertEquals("فاتورة ضيف محلية", snap.invoices.first().notes)
        assertEquals(0, snap.pendingSyncCount)

        val projected = DashboardProjection.project(
            invoices = snap.invoices,
            incomes = snap.incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = t0 + 5_000_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )
        assertEquals(250_000L, projected.cycleIncomeMinor)
        assertEquals(13_550L, projected.cycleExpensesMinor)
        assertEquals(236_450L, projected.remainingBalanceMinor)
    }

    @Test
    fun workspaceIsolation_guestAliceBob_neverCrossContaminate() = runBlocking {
        val t0 = 1_750_000_000_000L
        val database = openFileBackedDb()
        val repo = createRepo(database) { t0 }

        val guest = repo.selectGuestMode()
        val alice = repo.ensureAccountWorkspace("uid_alice")
        val bob = repo.ensureAccountWorkspace("uid_bob")

        repo.createInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            title = "ضيف",
            amount = 10.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "ضيف", price = 10.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 10.0)),
            invoiceDateMs = t0,
        ).getOrThrow()

        repo.createInvoiceLocal(
            workspaceId = alice.workspaceId,
            accountUid = "uid_alice",
            title = "أليس",
            amount = 20.0,
            categories = listOf(InvoiceCategory.TRANSPORT),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "أليس", price = 20.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 20.0)),
            invoiceDateMs = t0,
        ).getOrThrow()

        repo.createInvoiceLocal(
            workspaceId = bob.workspaceId,
            accountUid = "uid_bob",
            title = "بوب",
            amount = 30.0,
            categories = listOf(InvoiceCategory.SERVICES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "بوب", price = 30.0, category = InvoiceCategory.SERVICES.wireValue, quantity = 1, unitPrice = 30.0)),
            invoiceDateMs = t0,
        ).getOrThrow()

        val guestSnap = repo.observeWorkspaceSnapshot(guest.workspaceId).first()
        val aliceSnap = repo.observeWorkspaceSnapshot(alice.workspaceId).first()
        val bobSnap = repo.observeWorkspaceSnapshot(bob.workspaceId).first()

        assertEquals(listOf("ضيف"), guestSnap.invoices.map { it.title })
        assertEquals(listOf("أليس"), aliceSnap.invoices.map { it.title })
        assertEquals(listOf("بوب"), bobSnap.invoices.map { it.title })

        // Outbox isolation: Guest = 0, Alice = 1, Bob = 1
        assertEquals(0, guestSnap.unconfirmedOutbox.size)
        assertEquals(1, aliceSnap.unconfirmedOutbox.size)
        assertEquals(1, bobSnap.unconfirmedOutbox.size)
        assertEquals("uid_alice", aliceSnap.unconfirmedOutbox.first().accountUid)
        assertEquals("uid_bob", bobSnap.unconfirmedOutbox.first().accountUid)
    }

    @Test
    fun invoiceLineItemBounds_1and30Items_shrinkUpdate_mixedCurrencies_andOverflowRollback() = runBlocking {
        val t0 = 1_750_000_000_000L
        val database = openFileBackedDb()
        val repo = createRepo(database) { t0 }
        val guest = repo.selectGuestMode()

        // 30 line items covering all 6 categories
        val allCats = InvoiceCategory.entries
        val thirtyItems = (1..30).map { i ->
            InvoiceLineItem(
                name = "منتج $i",
                price = 20.50,
                category = allCats[(i - 1) % allCats.size].wireValue,
                quantity = 2,
                unitPrice = 10.25,
            )
        }
        val expected30Total = 30 * 2 * 10.25 // 615.00 -> 61500 minor
        val id30 = repo.createInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            title = "فاتورة 30 صنف",
            amount = expected30Total,
            categories = allCats,
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة",
            lineItems = thirtyItems,
            invoiceDateMs = t0,
            currencyCode = InvoiceCurrencyCode.CUSTOM,
            customCurrencyLabel = "SAR",
        ).getOrThrow()

        val stored30 = repo.observeWorkspaceSnapshot(guest.workspaceId).first().invoices.first { it.id == id30 }
        assertEquals(30, stored30.lineItems.size)
        assertEquals(61_500L, stored30.amountMinor)
        assertEquals(InvoiceCurrencyCode.CUSTOM, stored30.resolvedCurrencyCode())
        assertEquals("SAR", stored30.customCurrencyLabel)

        // Shrink update from 30 items down to 2 items — verify old rows replaced cleanly (no orphan items)
        val shrinkRes = repo.updateInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            invoiceId = id30,
            title = "بعد التقليص",
            amount = 45.0,
            categories = listOf(InvoiceCategory.CLOTHING_SHOES, InvoiceCategory.OTHER),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "تم التحديث",
            lineItems = listOf(
                InvoiceLineItem(name = "حذاء", price = 30.0, category = InvoiceCategory.CLOTHING_SHOES.wireValue, quantity = 1, unitPrice = 30.0),
                InvoiceLineItem(name = "حزام", price = 15.0, category = InvoiceCategory.OTHER.wireValue, quantity = 1, unitPrice = 15.0),
            ),
            invoiceDateMs = t0,
            currencyCode = InvoiceCurrencyCode.USD,
            editBase = stored30.toEditBase(),
        )
        assertTrue(shrinkRes.isSuccess)
        val updated = repo.observeWorkspaceSnapshot(guest.workspaceId).first().invoices.first { it.id == id30 }
        assertEquals(2, updated.lineItems.size)
        assertEquals(4_500L, updated.amountMinor)
        assertEquals(InvoiceCurrencyCode.USD, updated.resolvedCurrencyCode())

        // Attempt invalid >30 items update -> must fail cleanly and roll back (stored invoice remains untouched)
        val invalid31 = (1..31).map {
            InvoiceLineItem(name = "x$it", price = 1.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 1.0)
        }
        val overflowRes = repo.updateInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            invoiceId = id30,
            title = "تجاوز",
            amount = 31.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = invalid31,
            invoiceDateMs = t0,
            currencyCode = InvoiceCurrencyCode.EUR,
            editBase = updated.toEditBase(),
        )
        assertTrue(overflowRes.isFailure)
        val afterRollback = repo.observeWorkspaceSnapshot(guest.workspaceId).first().invoices.first { it.id == id30 }
        assertEquals(2, afterRollback.lineItems.size)
        assertEquals(4_500L, afterRollback.amountMinor)
        assertEquals(InvoiceCurrencyCode.USD, afterRollback.resolvedCurrencyCode())
    }

    @Test
    fun durableDraftPersistence_survivesCloseReopen_withoutAffectingLedgerTotals() = runBlocking {
        val t0 = 1_750_000_000_000L
        val db1 = openFileBackedDb()
        val repo1 = createRepo(db1) { t0 }
        val guest = repo1.selectGuestMode()

        repo1.saveInvoiceDraft(
            workspaceId = guest.workspaceId,
            draftKind = LocalDraftKind.NEW_INVOICE,
            routeId = "inv_new_7",
            editingRecordId = null,
            payload = LocalOperationCodec.DurableInvoiceDraftPayload(
                rows = listOf(
                    com.example.data.DraftLineItem(1L, "قهوة", "2", "45.50", InvoiceCategory.GROCERIES)
                ),
                nextRowId = 2L,
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = "",
                analysisExpanded = false,
                notes = "مسودة قيد الكتابة",
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                invoiceDateMs = t0,
                legacyReconciliationRequired = false,
                legacyReasonMessage = null,
                legacyReconciliationAcknowledged = true,
            ),
            stagedReceiptRef = null,
            committedReceiptRef = null,
            draftVersion = 3L,
        )

        // Ledger must still have 0 invoices
        assertEquals(0, repo1.observeWorkspaceSnapshot(guest.workspaceId).first().invoices.size)

        db1.close()
        db = null

        val db2 = openFileBackedDb()
        val repo2 = createRepo(db2) { t0 + 1000L }
        val restored = repo2.getInvoiceDraft(guest.workspaceId, LocalDraftKind.NEW_INVOICE)
        assertNotNull(restored)
        assertEquals("inv_new_7", restored!!.routeId)
        assertEquals(3L, restored.draftVersion)
        val decoded = LocalOperationCodec.decodeInvoiceDraft(restored.payloadJson)
        assertNotNull(decoded)
        assertEquals("مسودة قيد الكتابة", decoded!!.notes)
        assertEquals(1, decoded.rows.size)
        assertEquals("قهوة", decoded.rows.first().name)
        assertEquals(0, repo2.observeWorkspaceSnapshot(guest.workspaceId).first().invoices.size)
    }

    @Test
    fun roomScaleBenchmark_100and1000Invoices_exactTotals_deterministicOrder_noTruncation() = runBlocking {
        val database = openFileBackedDb()
        val dao = database.localLedgerDao()
        val repo = createRepo(database) { 1_750_000_000_000L }
        val guest = repo.selectGuestMode()
        val baseTime = 1_750_000_000_000L

        // --- Scale Pass 1: 100 invoices (600 line items) ---
        val write100Start = System.nanoTime()
        database.withTransaction {
            val invoices = ArrayList<LocalInvoiceEntity>(100)
            val items = ArrayList<LocalInvoiceLineItemEntity>(600)
            val cats = InvoiceCategory.entries
            for (i in 0 until 100) {
                val invId = "bench100_$i"
                val invDate = baseTime + i * 60_000L
                val lineUnitMinor = 1_000L + (i % 10) * 25L // 10.00..12.25
                val lineTotalMinor = lineUnitMinor * 6L
                invoices.add(
                    LocalInvoiceEntity(
                        workspaceId = guest.workspaceId,
                        invoiceId = invId,
                        title = "فاتورة رقم $i",
                        amountMinor = lineTotalMinor,
                        categoriesJson = LocalOperationCodec.encodeStringList(cats.map { it.wireValue }),
                        currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                        customCurrencyLabel = null,
                        invoiceDateMs = invDate,
                        notes = null,
                        hasReceiptPhoto = false,
                        receiptRef = null,
                        storageFormat = "V2_SUBCOLLECTION",
                        schemaVersion = 2,
                        remoteRevision = 1,
                        remoteItemCount = 6,
                        legacyFingerprint = null,
                        createdAtSeconds = invDate / 1000L,
                        createdAtNanos = 0,
                        updatedAtMs = invDate,
                        localGeneration = 1L,
                        deletedLocally = false,
                        remoteDeletedTombstone = false,
                        syncStatus = LocalSyncStatus.LOCAL_ONLY,
                        conflictMessage = null,
                    )
                )
                for (j in 0 until 6) {
                    items.add(
                        LocalInvoiceLineItemEntity(
                            workspaceId = guest.workspaceId,
                            invoiceId = invId,
                            slot = j,
                            name = "صنف_${i}_$j",
                            category = cats[j % cats.size].wireValue,
                            quantity = 1,
                            unitPriceMinor = lineUnitMinor,
                            lineTotalMinor = lineUnitMinor,
                        )
                    )
                }
            }
            for (inv in invoices) dao.upsertInvoice(inv)
            dao.upsertInvoiceLineItems(items)
        }
        val write100Ms = (System.nanoTime() - write100Start) / 1_000_000.0

        val read100Start = System.nanoTime()
        val snap100 = repo.observeWorkspaceSnapshot(guest.workspaceId).first()
        val projected100 = DashboardProjection.project(
            invoices = snap100.invoices,
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "صنف_50_3",
            sortOrder = InvoiceSortOrder.HIGHEST_AMOUNT,
            nowMs = baseTime + 7_000_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )
        val read100Ms = (System.nanoTime() - read100Start) / 1_000_000.0

        assertEquals(100, snap100.invoices.size)
        assertEquals(600, snap100.invoices.sumOf { it.lineItems.size })
        assertEquals(1, projected100.filteredInvoices.size)
        assertEquals("bench100_50", projected100.filteredInvoices.first().id)

        // --- Scale Pass 2: Add 900 more invoices -> 1,000 total invoices (6,000 line items) ---
        val write900Start = System.nanoTime()
        database.withTransaction {
            val cats = InvoiceCategory.entries
            val itemsBatch = ArrayList<LocalInvoiceLineItemEntity>(5_400)
            for (i in 100 until 1000) {
                val invId = "bench1000_$i"
                val invDate = baseTime + i * 60_000L
                val lineUnitMinor = 1_000L + (i % 10) * 25L
                val lineTotalMinor = lineUnitMinor * 6L
                dao.upsertInvoice(
                    LocalInvoiceEntity(
                        workspaceId = guest.workspaceId,
                        invoiceId = invId,
                        title = "فاتورة رقم $i",
                        amountMinor = lineTotalMinor,
                        categoriesJson = LocalOperationCodec.encodeStringList(cats.map { it.wireValue }),
                        currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                        customCurrencyLabel = null,
                        invoiceDateMs = invDate,
                        notes = null,
                        hasReceiptPhoto = false,
                        receiptRef = null,
                        storageFormat = "V2_SUBCOLLECTION",
                        schemaVersion = 2,
                        remoteRevision = 1,
                        remoteItemCount = 6,
                        legacyFingerprint = null,
                        createdAtSeconds = invDate / 1000L,
                        createdAtNanos = 0,
                        updatedAtMs = invDate,
                        localGeneration = 1L,
                        deletedLocally = false,
                        remoteDeletedTombstone = false,
                        syncStatus = LocalSyncStatus.LOCAL_ONLY,
                        conflictMessage = null,
                    )
                )
                for (j in 0 until 6) {
                    itemsBatch.add(
                        LocalInvoiceLineItemEntity(
                            workspaceId = guest.workspaceId,
                            invoiceId = invId,
                            slot = j,
                            name = "صنف_${i}_$j",
                            category = cats[j % cats.size].wireValue,
                            quantity = 1,
                            unitPriceMinor = lineUnitMinor,
                            lineTotalMinor = lineUnitMinor,
                        )
                    )
                }
            }
            dao.upsertInvoiceLineItems(itemsBatch)
        }
        val write1000TotalMs = write100Ms + (System.nanoTime() - write900Start) / 1_000_000.0

        val read1000Start = System.nanoTime()
        val snap1000 = repo.observeWorkspaceSnapshot(guest.workspaceId).first()
        val projected1000 = DashboardProjection.project(
            invoices = snap1000.invoices,
            incomes = emptyList(),
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = baseTime + 60_000_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )
        val read1000Ms = (System.nanoTime() - read1000Start) / 1_000_000.0

        assertEquals(1000, snap1000.invoices.size)
        assertEquals(6000, snap1000.invoices.sumOf { it.lineItems.size })
        assertEquals(1000, projected1000.filteredInvoices.size)
        // Verify deterministic newest-first order
        assertEquals("bench1000_999", projected1000.filteredInvoices.first().id)
        assertEquals("bench100_0", projected1000.filteredInvoices.last().id)

        // Exact sum verification: for each group of 10 indices, lineUnitMinor = 1000 + (0..9)*25 -> avg 1112.5 * 6 = 6675 per invoice -> 1000 * 6675 = 6,675,000 minor
        val expectedSumMinor = (0 until 1000).sumOf { i -> (1_000L + (i % 10) * 25L) * 6L }
        assertEquals(expectedSumMinor, snap1000.invoices.sumOf { it.amountMinor ?: 0L })
        assertFalse(snap1000.invoices.any { it.lineItems.size != 6 })

        println(
            "ROOM_BENCHMARK_RESULT: " +
                "write100Ms=${"%.2f".format(write100Ms)}, read100Ms=${"%.2f".format(read100Ms)}, " +
                "write1000Ms=${"%.2f".format(write1000TotalMs)}, read1000Ms=${"%.2f".format(read1000Ms)}, " +
                "invoices=1000, lineItems=6000, exactTotalMinor=$expectedSumMinor"
        )
    }

    @Test
    fun exportedRoomSchemaV1_existsAndContainsAllNormalizedTables() {
        // Locate exported schema file produced by Room KSP compiler in app/schemas/
        val candidates = listOf(
            File("schemas/com.example.data.local.FawateeriLocalDatabase/1.json"),
            File("app/schemas/com.example.data.local.FawateeriLocalDatabase/1.json"),
        )
        val schemaFile = candidates.firstOrNull { it.exists() && it.length() > 500L }
        assertNotNull("Expected KSP-exported Room schema 1.json to exist", schemaFile)
        val text = schemaFile!!.readText(Charsets.UTF_8)
        assertTrue(text.contains("\"version\": 1"))
        val requiredTables = listOf(
            "app_workspace_choice",
            "local_workspaces",
            "local_invoices",
            "local_invoice_line_items",
            "local_incomes",
            "local_receipts",
            "local_outbox_operations",
            "local_drafts",
            "local_guest_transfer_batches",
            "local_guest_transfer_items",
        )
        requiredTables.forEach { table ->
            assertTrue("Missing table $table in exported Room schema", text.contains("\"$table\""))
        }
    }

    @Test
    fun rA_workspaceAuthority_rejectsMismatchedWorkspaceOrUid_onMutationsAndAtomicRead() = runBlocking {
        val t0 = 1_750_000_000_000L
        val database = openFileBackedDb()
        val repo = createRepo(database) { t0 }

        val guestWs = repo.selectGuestMode()
        val aliceWs = repo.ensureAccountWorkspace("uid_alice_auth")

        // Guest workspace MUST reject non-null accountUid on mutations and atomic read
        val guestWrongUidCreate = repo.createInvoiceLocal(
            workspaceId = guestWs.workspaceId,
            accountUid = "uid_alice_auth",
            title = "مرفوض",
            amount = 20.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 20.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 20.0)),
            invoiceDateMs = t0,
        )
        assertTrue(guestWrongUidCreate.isFailure)
        assertTrue(repo.updateSelectedPeriodLocal(guestWs.workspaceId, "uid_alice_auth", CyclePeriod.WEEKLY).isFailure)

        var guestReadRejected = false
        try {
            repo.readWorkspaceSnapshotAtomically(guestWs.workspaceId, expectedAccountUid = "uid_alice_auth")
        } catch (_: IllegalArgumentException) {
            guestReadRejected = true
        }
        assertTrue(guestReadRejected)

        // Account workspace MUST reject null or wrong accountUid
        val aliceNullUidCreate = repo.createInvoiceLocal(
            workspaceId = aliceWs.workspaceId,
            accountUid = null,
            title = "مرفوض",
            amount = 20.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 20.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 20.0)),
            invoiceDateMs = t0,
        )
        assertTrue(aliceNullUidCreate.isFailure)

        val aliceWrongUidCreate = repo.createInvoiceLocal(
            workspaceId = aliceWs.workspaceId,
            accountUid = "uid_bob_intruder",
            title = "مرفوض",
            amount = 20.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 20.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 20.0)),
            invoiceDateMs = t0,
        )
        assertTrue(aliceWrongUidCreate.isFailure)
        assertTrue(
            repo.addIncomeLocal(
                workspaceId = aliceWs.workspaceId,
                accountUid = "uid_bob_intruder",
                amount = 100.0,
                periodType = CyclePeriod.MONTHLY,
                cycleLabel = "حزيران",
                cycleStartLabel = "15 حزيران",
                source = null,
                recordedAtMs = t0,
            ).isFailure
        )
        assertTrue(repo.updateSelectedPeriodLocal(aliceWs.workspaceId, "uid_bob_intruder", CyclePeriod.WEEKLY).isFailure)

        var accountReadRejected = false
        try {
            repo.readWorkspaceSnapshotAtomically(aliceWs.workspaceId, expectedAccountUid = "uid_bob_intruder")
        } catch (_: IllegalArgumentException) {
            accountReadRejected = true
        }
        assertTrue(accountReadRejected)

        // Verify zero records leaked into either workspace
        assertEquals(0, repo.readWorkspaceSnapshotAtomically(guestWs.workspaceId, expectedAccountUid = null).invoices.size)
        assertEquals(0, repo.readWorkspaceSnapshotAtomically(aliceWs.workspaceId, expectedAccountUid = "uid_alice_auth").invoices.size)
        assertEquals(0, database.localLedgerDao().getUnconfirmedOutbox(aliceWs.workspaceId).size)
    }

    @Test
    fun rA_transactionalObservation_neverEmitsPartialMultiTableInvoiceLineState_andGuestSearchIsPureLocal() = runBlocking {
        val t0 = 1_750_000_000_000L
        val database = openFileBackedDb()
        val repo = createRepo(database) { t0 }
        val guest = repo.selectGuestMode()

        val initialItems = (1..5).map { i ->
            InvoiceLineItem(
                name = "عنصر $i",
                price = 10.0,
                category = InvoiceCategory.GROCERIES.wireValue,
                quantity = 1,
                unitPrice = 10.0,
            )
        }
        val invId = repo.createInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            title = "خمسة أصناف",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة بحث",
            lineItems = initialItems,
            invoiceDateMs = t0,
        ).getOrThrow()

        val firstEmissionReady = CompletableDeferred<Unit>()
        val collected = async {
            withTimeout(10_000L) {
                repo.observeWorkspaceSnapshot(guest.workspaceId)
                    .onEach { firstEmissionReady.complete(Unit) }
                    .take(2)
                    .toList()
            }
        }

        // Wait deterministically until initial snapshot is observed, then atomically shrink 5 -> 2 items
        firstEmissionReady.await()
        val snapBefore = repo.readWorkspaceSnapshotAtomically(guest.workspaceId, expectedAccountUid = null)
        assertEquals(5, snapBefore.invoices.single().lineItems.size)
        assertEquals(5_000L, snapBefore.invoices.single().amountMinor)

        repo.updateInvoiceLocal(
            workspaceId = guest.workspaceId,
            accountUid = null,
            invoiceId = invId,
            title = "صنفان فقط",
            amount = 35.0,
            categories = listOf(InvoiceCategory.TRANSPORT),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "بحث محلي فقط",
            lineItems = listOf(
                InvoiceLineItem(name = "تذكرة أ", price = 20.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 20.0),
                InvoiceLineItem(name = "تذكرة ب", price = 15.0, category = InvoiceCategory.TRANSPORT.wireValue, quantity = 1, unitPrice = 15.0),
            ),
            invoiceDateMs = t0,
        ).getOrThrow()

        val snapshots = collected.await()
        assertEquals(2, snapshots.size)
        snapshots.forEach { snap ->
            snap.invoices.forEach { inv ->
                val sumLineMinor = inv.lineItems.sumOf { it.resolvedLineTotalMinor() ?: 0L }
                assertEquals(
                    "Transactional snapshot must never mix parent amountMinor with partial line items",
                    inv.amountMinor,
                    sumLineMinor,
                )
            }
        }
        val finalSnap = repo.readWorkspaceSnapshotAtomically(guest.workspaceId, expectedAccountUid = null)
        assertEquals(2, finalSnap.invoices.single().lineItems.size)
        assertEquals(3_500L, finalSnap.invoices.single().amountMinor)

        val projected = DashboardProjection.project(
            invoices = finalSnap.invoices,
            incomes = finalSnap.incomes,
            period = CyclePeriod.MONTHLY,
            query = "تذكرة ب",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = t0 + 1_000L,
            timeZone = TimeZone.getTimeZone("Europe/Istanbul"),
        )
        assertEquals(1, projected.filteredInvoices.size)
        assertEquals(invId, projected.filteredInvoices.single().id)
        assertEquals(0, database.localLedgerDao().getUnconfirmedOutbox(guest.workspaceId).size)
    }

    @Test
    fun rB3_selectedPeriodTransactionRollback_revertsWorkspacePeriodAndGenerationAtomically() = runBlocking {
        val t0 = 1_750_000_000_000L
        val db1 = openFileBackedDb()
        val repo1 = createRepo(db1) { t0 }
        val accountWs = repo1.selectAccountMode("uid_period_rollback")

        val beforeWs = db1.localLedgerDao().getWorkspace(accountWs.workspaceId)!!
        assertEquals(CyclePeriod.MONTHLY.wireValue, beforeWs.selectedPeriod)
        val beforeGen = beforeWs.localGeneration

        // Inject a failure right before outbox enqueue inside the single Room transaction
        repo1.onBeforePeriodOutboxEnqueueInTx = {
            throw IllegalStateException("Simulated SQLite outbox enqueue failure")
        }
        val failedResult = repo1.updateSelectedPeriodLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = "uid_period_rollback",
            period = CyclePeriod.WEEKLY,
        )
        assertTrue("Expected period update to fail when outbox enqueue throws", failedResult.isFailure)

        // Verify workspace selectedPeriod & localGeneration rolled back completely + 0 outbox rows
        val afterFailWs = db1.localLedgerDao().getWorkspace(accountWs.workspaceId)!!
        assertEquals(CyclePeriod.MONTHLY.wireValue, afterFailWs.selectedPeriod)
        assertEquals(beforeGen, afterFailWs.localGeneration)
        assertEquals(0, db1.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).size)

        // Verify rollback persists cleanly after closing and reopening SQLite file
        db1.close()
        db = null
        val db2 = openFileBackedDb()
        val reopenedWs = db2.localLedgerDao().getWorkspace(accountWs.workspaceId)!!
        assertEquals(CyclePeriod.MONTHLY.wireValue, reopenedWs.selectedPeriod)
        assertEquals(beforeGen, reopenedWs.localGeneration)
        assertEquals(0, db2.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).size)
    }
}
