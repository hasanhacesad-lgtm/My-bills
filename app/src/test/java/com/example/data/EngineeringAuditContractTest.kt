package com.example.data

import com.example.AuthIdentity
import com.example.authSessionEpochFlow
import com.example.ui.AuthenticatedRoute
import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.example.ui.components.MainTab
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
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
import java.io.File
import java.security.MessageDigest
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Consolidated audit regression suite covering A01, A02, A03, A06, A08, A09, A11,
 * A12, A13, A14, and A15 against real production Repository/ViewModel/Codec/Formatter/Projection
 * classes and static project configuration invariants.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineeringAuditContractTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class AuditInvoiceDataSource : InvoiceDataSource {
        private val idCounter = AtomicInteger(1)
        private val tsSec = AtomicInteger(1_737_000_000)

        val parents = ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Any?>>>()
        val lineItems = ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Any?>>>>()
        private val parentFlows = ConcurrentHashMap<String, MutableSharedFlow<RawCollectionSnapshot>>()

        var commitGate: CompletableDeferred<Unit>? = null
        var failCommitAfterApply: Exception? = null
        var childReadFailureOnce: Pair<String, Exception>? = null
        var onBeforeLegacyDelete: ((String) -> Unit)? = null
        val commitCount = AtomicInteger(0)
        val legacyDeleteCasCount = AtomicInteger(0)

        fun nextTs(): Timestamp = Timestamp(tsSec.incrementAndGet().toLong(), 0)

        private fun resolveTimestamps(payload: Map<String, Any>): Map<String, Any?> {
            val ts = nextTs()
            return payload.mapValues { (_, v) -> if (v is FieldValue) ts else v }
        }

        private fun flowFor(uid: String): MutableSharedFlow<RawCollectionSnapshot> =
            parentFlows.computeIfAbsent(uid) {
                MutableSharedFlow<RawCollectionSnapshot>(replay = 1, extraBufferCapacity = 16).apply {
                    tryEmit(snapshotFor(uid))
                }
            }

        private fun snapshotFor(uid: String): RawCollectionSnapshot = RawCollectionSnapshot(
            documents = parents[uid].orEmpty().entries.map { (id, data) -> RawDocument(id, data) },
            isFromCache = false,
            hasPendingWrites = false,
        )

        fun emitParents(uid: String) {
            flowFor(uid).tryEmit(snapshotFor(uid))
        }

        fun seedV2Invoice(uid: String, id: String, rev: Int, rowCount: Int, baseMinor: Long = 1_000L, dateMs: Long = 1_736_000_000_000L) {
            val ts = nextTs()
            parents.computeIfAbsent(uid) { ConcurrentHashMap() }[id] = mapOf(
                "userId" to uid,
                "schemaVersion" to 2L,
                "state" to "ACTIVE",
                "revision" to rev.toLong(),
                "itemCount" to rowCount.toLong(),
                "invoiceDateMs" to dateMs,
                "currencyCode" to "TRY",
                "hasReceiptPhoto" to false,
                "createdAt" to ts,
                "updatedAt" to ts,
            )
            val rows = ConcurrentHashMap<String, Map<String, Any?>>()
            for (slot in 0 until rowCount) {
                val cat = InvoiceCategory.entries[slot % InvoiceCategory.entries.size]
                rows[slot.toString()] = mapOf(
                    "userId" to uid,
                    "invoiceId" to id,
                    "slot" to slot.toLong(),
                    "revision" to rev.toLong(),
                    "name" to "منتج_${id}_$slot",
                    "category" to cat.wireValue,
                    "quantity" to 1L,
                    "unitPriceMinor" to baseMinor,
                    "updatedAt" to ts,
                )
            }
            lineItems.computeIfAbsent(uid) { ConcurrentHashMap() }[id] = rows
        }

        fun seedLegacyV1(uid: String, id: String, title: String, amount: Double, dateMs: Long = 1_736_000_000_000L) {
            val ts = nextTs()
            parents.computeIfAbsent(uid) { ConcurrentHashMap() }[id] = mapOf(
                "userId" to uid,
                "title" to title,
                "amount" to amount,
                "categories" to listOf("GROCERIES"),
                "hasReceiptPhoto" to false,
                "invoiceDateMs" to dateMs,
                "currencyCode" to "TRY",
                "createdAt" to ts,
                "updatedAt" to ts,
            )
        }

        override fun generateInvoiceId(uid: String): String = "inv_audit_${idCounter.getAndIncrement()}"
        override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> = flowFor(uid)

        override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? {
            return parents[uid]?.get(invoiceId)?.let { RawDocument(invoiceId, it) }
        }

        override suspend fun getInvoiceLineItems(uid: String, invoiceId: String, fromServer: Boolean): RawCollectionSnapshot {
            childReadFailureOnce?.let { (targetId, err) ->
                if (targetId == invoiceId) {
                    childReadFailureOnce = null
                    throw err
                }
            }
            val docs = lineItems[uid]?.get(invoiceId).orEmpty().entries.map { (slot, data) ->
                RawDocument(slot, data)
            }
            return RawCollectionSnapshot(docs, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {
            commitGate?.await()
            val userParents = parents.computeIfAbsent(uid) { ConcurrentHashMap() }
            val userRows = lineItems.computeIfAbsent(uid) { ConcurrentHashMap() }
            for (op in operations) {
                when (op) {
                    is InvoiceBatchOp.SetParent -> userParents[op.invoiceId] = resolveTimestamps(op.payload)
                    is InvoiceBatchOp.SetLineItem -> {
                        userRows.computeIfAbsent(op.invoiceId) { ConcurrentHashMap() }[op.slot.toString()] =
                            resolveTimestamps(op.payload)
                    }
                    is InvoiceBatchOp.DeleteLineItem -> userRows[op.invoiceId]?.remove(op.slot.toString())
                }
            }
            commitCount.incrementAndGet()
            emitParents(uid)
            failCommitAfterApply?.let { err ->
                failCommitAfterApply = null
                throw err
            }
        }

        override suspend fun deleteLegacyParent(uid: String, invoiceId: String) {
            parents[uid]?.remove(invoiceId)
            emitParents(uid)
        }

        override suspend fun deleteLegacyParentCas(
            uid: String,
            invoiceId: String,
            verifyBeforeDelete: (currentServerParent: RawDocument?) -> Unit,
        ) {
            legacyDeleteCasCount.incrementAndGet()
            onBeforeLegacyDelete?.invoke(invoiceId)
            val current = getInvoiceParent(uid, invoiceId, fromServer = true)
            verifyBeforeDelete(current)
            deleteLegacyParent(uid, invoiceId)
        }

        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (currentServerParent: RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) {
            val current = getInvoiceParent(uid, invoiceId, fromServer = true)
            val (p, ls) = buildV2Upgrade(current)
            val ops = mutableListOf<InvoiceBatchOp>(InvoiceBatchOp.SetParent(invoiceId, p))
            ls.forEach { (slot, payload) -> ops.add(InvoiceBatchOp.SetLineItem(invoiceId, slot, payload)) }
            commitBatch(uid, ops)
        }
    }

    private fun makeRepo(
        ds: AuditInvoiceDataSource,
        uid: String,
        incomes: List<IncomeRecord> = emptyList(),
        profile: UserProfile? = UserProfile(userId = uid, selectedPeriod = CyclePeriod.MONTHLY.wireValue),
    ): FawateeriRepository = FawateeriRepository(
        db = null,
        auth = null,
        invoiceDataSource = ds,
        currentUidProvider = { uid },
        profileObservationProvider = {
            flowOf(
                ProfileObservation(
                    profile = profile,
                    coverageState = StreamCoverageState.CONFIRMED,
                )
            )
        },
        incomesObservationProvider = {
            flowOf(
                IncomeObservation(
                    incomes = incomes,
                    coverageState = StreamCoverageState.CONFIRMED,
                )
            )
        },
        retryDelayMs = 0L,
    )

    @Test
    fun hAuditRouteAndDraftRecreation() = runTest {
        val uid = "alice_a01"
        val ds = AuditInvoiceDataSource()
        val fixedNow = 1_736_200_000_000L
        val vm = FawateeriViewModel(makeRepo(ds, uid), uid, clockMs = { fixedNow })
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        // Open new invoice draft -> update fields -> navigate Back -> reopen SAME draft
        vm.openNewInvoiceEditor()
        val initialDraft = requireNotNull(vm.invoiceEditorDraft.value)
        assertTrue(vm.activeRoute.value is AuthenticatedRoute.InvoiceEditor)
        assertEquals(fixedNow, initialDraft.invoiceDateMs)

        vm.updateInvoiceEditorDraft(expectedRouteId = initialDraft.editorRouteId) { cur ->
            cur.copy(
                rows = listOf(
                    DraftLineItem(
                        id = cur.rows.first().id,
                        name = "حليب طازج",
                        quantityText = "2",
                        unitPriceText = "14.50",
                        category = InvoiceCategory.GROCERIES,
                    )
                ),
                currencyCode = InvoiceCurrencyCode.USD,
                notes = "ملاحظة محفوظة",
            )
        }

        // Simulate Activity recreation (ViewModel retains route & exact draft!)
        assertTrue(vm.activeRoute.value is AuthenticatedRoute.InvoiceEditor)
        assertEquals("حليب طازج", vm.invoiceEditorDraft.value?.rows?.first()?.name)
        assertEquals(InvoiceCurrencyCode.USD, vm.invoiceEditorDraft.value?.currencyCode)

        // Navigate Back while a pending create exists (in-flight/ambiguous) -> retains draft so reopening restores SAME draft
        val pendingLine = InvoiceLineItem("حليب طازج", 29.0, InvoiceCategory.GROCERIES.wireValue, 2, 14.50, 0, 1_450L, 2_900L)
        ds.failCommitAfterApply = RuntimeException("ambiguous_network_timeout")
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "حليب طازج",
            amount = 29.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة محفوظة",
            lineItems = listOf(pendingLine),
            invoiceDateMs = fixedNow,
            currencyCode = InvoiceCurrencyCode.USD,
            customCurrencyLabel = null,
            routeOwnerId = initialDraft.editorRouteId,
            submittedDraftVersion = vm.invoiceEditorDraft.value!!.draftVersion,
        )
        advanceUntilIdle()
        vm.navigateBackFromInvoiceEditor()
        assertEquals(AuthenticatedRoute.Main(MainTab.INVOICES), vm.activeRoute.value)

        vm.openNewInvoiceEditor()
        val reopened = requireNotNull(vm.invoiceEditorDraft.value)
        assertEquals(
            "Same editorRouteId must be restored on Back/reopen while pending",
            initialDraft.editorRouteId,
            reopened.editorRouteId,
        )
        assertEquals("حليب طازج", reopened.rows.first().name)
        assertEquals("ملاحظة محفوظة", reopened.notes)
        assertEquals(fixedNow, reopened.invoiceDateMs)

        // Income draft survives route preservation as well
        vm.openIncomeEntry(CyclePeriod.MONTHLY)
        assertTrue(vm.activeRoute.value is AuthenticatedRoute.IncomeEntry)
        vm.updateIncomeDraftAmount("4500.50")
        vm.updateIncomeDraftPeriod(CyclePeriod.WEEKLY)
        assertEquals("4500.50", vm.incomeEntryDraft.value.amountText)
        assertEquals(CyclePeriod.WEEKLY, vm.incomeEntryDraft.value.period)

        vm.invalidateSession()
        collectJob.cancel()
    }

    @Test
    fun hAuditLateCallbackOwnershipAndInflightEdits() = runTest {
        val uid = "alice_a02"
        val ds = AuditInvoiceDataSource()
        val fixedNow = 1_736_300_000_000L
        val vm = FawateeriViewModel(makeRepo(ds, uid), uid, clockMs = { fixedNow })
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        ds.commitGate = gate

        vm.openNewInvoiceEditor()
        val draftA = requireNotNull(vm.invoiceEditorDraft.value)
        val lineA = InvoiceLineItem("فاتورة أ", 50.0, InvoiceCategory.GROCERIES.wireValue, 1, 50.0, 0, 5_000L, 5_000L)

        var routeANavigated = false
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "فاتورة أ",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(lineA),
            invoiceDateMs = fixedNow,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
            editBase = null,
            routeOwnerId = draftA.editorRouteId,
            submittedDraftVersion = draftA.draftVersion,
            onComplete = { routeANavigated = true },
        )
        advanceUntilIdle()
        assertTrue("Save A is in-flight", vm.isSaving.value)

        // User navigates Back while Save A is in-flight and switches to Analytics
        vm.navigateBackFromInvoiceEditor()
        vm.selectMainTab(MainTab.ANALYTICS)
        assertEquals(AuthenticatedRoute.Main(MainTab.ANALYTICS), vm.activeRoute.value)

        // Save A completes late -> MUST NOT invoke navigation callback of old editor route!
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("Delayed completion of editor A must NOT navigate while user is on Analytics", routeANavigated)
        assertEquals(AuthenticatedRoute.Main(MainTab.ANALYTICS), vm.activeRoute.value)
        assertEquals(1, ds.commitCount.get())

        vm.invalidateSession()
        collectJob.cancel()
    }

    @Test
    fun hAuditImmutableCreateReplayAfterBack() = runTest {
        val uid = "alice_a03"
        val ds = AuditInvoiceDataSource()
        val fixedNow = 1_736_400_000_000L
        val vm = FawateeriViewModel(makeRepo(ds, uid), uid, clockMs = { fixedNow })
        val collectJob = launch { vm.uiState.collect {} }
        advanceUntilIdle()

        vm.openNewInvoiceEditor()
        val line = InvoiceLineItem("قهوة", 30.0, InvoiceCategory.GROCERIES.wireValue, 1, 30.0, 0, 3_000L, 3_000L)

        // Commit applied on server, then ambiguous timeout thrown
        ds.failCommitAfterApply = RuntimeException("timeout")
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "قهوة",
            amount = 30.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "أول طلب",
            lineItems = listOf(line),
            invoiceDateMs = fixedNow,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
        )
        advanceUntilIdle()
        assertEquals(1, ds.parents[uid]?.size)
        val savedId = ds.parents[uid]!!.keys.single()

        // Navigate Back & reopen -> retained draft & pending ID intact
        vm.navigateBackFromInvoiceEditor()
        vm.openNewInvoiceEditor()

        // Attempt to save modified payload (same total 30.0, different notes) under pending ID -> MUST conflict!
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "قهوة",
            amount = 30.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "طلب معدّل",
            lineItems = listOf(line),
            invoiceDateMs = fixedNow,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
        )
        advanceUntilIdle()

        val conflict = vm.pendingCreateConflictState.value
        assertNotNull("Server mismatch must surface explicit conflict state", conflict)
        assertEquals(savedId, conflict!!.confirmedExistingInvoiceId)
        assertEquals("Zero duplicate invoices created", 1, ds.parents[uid]?.size)

        // Back does NOT silently clear confirmed conflict; explicit resolve clears it safely
        vm.navigateBackFromInvoiceEditor()
        assertNotNull("Confirmed conflict must persist across Back until explicitly resolved", vm.pendingCreateConflictState.value)

        assertTrue(vm.resolvePendingCreateConflictAsNewInvoice())
        assertNull(vm.pendingCreateConflictState.value)

        vm.invalidateSession()
        collectJob.cancel()
    }

    @Test
    fun hAuditMoneyExactPresentation() {
        // Exact negative fractional, cents, whole omission, large bounds, and Long.MIN_VALUE safety
        assertEquals("-0.40", FawateeriFormatters.formatExactMinor(-40L))
        assertEquals("-0.01", FawateeriFormatters.formatExactMinor(-1L))
        assertEquals("0.01", FawateeriFormatters.formatExactMinor(1L))
        assertEquals("10.49", FawateeriFormatters.formatExactMinor(1_049L))
        assertEquals("10.50", FawateeriFormatters.formatExactMinor(1_050L))
        assertEquals("15,000", FawateeriFormatters.formatExactMinor(1_500_000L))
        assertEquals("-1,500", FawateeriFormatters.formatExactMinor(-150_000L))
        assertEquals("100,000,000", FawateeriFormatters.formatExactMinor(10_000_000_000L))
        assertEquals("0", FawateeriFormatters.formatExactMinor(0L))
        assertEquals("-92,233,720,368,547,758.08", FawateeriFormatters.formatExactMinor(Long.MIN_VALUE))
        assertEquals("92,233,720,368,547,758.07", FawateeriFormatters.formatExactMinor(Long.MAX_VALUE))

        // Thread-safety under concurrent formatting
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..200).map { i ->
                Callable {
                    val minor = if (i % 2 == 0) i * 100L + 5L else -(i * 100L + 40L)
                    FawateeriFormatters.formatExactMinor(minor)
                }
            }
            val results = pool.invokeAll(tasks).map { it.get() }
            assertEquals(200, results.size)
            assertTrue(results.all { it.isNotBlank() && !it.contains("NaN") })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun hAuditLegacyDeleteCas() = runTest {
        val uid = "alice_a08"
        val ds = AuditInvoiceDataSource()
        ds.seedLegacyV1(uid, "legacy_1", "فاتورة 1", 50.0)
        ds.seedLegacyV1(uid, "legacy_2", "فاتورة 2", 80.0)
        ds.emitParents(uid)

        val repo = makeRepo(ds, uid)
        val decoded1 = (InvoiceV2Codec.decodeParentDocument("legacy_1", ds.parents[uid]!!["legacy_1"]!!, uid) as InvoiceV2Codec.DecodedParent.LegacyV1).invoice
        val decoded2 = (InvoiceV2Codec.decodeParentDocument("legacy_2", ds.parents[uid]!!["legacy_2"]!!, uid) as InvoiceV2Codec.DecodedParent.LegacyV1).invoice

        // 1. Concurrent modification before legacy delete -> CAS rejects and preserves doc
        ds.onBeforeLegacyDelete = { id ->
            if (id == "legacy_1") {
                ds.seedLegacyV1(uid, "legacy_1", "فاتورة 1 معدلة", 95.0)
            }
        }
        val staleRes = repo.deleteInvoice(uid, "legacy_1", editBase = decoded1.toEditBase())
        assertTrue(staleRes.isFailure)
        assertTrue(staleRes.exceptionOrNull() is InvoiceConflictException)
        assertNotNull("Modified legacy doc must NOT be deleted", ds.parents[uid]?.get("legacy_1"))

        // 2. Competing upgrade to V2 inside CAS transaction before legacy delete -> CAS rejects physical delete
        val decoded1AfterStep1 = (InvoiceV2Codec.decodeParentDocument("legacy_1", ds.parents[uid]!!["legacy_1"]!!, uid) as InvoiceV2Codec.DecodedParent.LegacyV1).invoice
        ds.onBeforeLegacyDelete = { id ->
            if (id == "legacy_1") {
                ds.seedV2Invoice(uid, "legacy_1", rev = 1, rowCount = 1)
            }
        }
        val upgradedConflict = repo.deleteInvoice(uid, "legacy_1", editBase = decoded1AfterStep1.toEditBase())
        assertTrue(upgradedConflict.isFailure)
        assertTrue(upgradedConflict.exceptionOrNull() is InvoiceConflictException)
        assertEquals(2L, ds.parents[uid]?.get("legacy_1")?.get("schemaVersion"))
        ds.onBeforeLegacyDelete = null

        // 3. Unmodified legacy doc deletes cleanly via CAS
        val okRes = repo.deleteInvoice(uid, "legacy_2", editBase = decoded2.toEditBase())
        assertTrue(okRes.isSuccess)
        assertNull(ds.parents[uid]?.get("legacy_2"))
        assertEquals(3, ds.legacyDeleteCasCount.get())
    }

    @Test
    fun hAuditCalendarRollover() = runTest {
        val tz = TimeZone.getTimeZone("Europe/Istanbul")
        fun localMs(year: Int, monthZero: Int, day: Int, hour: Int, min: Int): Long =
            Calendar.getInstance(tz).apply {
                set(year, monthZero, day, hour, min, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        val mar10Morning = localMs(2026, Calendar.MARCH, 10, 9, 0)
        val mar10BeforeMidnight = localMs(2026, Calendar.MARCH, 10, 23, 59)
        val mar11AfterMidnight = localMs(2026, Calendar.MARCH, 11, 0, 1)
        val futureDate = localMs(2026, Calendar.MARCH, 15, 12, 0)

        val incomes = listOf(
            IncomeRecord("inc_cur", "u", 5000.0, "MONTHLY", "مارس", "1 مارس", recordedAtMs = localMs(2026, Calendar.MARCH, 1, 8, 0)),
            IncomeRecord("inc_future", "u", 9999.0, "MONTHLY", "مستقبلي", "15 مارس", recordedAtMs = futureDate),
        )
        val invoices = listOf(
            Invoice(id = "inv_today", title = "اليوم", amount = 100.0, amountMinor = 10_000L, invoiceDateMs = mar10Morning, currencyCode = "TRY"),
            Invoice(id = "inv_exact_now", title = "الآن", amount = 50.0, amountMinor = 5_000L, invoiceDateMs = mar10BeforeMidnight, currencyCode = "TRY"),
            Invoice(id = "inv_future", title = "مستقبلي", amount = 700.0, amountMinor = 70_000L, invoiceDateMs = futureDate, currencyCode = "TRY"),
        )

        // Before midnight: exact-now is inclusive (100 + 50 = 150), future invoice & future income excluded!
        val beforeMid = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = mar10BeforeMidnight,
            timeZone = tz,
        )
        assertEquals(500_000L, beforeMid.cycleIncomeMinor)
        assertEquals(15_000L, beforeMid.todayExpensesMinor)
        assertEquals(15_000L, beforeMid.cycleExpensesMinor)

        // After midnight rollover: todayExpenses resets to 0 while month/cycle retains 150 (future still excluded)
        val afterMid = DashboardProjection.project(
            invoices = invoices,
            incomes = incomes,
            period = CyclePeriod.MONTHLY,
            query = "",
            sortOrder = InvoiceSortOrder.NEWEST,
            nowMs = mar11AfterMidnight,
            timeZone = tz,
        )
        assertEquals(0L, afterMid.todayExpensesMinor)
        assertEquals(15_000L, afterMid.cycleExpensesMinor)

        // ViewModel refreshTimeBoundary updates clock projection with ZERO extra Firestore child queries
        val ds = AuditInvoiceDataSource()
        ds.seedV2Invoice("u", "inv_v2_time", rev = 1, rowCount = 1, baseMinor = 10_000L, dateMs = mar10Morning)
        ds.emitParents("u")
        val repo = makeRepo(ds, "u", incomes = incomes.take(1))
        var clock = mar10BeforeMidnight
        val vm = FawateeriViewModel(repo, "u", clockMs = { clock }, timeZoneProvider = { tz })
        val states = mutableListOf<FawateeriUiState>()
        val job = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()
        assertEquals(10_000L, (states.last() as FawateeriUiState.Success).data.todayExpensesMinor)

        repo.resetMetrics()
        clock = mar11AfterMidnight
        vm.refreshTimeBoundary()
        advanceUntilIdle()
        assertEquals(0L, (states.last() as FawateeriUiState.Success).data.todayExpensesMinor)
        assertEquals("Calendar rollover refresh must issue 0 Firestore child queries", 0L, repo.metricsSnapshot().childQueriesIssued)

        vm.invalidateSession()
        job.cancel()
    }

    @Test
    fun hAuditTransientRecovery() = runTest {
        val uid = "alice_a11"
        val ds = AuditInvoiceDataSource()
        ds.seedV2Invoice(uid, "inv_rec", rev = 1, rowCount = 1, baseMinor = 2_500L)
        ds.emitParents(uid)

        val repo = makeRepo(ds, uid)
        val vm = FawateeriViewModel(repo, uid)
        val states = mutableListOf<FawateeriUiState>()
        val job = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()

        val initial = states.last() as FawateeriUiState.Success
        assertFalse(initial.isStaleUpdating)
        assertEquals(2_500L, initial.data.allInvoices.single().amountMinor)

        // Update rev 1 -> 2, inject ONE transient child-read failure -> preserves last verified data as stale, then recovers cleanly
        ds.childReadFailureOnce = "inv_rec" to RuntimeException("UNAVAILABLE: transient network drop")
        ds.seedV2Invoice(uid, "inv_rec", rev = 2, rowCount = 1, baseMinor = 4_000L)
        ds.emitParents(uid)
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()
        val recovered = states.last() as FawateeriUiState.Success
        assertFalse(recovered.isStaleUpdating)
        assertEquals(4_000L, recovered.data.allInvoices.single().amountMinor)

        vm.invalidateSession()
        job.cancel()
    }

    @Test
    fun hAuditActualSessionLifecycle() = runTest {
        val alice = AuthIdentity("alice", "alice@example.com")
        val bob = AuthIdentity("bob", "bob@example.com")
        val identityEvents = flowOf(alice, alice, null, alice, bob, null, bob)
        val emissions = authSessionEpochFlow(
            authIdentityFlow = identityEvents,
            initialIdentity = null,
            initialEpoch = 0L,
        ).toList()

        assertNull(emissions[0].identity)
        assertEquals(0L, emissions[0].epoch)
        assertEquals("alice", emissions[1].identity?.uid)
        assertEquals(1L, emissions[1].epoch)
        assertEquals(1L, emissions[2].epoch)
        assertNull(emissions[3].identity)
        assertEquals(2L, emissions[3].epoch)
        assertEquals("alice", emissions[4].identity?.uid)
        assertEquals(3L, emissions[4].epoch)
        assertEquals("alice_3", emissions[4].sessionKey)
        assertEquals("bob", emissions[5].identity?.uid)
        assertEquals(4L, emissions[5].epoch)
        assertEquals("bob", emissions[7].identity?.uid)
        assertEquals(6L, emissions[7].epoch)
    }

    @Test
    fun hAuditPrivacyLogsAndBackup() {
        val syntheticErr = RuntimeException("Permission denied for alice.private@example.com uid=secretUid999 amount=99999")
        val payload = buildRedactedFirestoreErrorPayload(
            exception = syntheticErr,
            operationType = OperationType.WRITE,
            path = "users/secretUid999/invoices/inv_private_42/lineItems/0",
        )
        assertFalse("Redacted log must NOT contain raw UID", payload.contains("secretUid999"))
        assertFalse("Redacted log must NOT contain email", payload.contains("alice.private@example.com"))
        assertFalse("Redacted log must NOT contain invoiceId", payload.contains("inv_private_42"))
        assertFalse("Redacted log must NOT contain raw exception message", payload.contains("99999"))
        assertTrue(payload.contains("users/<redacted>/invoices/<redacted>/lineItems/<redacted>"))
        assertTrue(payload.contains("\"operationType\":\"write\""))

        val rootDir = locateProjectRoot()
        val manifest = File(rootDir, "app/src/main/AndroidManifest.xml").readText()
        assertTrue("Manifest must set android:allowBackup=\"false\"", manifest.contains("android:allowBackup=\"false\""))

        val backupRules = File(rootDir, "app/src/main/res/xml/backup_rules.xml").readText()
        assertTrue(backupRules.contains("fawateeri_receipts"))
        assertTrue(backupRules.contains("domain=\"database\""))
        assertTrue(backupRules.contains("domain=\"sharedpref\""))

        val extractionRules = File(rootDir, "app/src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(extractionRules.contains("<cloud-backup"))
        assertTrue(extractionRules.contains("<device-transfer>"))
        assertTrue(extractionRules.contains("fawateeri_receipts"))
    }

    @Test
    fun hAuditRuleCodecParity() {
        assertFalse(InvoiceV2Codec.isValidCustomCurrencyString("SAR\u202E"))
        assertFalse(InvoiceV2Codec.isValidCustomCurrencyString("\u200FUSD"))
        assertFalse(InvoiceV2Codec.isValidCustomCurrencyString("\uFEFFEUR"))
        assertFalse(InvoiceV2Codec.isValidCustomCurrencyString("A\uD800B"))
        assertTrue(InvoiceV2Codec.isValidCustomCurrencyString("ر.س"))
        assertTrue(InvoiceV2Codec.isValidCustomCurrencyString("GBP"))

        val uid = "alice_parity"
        val badWrite = runCatching {
            InvoiceV2Codec.encodeV2ActiveParent(
                userId = uid,
                revision = 1,
                itemCount = 1,
                invoiceDateMs = 1_736_000_000_000L,
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = null,
                hasReceiptPhoto = true,
                receiptPhotoUri = "https://attacker.example/track.png",
                notes = null,
            )
        }
        assertTrue("Network URI must be rejected on V2 write", badWrite.isFailure)

        val rootDir = locateProjectRoot()
        val rulesBytes = File(rootDir, "firestore.rules").readBytes()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(rulesBytes).joinToString("") { "%02x".format(it) }
        assertEquals("467ea08d061f5ea401a39d0aa112122dd810af338347459c320271b89166c33e", sha256)
    }

    @Test
    fun hAuditLargeHistoryMetrics() = runTest {
        for (invoiceCount in listOf(100, 1000)) {
            val uid = "bench_$invoiceCount"
            val ds = AuditInvoiceDataSource()
            val baseDate = 1_736_000_000_000L
            for (i in 0 until invoiceCount) {
                ds.seedV2Invoice(uid, "inv_$i", rev = 1, rowCount = 6, baseMinor = 500L, dateMs = baseDate - i * 60_000L)
            }
            ds.emitParents(uid)
            val repo = makeRepo(ds, uid)
            val vm = FawateeriViewModel(repo, uid, clockMs = { baseDate + 60_000L })
            val states = mutableListOf<FawateeriUiState>()
            val job = launch { vm.uiState.collect { states.add(it) } }

            val t0 = System.nanoTime()
            advanceUntilIdle()
            val coldMs = (System.nanoTime() - t0) / 1_000_000L
            val coldMetrics = repo.metricsSnapshot()
            val coldState = states.last() as FawateeriUiState.Success

            assertEquals("Full history retained without truncation", invoiceCount, coldState.data.allInvoices.size)
            assertEquals("Cold hydration issues exactly 1 child query per invoice", invoiceCount.toLong(), coldMetrics.childQueriesIssued)
            assertTrue("Concurrency strictly bounded <= 4 (peak=${coldMetrics.peakConcurrentChildQueries})", coldMetrics.peakConcurrentChildQueries <= 4)

            repo.resetMetrics()
            ds.emitParents(uid)
            advanceUntilIdle()
            val warmMetrics = repo.metricsSnapshot()
            assertEquals(0L, warmMetrics.childQueriesIssued)
            assertEquals(invoiceCount.toLong(), warmMetrics.cacheHits)

            repo.resetMetrics()
            ds.seedV2Invoice(uid, "inv_0", rev = 2, rowCount = 6, baseMinor = 750L, dateMs = baseDate)
            ds.emitParents(uid)
            advanceUntilIdle()
            val singleDeltaMetrics = repo.metricsSnapshot()
            assertEquals("Single changed invoice triggers exactly 1 child query", 1L, singleDeltaMetrics.childQueriesIssued)
            assertEquals((invoiceCount - 1).toLong(), singleDeltaMetrics.cacheHits)

            repo.resetMetrics()
            vm.onSearchQueryChanged("منتج_inv_0")
            vm.onSortOrderChanged(InvoiceSortOrder.HIGHEST_AMOUNT)
            vm.onSearchQueryChanged("")
            advanceUntilIdle()
            assertEquals(0L, repo.metricsSnapshot().childQueriesIssued)

            println(
                "A15_BENCHMARK invoices=$invoiceCount rows=${invoiceCount * 6} " +
                    "coldMs=$coldMs coldQueries=${coldMetrics.childQueriesIssued} " +
                    "peakConcurrency=${coldMetrics.peakConcurrentChildQueries} " +
                    "warmQueries=${warmMetrics.childQueriesIssued} " +
                    "singleDeltaQueries=${singleDeltaMetrics.childQueriesIssued}"
            )

            vm.invalidateSession()
            job.cancel()
        }
    }

    private fun locateProjectRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(dir, "firestore.rules").exists()) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }
}
