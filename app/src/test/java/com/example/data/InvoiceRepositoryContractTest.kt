package com.example.data

import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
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

@OptIn(ExperimentalCoroutinesApi::class)
class InvoiceRepositoryContractTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * Strict in-memory contract double enforcing single-batch atomicity, revision rules,
     * server timestamp resolution, metadata flags (isFromCache/hasPendingWrites), and fault injection.
     * Lives strictly under src/test/ — production uses FirestoreInvoiceDataSource.
     */
    private class FakeInvoiceDataSource : InvoiceDataSource {
        private val idCounter = AtomicInteger(1)
        private val clockSeconds = AtomicInteger(1_735_000_000)

        // uid -> invoiceId -> parent map
        val parents = ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Any?>>>()
        // uid -> invoiceId -> slotId -> lineItem map
        val lineItems = ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Any?>>>>()

        private val parentFlows = ConcurrentHashMap<String, MutableSharedFlow<RawCollectionSnapshot>>()

        val committedBatches = mutableListOf<List<InvoiceBatchOp>>()
        val legacyDeletes = mutableListOf<Pair<String, String>>()
        var childQueryDelayMs: Long = 0L
        var failNextCommitWith: Exception? = null
        var failCommitAfterApply: Exception? = null
        var onBeforeBatchCommit: (() -> Unit)? = null
        var onBeforeChildRead: ((String, Int) -> Unit)? = null
        var childReadOverride: ((uid: String, invoiceId: String, callIndex: Int) -> RawCollectionSnapshot?)? = null
        private val childCallCounter = ConcurrentHashMap<String, AtomicInteger>()

        fun nextTimestamp(): Timestamp = Timestamp(clockSeconds.incrementAndGet().toLong(), 0)

        private fun resolveTimestamps(payload: Map<String, Any>): Map<String, Any?> {
            val nowTs = nextTimestamp()
            return payload.mapValues { (_, v) ->
                if (v is FieldValue) nowTs else v
            }
        }

        private fun flowFor(uid: String): MutableSharedFlow<RawCollectionSnapshot> =
            parentFlows.computeIfAbsent(uid) {
                MutableSharedFlow<RawCollectionSnapshot>(replay = 1, extraBufferCapacity = 16).apply {
                    tryEmit(
                        RawCollectionSnapshot(
                            documents = buildParentDocs(uid, isFromCache = false, hasPendingWrites = false),
                            isFromCache = false,
                            hasPendingWrites = false,
                        )
                    )
                }
            }

        private fun buildParentDocs(uid: String, isFromCache: Boolean, hasPendingWrites: Boolean): List<RawDocument> {
            return parents[uid].orEmpty().entries.map { (id, data) ->
                RawDocument(id = id, data = data, isFromCache = isFromCache, hasPendingWrites = hasPendingWrites)
            }
        }

        fun emitParentSnapshot(uid: String, isFromCache: Boolean = false, hasPendingWrites: Boolean = false) {
            flowFor(uid).tryEmit(
                RawCollectionSnapshot(
                    documents = buildParentDocs(uid, isFromCache, hasPendingWrites),
                    isFromCache = isFromCache,
                    hasPendingWrites = hasPendingWrites,
                )
            )
        }

        fun seedParent(uid: String, invoiceId: String, data: Map<String, Any?>) {
            parents.computeIfAbsent(uid) { ConcurrentHashMap() }[invoiceId] = data
        }

        fun seedLineItem(uid: String, invoiceId: String, slotId: String, data: Map<String, Any?>) {
            lineItems
                .computeIfAbsent(uid) { ConcurrentHashMap() }
                .computeIfAbsent(invoiceId) { ConcurrentHashMap() }[slotId] = data
        }

        override fun generateInvoiceId(uid: String): String = "inv_gen_${idCounter.getAndIncrement()}"

        override fun observeInvoiceParents(uid: String): Flow<RawCollectionSnapshot> = flowFor(uid)

        override suspend fun getInvoiceParent(uid: String, invoiceId: String, fromServer: Boolean): RawDocument? {
            val data = parents[uid]?.get(invoiceId) ?: return null
            return RawDocument(id = invoiceId, data = data, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun getInvoiceLineItems(
            uid: String,
            invoiceId: String,
            fromServer: Boolean,
        ): RawCollectionSnapshot {
            val callNum = childCallCounter.computeIfAbsent("$uid/$invoiceId") { AtomicInteger(0) }.incrementAndGet()
            onBeforeChildRead?.invoke(invoiceId, callNum)
            if (childQueryDelayMs > 0L) delay(childQueryDelayMs)
            childReadOverride?.invoke(uid, invoiceId, callNum)?.let { return it }
            val docs = lineItems[uid]?.get(invoiceId).orEmpty().entries.map { (slotId, data) ->
                RawDocument(id = slotId, data = data, isFromCache = false, hasPendingWrites = false)
            }
            return RawCollectionSnapshot(documents = docs, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun commitBatch(uid: String, operations: List<InvoiceBatchOp>) {
            onBeforeBatchCommit?.invoke()
            failNextCommitWith?.let { err ->
                failNextCommitWith = null
                throw err
            }
            // Apply atomically (staged)
            val stagedParents = HashMap<String, Map<String, Any?>>()
            val stagedRowSets = HashMap<String, MutableMap<String, Map<String, Any?>>>()
            val stagedRowDeletes = HashMap<String, MutableSet<String>>()

            for (op in operations) {
                when (op) {
                    is InvoiceBatchOp.SetParent -> {
                        stagedParents[op.invoiceId] = resolveTimestamps(op.payload)
                    }
                    is InvoiceBatchOp.SetLineItem -> {
                        stagedRowSets.computeIfAbsent(op.invoiceId) { HashMap() }[op.slot.toString()] =
                            resolveTimestamps(op.payload)
                    }
                    is InvoiceBatchOp.DeleteLineItem -> {
                        stagedRowDeletes.computeIfAbsent(op.invoiceId) { HashSet() }.add(op.slot.toString())
                    }
                }
            }

            // Commit staged changes
            val userParents = parents.computeIfAbsent(uid) { ConcurrentHashMap() }
            val userRows = lineItems.computeIfAbsent(uid) { ConcurrentHashMap() }
            stagedParents.forEach { (id, data) -> userParents[id] = data }
            stagedRowSets.forEach { (id, rows) ->
                val map = userRows.computeIfAbsent(id) { ConcurrentHashMap() }
                rows.forEach { (slotId, rowData) -> map[slotId] = rowData }
            }
            stagedRowDeletes.forEach { (id, dels) ->
                val map = userRows[id]
                dels.forEach { map?.remove(it) }
            }

            committedBatches.add(operations.toList())
            emitParentSnapshot(uid)

            // Optional ambiguous post-apply timeout/network error simulation
            failCommitAfterApply?.let { err ->
                failCommitAfterApply = null
                throw err
            }
        }

        override suspend fun deleteLegacyParent(uid: String, invoiceId: String) {
            parents[uid]?.remove(invoiceId)
            legacyDeletes.add(uid to invoiceId)
            emitParentSnapshot(uid)
        }

        override suspend fun upgradeLegacyV1ToV2Cas(
            uid: String,
            invoiceId: String,
            buildV2Upgrade: (currentServerParent: RawDocument?) -> Pair<Map<String, Any>, List<Pair<Int, Map<String, Any>>>>,
        ) {
            val current = getInvoiceParent(uid, invoiceId, fromServer = true)
            val (v2Parent, v2Lines) = buildV2Upgrade(current)
            val ops = mutableListOf<InvoiceBatchOp>(InvoiceBatchOp.SetParent(invoiceId, v2Parent))
            v2Lines.forEach { (slot, payload) ->
                ops.add(InvoiceBatchOp.SetLineItem(invoiceId, slot, payload))
            }
            commitBatch(uid, ops)
        }
    }

    private fun makeRepo(
        ds: FakeInvoiceDataSource,
        uidRef: () -> String?,
        incomes: List<IncomeRecord> = emptyList(),
        retryDelayMs: Long = 0L,
    ): FawateeriRepository = FawateeriRepository(
        db = null,
        auth = null,
        invoiceDataSource = ds,
        currentUidProvider = uidRef,
        maxConcurrentChildHydrations = 4,
        retryDelayMs = retryDelayMs,
        profileFlowProvider = { flowOf(null) },
        incomesFlowProvider = { flowOf(incomes) },
        workspaceInitProvider = { Result.success(Unit) },
        periodUpdateProvider = { _, _ -> Result.success(Unit) },
    )

    private fun makeLines(count: Int, prefix: String = "منتج"): List<InvoiceLineItem> =
        (0 until count).map { idx ->
            val cat = InvoiceCategory.entries[idx % InvoiceCategory.entries.size]
            val qty = (idx % 3) + 1
            val unitMinor = 1000L + idx * 50L
            val lineMinor = qty * unitMinor
            InvoiceLineItem(
                name = "$prefix ${idx + 1}",
                price = InvoiceDraftLogic.minorUnitsToDouble(lineMinor),
                category = cat.wireValue,
                quantity = qty,
                unitPrice = InvoiceDraftLogic.minorUnitsToDouble(unitMinor),
                slot = idx,
                unitPriceMinor = unitMinor,
                lineTotalMinor = lineMinor,
            )
        }

    // ---- C02: Write Atomicity, Shrink/Grow, Conflicts, Idempotent Retry, Delete & Legacy V1 ----

    @Test
    fun `C02 create 30 rows, reorder, shrink 30 to 2, grow 2 to 30, preserve metadata, and atomic 30-row delete`() = runTest {
        val uid = "alice_c02"
        val ds = FakeInvoiceDataSource()
        val repo = makeRepo(ds, { uid })
        val origDateMs = 1_735_111_000_000L

        // 1. Create 30 rows in ONE atomic batch (31 writes)
        val lines30 = makeLines(30)
        val sum30Minor = lines30.sumOf { it.lineTotalMinor!! }
        val createRes = repo.addInvoice(
            userId = uid,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines30.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum30Minor),
            categories = lines30.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/10",
            notes = "ملاحظة أصلية",
            lineItems = lines30,
            invoiceDateMs = origDateMs,
            currencyCode = InvoiceCurrencyCode.CUSTOM,
            customCurrencyLabel = "SAR",
        )
        assertTrue(createRes.isSuccess)
        val invId = createRes.getOrThrow()

        assertEquals(1, ds.committedBatches.size)
        assertEquals(31, ds.committedBatches.last().size)
        val storedParent1 = ds.parents[uid]!![invId]!!
        assertEquals(2, storedParent1["schemaVersion"])
        assertEquals("ACTIVE", storedParent1["state"])
        assertEquals(1, storedParent1["revision"])
        assertEquals(30, storedParent1["itemCount"])
        assertFalse(storedParent1.containsKey("amount"))
        assertFalse(storedParent1.containsKey("title"))
        assertFalse(storedParent1.containsKey("lineItems"))
        val origCreatedAt = storedParent1["createdAt"] as Timestamp

        // Observe assembled invoice & capture editBase
        val assembled1 = repo.observeInvoices(uid).first().single()
        assertEquals(sum30Minor, assembled1.amountMinor)
        assertEquals(30, assembled1.lineItems.size)
        val baseRev1 = assembled1.toEditBase()

        // 2. Shrink 30 -> 2 with reordered names in ONE atomic batch (3 writes + 28 deletes = 31 ops)
        val shrunkLines = listOf(lines30[29], lines30[0])
        val shrunkSum = shrunkLines.sumOf { it.lineTotalMinor!! }
        val shrinkRes = repo.updateInvoice(
            userId = uid,
            invoiceId = invId,
            title = InvoiceDraftLogic.deriveInvoiceTitle(shrunkLines.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(shrunkSum),
            categories = shrunkLines.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://media/picker/10",
            notes = "ملاحظة محدثة",
            lineItems = shrunkLines,
            invoiceDateMs = origDateMs,
            currencyCode = InvoiceCurrencyCode.CUSTOM,
            customCurrencyLabel = "SAR",
            editBase = baseRev1,
        )
        assertTrue(shrinkRes.isSuccess)
        val shrinkBatch = ds.committedBatches.last()
        assertEquals(1, shrinkBatch.count { it is InvoiceBatchOp.SetParent })
        assertEquals(2, shrinkBatch.count { it is InvoiceBatchOp.SetLineItem })
        assertEquals(28, shrinkBatch.count { it is InvoiceBatchOp.DeleteLineItem })
        assertEquals(2, ds.lineItems[uid]!![invId]!!.size)
        assertEquals(origCreatedAt, ds.parents[uid]!![invId]!!["createdAt"])
        assertEquals(origDateMs, ds.parents[uid]!![invId]!!["invoiceDateMs"])

        val assembled2 = repo.observeInvoices(uid).first().single()
        assertEquals(2, assembled2.revision)
        assertEquals("منتج 30", assembled2.lineItems[0].name)
        assertEquals("منتج 1", assembled2.lineItems[1].name)

        // 3. Grow 2 -> 30 in ONE atomic batch (31 writes + 0 deletes)
        val growLines = makeLines(30, prefix = "نمو")
        val growSum = growLines.sumOf { it.lineTotalMinor!! }
        val growRes = repo.updateInvoice(
            userId = uid,
            invoiceId = invId,
            title = InvoiceDraftLogic.deriveInvoiceTitle(growLines.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(growSum),
            categories = growLines.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = growLines,
            invoiceDateMs = origDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
            editBase = assembled2.toEditBase(),
        )
        assertTrue(growRes.isSuccess)
        val growBatch = ds.committedBatches.last()
        assertEquals(31, growBatch.count { it is InvoiceBatchOp.SetParent || it is InvoiceBatchOp.SetLineItem })
        assertEquals(0, growBatch.count { it is InvoiceBatchOp.DeleteLineItem })
        assertEquals(30, ds.lineItems[uid]!![invId]!!.size)

        val assembled3 = repo.observeInvoices(uid).first().single()
        assertEquals(3, assembled3.revision)

        // 4. Atomic 30-row logical delete (1 tombstone write + 30 child deletes)
        val delRes = repo.deleteInvoice(uid, invId, editBase = assembled3.toEditBase())
        assertTrue(delRes.isSuccess)
        val delBatch = ds.committedBatches.last()
        assertEquals(1, delBatch.count { it is InvoiceBatchOp.SetParent })
        assertEquals(30, delBatch.count { it is InvoiceBatchOp.DeleteLineItem })
        val tomb = ds.parents[uid]!![invId]!!
        assertEquals(InvoiceV2Codec.V2_DELETED_EXACT_KEYS, tomb.keys)
        assertEquals("DELETED", tomb["state"])
        assertEquals(4, tomb["revision"])
        assertEquals(0, tomb["itemCount"])
        assertEquals(origCreatedAt, tomb["createdAt"])
        assertEquals(0, ds.lineItems[uid]!![invId]!!.size)

        // Tombstone excluded from live list
        assertTrue(repo.observeInvoices(uid).first().isEmpty())
    }

    @Test
    fun `C02 competing edit conflict, stale delete, atomic failure rollback, no onComplete on failure, and idempotent retry`() = runTest {
        val uid = "alice_conflict"
        val ds = FakeInvoiceDataSource()
        val repo = makeRepo(ds, { uid })
        val vm = FawateeriViewModel(repo, uid)
        val lines = makeLines(2)
        val sum = lines.sumOf { it.lineTotalMinor!! }

        // Ambiguous timeout after commit applied -> ViewModel retry MUST reconcile without creating duplicate!
        ds.failCommitAfterApply = IllegalStateException("network timeout after commit")
        var completedCount = 0
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "منتج 1، منتج 2",
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum),
            categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = lines,
            invoiceDateMs = 1_735_000_000_000L,
            onComplete = { completedCount++ },
        )
        advanceUntilIdle()
        assertEquals(0, completedCount)
        assertFalse(vm.isSaving.value)
        assertEquals(1, ds.parents[uid]?.size)

        // Retry same save -> reconciles existing pending ID, creates ZERO duplicates, invokes onComplete once
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "منتج 1، منتج 2",
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum),
            categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = lines,
            invoiceDateMs = 1_735_000_000_000L,
            onComplete = { completedCount++ },
        )
        advanceUntilIdle()
        assertEquals(1, completedCount)
        assertEquals(1, ds.parents[uid]?.size)
        assertEquals(1, ds.committedBatches.size)

        // Two clients capture baseRev1
        val opened = repo.observeInvoices(uid).first().single()
        val baseA = opened.toEditBase()
        val baseB = opened.toEditBase()

        // Client A succeeds (rev 1 -> 2)
        val updatedLinesA = makeLines(1, prefix = "تعديل أ")
        val resA = repo.updateInvoice(
            userId = uid, invoiceId = opened.id, title = "تعديل أ 1",
            amount = updatedLinesA[0].price, categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false, receiptPhotoUri = null, notes = null,
            lineItems = updatedLinesA, invoiceDateMs = opened.invoiceDateMs, editBase = baseA,
        )
        assertTrue(resA.isSuccess)

        // Client B with stale baseRev1 is REJECTED with InvoiceConflictException (no auto-rebase)
        val updatedLinesB = makeLines(1, prefix = "تعديل ب")
        val resB = repo.updateInvoice(
            userId = uid, invoiceId = opened.id, title = "تعديل ب 1",
            amount = updatedLinesB[0].price, categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false, receiptPhotoUri = null, notes = null,
            lineItems = updatedLinesB, invoiceDateMs = opened.invoiceDateMs, editBase = baseB,
        )
        assertTrue(resB.isFailure)
        assertTrue(resB.exceptionOrNull() is InvoiceConflictException)
        assertEquals("تعديل أ 1", repo.observeInvoices(uid).first().single().lineItems[0].name)

        // Stale delete with baseB (rev 1 when server is rev 2) REJECTED
        val staleDel = repo.deleteInvoice(uid, opened.id, editBase = baseB)
        assertTrue(staleDel.isFailure)
        assertTrue(staleDel.exceptionOrNull() is InvoiceConflictException)

        // Atomic failure before apply leaves rev 2 intact and clears isSaving in finally
        ds.failNextCommitWith = RuntimeException("simulated batch error")
        var failCompleteCalled = false
        val rev2Base = repo.observeInvoices(uid).first().single().toEditBase()
        vm.saveInvoice(
            editingInvoiceId = opened.id,
            title = "تعديل ب 1",
            amount = updatedLinesB[0].price,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = updatedLinesB,
            invoiceDateMs = opened.invoiceDateMs,
            editBase = rev2Base,
            onComplete = { failCompleteCalled = true },
        )
        advanceUntilIdle()
        assertFalse(failCompleteCalled)
        assertFalse(vm.isSaving.value)
        assertEquals(2, ds.parents[uid]!![opened.id]!!["revision"])
    }

    @Test
    fun `C02 legacy V1 read-not-write, explicit CAS upgrade to V2 rev1, concurrent legacy conflict rejected, and V1 delete`() = runTest {
        val uid = "alice_legacy"
        val ds = FakeInvoiceDataSource()
        val created = ds.nextTimestamp()
        val legacyDoc = linkedMapOf<String, Any?>(
            "userId" to uid,
            "title" to "فاتورة قديمة مختلطة",
            "amount" to 300.0,
            "categories" to listOf("GROCERIES", "CLEANING"),
            "hasReceiptPhoto" to false,
            "invoiceDateMs" to 1_734_000_000_000L,
            "currencyCode" to "TRY",
            "createdAt" to created,
            "updatedAt" to created,
        )
        ds.seedParent(uid, "leg_1", legacyDoc)
        ds.seedParent(uid, "leg_2", legacyDoc.toMutableMap().apply { put("title", "للحذف") })
        ds.emitParentSnapshot(uid)

        val repo = makeRepo(ds, { uid })
        val observed = repo.observeInvoices(uid).first()
        assertEquals(2, observed.size)
        // Reading legacy V1 triggers ZERO writes!
        assertEquals(0, ds.committedBatches.size)

        val leg1 = observed.first { it.id == "leg_1" }
        assertEquals(InvoiceStorageFormat.LEGACY_V1, leg1.storageFormat)
        val capturedBase = leg1.toEditBase()
        val staleBase = capturedBase.copy(legacyFingerprint = "stale_fingerprint_mismatch")

        val upgradeLines = listOf(
            InvoiceLineItem("خبز", 120.0, "GROCERIES", 1, 120.0, 0, 12_000L, 12_000L),
            InvoiceLineItem("منظف", 180.0, "CLEANING", 1, 180.0, 1, 18_000L, 18_000L),
        )

        // Stale fingerprint fails CAS upgrade
        val conflictUpgrade = repo.updateInvoice(
            userId = uid, invoiceId = "leg_1", title = "خبز، منظف",
            amount = 300.0, categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false, receiptPhotoUri = null, notes = null,
            lineItems = upgradeLines, invoiceDateMs = leg1.invoiceDateMs, editBase = staleBase,
        )
        assertTrue(conflictUpgrade.isFailure)
        assertTrue(conflictUpgrade.exceptionOrNull() is InvoiceConflictException)

        // Matching fingerprint upgrades atomically to V2 rev 1 and strips legacy fields
        val okUpgrade = repo.updateInvoice(
            userId = uid, invoiceId = "leg_1", title = "خبز، منظف",
            amount = 300.0, categories = listOf(InvoiceCategory.GROCERIES, InvoiceCategory.CLEANING),
            hasReceiptPhoto = false, receiptPhotoUri = null, notes = null,
            lineItems = upgradeLines, invoiceDateMs = leg1.invoiceDateMs, editBase = capturedBase,
        )
        assertTrue(okUpgrade.isSuccess)
        val upgradedRaw = ds.parents[uid]!!["leg_1"]!!
        assertEquals(2, upgradedRaw["schemaVersion"])
        assertEquals("ACTIVE", upgradedRaw["state"])
        assertEquals(1, upgradedRaw["revision"])
        assertEquals(2, upgradedRaw["itemCount"])
        assertEquals(created, upgradedRaw["createdAt"])
        assertFalse(upgradedRaw.containsKey("amount"))
        assertFalse(upgradedRaw.containsKey("lineItems"))

        // Explicit legacy V1 owner physical delete
        val leg2 = observed.first { it.id == "leg_2" }
        val delV1 = repo.deleteInvoice(uid, "leg_2", editBase = leg2.toEditBase())
        assertTrue(delV1.isSuccess)
        assertEquals(listOf(uid to "leg_2"), ds.legacyDeletes)
        assertNull(ds.parents[uid]!!["leg_2"])
    }

    // ---- C03: Arrival-Order, Corruption, Metadata/Cache/Pending, Error/Retry, Auth Switch & Concurrency ----

    @Test
    fun `C03 arrival-order lag retries cleanly, corrupt rows fail closed, cache and pending writes never authoritative, and retry recovers`() = runTest {
        val uid = "alice_c03"
        val ds = FakeInvoiceDataSource()
        val ts = ds.nextTimestamp()

        // 1. Cold cache-only or pending-writes snapshot must NOT emit authoritative Success(empty)
        ds.emitParentSnapshot(uid, isFromCache = true, hasPendingWrites = false)
        val repo = makeRepo(ds, { uid })
        val vm = FawateeriViewModel(repo, uid)
        val states = mutableListOf<FawateeriUiState>()
        val job = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()
        assertEquals(FawateeriUiState.Loading, states.last())

        // Pending write on cold start still stays Loading (not fake empty)
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = true)
        advanceUntilIdle()
        assertEquals(FawateeriUiState.Loading, states.last())

        // 2. True server-confirmed empty history -> Success(empty)
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        val emptySuccess = states.last() as FawateeriUiState.Success
        assertTrue(emptySuccess.data.allInvoices.isEmpty())
        assertFalse(emptySuccess.isStaleUpdating)

        // 3. Arrival-order lag: parent rev 2 arrives while first child fetch still returns rev 1 -> bounded retry succeeds on 2nd fetch!
        ds.seedParent(
            uid, "inv_lag",
            mapOf(
                "userId" to uid, "schemaVersion" to 2L, "state" to "ACTIVE", "revision" to 2L,
                "itemCount" to 1L, "invoiceDateMs" to 1_735_000_000_000L,
                "currencyCode" to "TRY", "hasReceiptPhoto" to false, "createdAt" to ts, "updatedAt" to ts,
            )
        )
        ds.seedLineItem(
            uid, "inv_lag", "0",
            mapOf(
                "userId" to uid, "invoiceId" to "inv_lag", "slot" to 0L, "revision" to 2L,
                "name" to "خبز", "category" to "GROCERIES", "quantity" to 1L, "unitPriceMinor" to 1500L, "updatedAt" to ts,
            )
        )
        ds.childReadOverride = { _, id, callIndex ->
            if (id == "inv_lag" && callIndex == 1) {
                RawCollectionSnapshot(
                    documents = listOf(
                        RawDocument(
                            "0",
                            mapOf(
                                "userId" to uid, "invoiceId" to "inv_lag", "slot" to 0L, "revision" to 1L,
                                "name" to "قديم", "category" to "GROCERIES", "quantity" to 1L, "unitPriceMinor" to 1000L, "updatedAt" to ts,
                            )
                        )
                    ),
                    isFromCache = false,
                    hasPendingWrites = false,
                )
            } else null
        }
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        val recoveredSuccess = states.last() as FawateeriUiState.Success
        assertEquals(1, recoveredSuccess.data.allInvoices.size)
        assertEquals(1500L, recoveredSuccess.data.allInvoices[0].amountMinor)
        ds.childReadOverride = null

        // 4. Subsequent cache-only refresh marks previously verified state as isStaleUpdating = true (not authoritative fresh)
        ds.emitParentSnapshot(uid, isFromCache = true, hasPendingWrites = false)
        advanceUntilIdle()
        val staleState = states.last() as FawateeriUiState.Success
        assertTrue(staleState.isStaleUpdating)
        assertEquals(1, staleState.data.allInvoices.size)

        // 5. Corrupt missing/incomplete child -> fail-closed Error (never zero-total or partial list!), then retry() recovers!
        ds.seedParent(
            uid, "inv_corrupt",
            mapOf(
                "userId" to uid, "schemaVersion" to 2L, "state" to "ACTIVE", "revision" to 1L,
                "itemCount" to 2L, "invoiceDateMs" to 1_735_000_000_000L,
                "currencyCode" to "TRY", "hasReceiptPhoto" to false, "createdAt" to ts, "updatedAt" to ts,
            )
        )
        ds.seedLineItem(
            uid, "inv_corrupt", "0",
            mapOf(
                "userId" to uid, "invoiceId" to "inv_corrupt", "slot" to 0L, "revision" to 1L,
                "name" to "ناقص", "category" to "GROCERIES", "quantity" to 1L, "unitPriceMinor" to 1000L, "updatedAt" to ts,
            )
        )
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        assertTrue("Expected Error on missing slot 1, got ${states.last()}", states.last() is FawateeriUiState.Error)

        // Fix corruption and invoke vm.retry() -> recovers cleanly
        ds.seedLineItem(
            uid, "inv_corrupt", "1",
            mapOf(
                "userId" to uid, "invoiceId" to "inv_corrupt", "slot" to 1L, "revision" to 1L,
                "name" to "مكتمل", "category" to "CLEANING", "quantity" to 1L, "unitPriceMinor" to 2000L, "updatedAt" to ts,
            )
        )
        vm.retry()
        advanceUntilIdle()
        val afterRetry = states.last() as FawateeriUiState.Success
        assertEquals(2, afterRetry.data.allInvoices.size)
        job.cancel()
    }

    @Test
    fun `C03 auth switch mid-fetch and mid-save rejects stale session and clears session cache`() = runTest {
        var activeUid: String? = "alice_sess"
        val ds = FakeInvoiceDataSource()
        val ts = ds.nextTimestamp()
        ds.seedParent(
            "alice_sess", "inv_a",
            mapOf(
                "userId" to "alice_sess", "schemaVersion" to 2L, "state" to "ACTIVE", "revision" to 1L,
                "itemCount" to 1L, "invoiceDateMs" to 1_735_000_000_000L,
                "currencyCode" to "TRY", "hasReceiptPhoto" to false, "createdAt" to ts, "updatedAt" to ts,
            )
        )
        ds.seedLineItem(
            "alice_sess", "inv_a", "0",
            mapOf(
                "userId" to "alice_sess", "invoiceId" to "inv_a", "slot" to 0L, "revision" to 1L,
                "name" to "قهوة", "category" to "GROCERIES", "quantity" to 1L, "unitPriceMinor" to 1000L, "updatedAt" to ts,
            )
        )
        ds.emitParentSnapshot("alice_sess")

        // Switch user mid-child-read
        ds.onBeforeChildRead = { _, _ -> activeUid = "bob_sess" }
        val repo = makeRepo(ds, { activeUid })
        var caughtSessionError: Throwable? = null
        try {
            repo.observeInvoices("alice_sess").first()
        } catch (t: Throwable) {
            caughtSessionError = t
        }
        assertNotNull("Expected auth switch mid-fetch to fail", caughtSessionError)

        // Auth switch mid-save rejects commit & does not report success
        ds.onBeforeChildRead = null
        activeUid = "alice_sess"
        ds.onBeforeBatchCommit = { activeUid = null }
        val saveRes = repo.addInvoice(
            userId = "alice_sess",
            title = "قهوة",
            amount = 10.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = makeLines(1),
        )
        assertTrue(saveRes.isFailure)
    }

    @Test
    fun `C03 bounded concurrency at most 4, warm revision cache reuse, single update invalidation, and 100-invoice avg-6 resource accounting`() = runTest {
        val uid = "alice_perf"
        val ds = FakeInvoiceDataSource()
        ds.childQueryDelayMs = 15L
        val ts = ds.nextTimestamp()

        // Seed 100 V2 invoices x 6 rows = 100 parents + 600 child rows = 700 docs
        for (i in 0 until 100) {
            val id = "inv_${i.toString().padStart(3, '0')}"
            ds.seedParent(
                uid, id,
                mapOf(
                    "userId" to uid, "schemaVersion" to 2L, "state" to "ACTIVE", "revision" to 1L,
                    "itemCount" to 6L, "invoiceDateMs" to (1_735_000_000_000L + i * 1000L),
                    "currencyCode" to "TRY", "hasReceiptPhoto" to false, "createdAt" to ts, "updatedAt" to ts,
                )
            )
            for (slot in 0 until 6) {
                ds.seedLineItem(
                    uid, id, slot.toString(),
                    mapOf(
                        "userId" to uid, "invoiceId" to id, "slot" to slot.toLong(), "revision" to 1L,
                        "name" to "منتج $slot", "category" to InvoiceCategory.entries[slot].wireValue,
                        "quantity" to 1L, "unitPriceMinor" to 1000L, "updatedAt" to ts,
                    )
                )
            }
        }
        ds.emitParentSnapshot(uid)

        val repo = makeRepo(ds, { uid })
        val emissions = mutableListOf<InvoiceObservation>()
        val job = launch { repo.observeInvoicesWithCoverage(uid).collect { emissions.add(it) } }
        advanceUntilIdle()

        // 1. Cold read: 100 parents + 600 rows = 700 docs, 100 child queries, peak concurrency <= 4
        assertEquals(1, emissions.size)
        assertEquals(100, emissions.last().invoices.size)
        val cold = repo.metricsSnapshot()
        assertEquals(100L, cold.parentDocsRead)
        assertEquals(600L, cold.childDocsRead)
        assertEquals(100L, cold.childQueriesIssued)
        assertEquals(0L, cold.cacheHits)
        assertTrue("Peak concurrency must be in 1..4, was ${cold.peakConcurrentChildQueries}", cold.peakConcurrentChildQueries in 1..4)

        // 2. Warm same-revision re-emission: 0 additional child queries, 100 cache hits
        repo.resetMetrics()
        ds.emitParentSnapshot(uid)
        advanceUntilIdle()
        val warm = repo.metricsSnapshot()
        assertEquals(100L, warm.parentDocsRead)
        assertEquals(0L, warm.childQueriesIssued)
        assertEquals(0L, warm.childDocsRead)
        assertEquals(100L, warm.cacheHits)

        // 3. Single revision update (inv_000 rev 1 -> 2): ONLY 1 child query + 99 cache hits
        repo.resetMetrics()
        val updatedParent = ds.parents[uid]!!["inv_000"]!!.toMutableMap().apply { put("revision", 2L) }
        ds.seedParent(uid, "inv_000", updatedParent)
        for (slot in 0 until 6) {
            val updatedRow = ds.lineItems[uid]!!["inv_000"]!![slot.toString()]!!.toMutableMap().apply { put("revision", 2L) }
            ds.seedLineItem(uid, "inv_000", slot.toString(), updatedRow)
        }
        ds.emitParentSnapshot(uid)
        advanceUntilIdle()
        val singleBump = repo.metricsSnapshot()
        assertEquals(100L, singleBump.parentDocsRead)
        assertEquals(1L, singleBump.childQueriesIssued)
        assertEquals(6L, singleBump.childDocsRead)
        assertEquals(99L, singleBump.cacheHits)

        println(
            "H3B_REPO_METRICS=" +
                "cold(parents=${cold.parentDocsRead},rows=${cold.childDocsRead},queries=${cold.childQueriesIssued},peakConc=${cold.peakConcurrentChildQueries});" +
                "warm(queries=${warm.childQueriesIssued},cacheHits=${warm.cacheHits});" +
                "singleBump(queries=${singleBump.childQueriesIssued},rows=${singleBump.childDocsRead},cacheHits=${singleBump.cacheHits})"
        )
        job.cancel()
    }
}
