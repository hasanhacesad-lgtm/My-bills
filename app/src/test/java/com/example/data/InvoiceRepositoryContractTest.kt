package com.example.data

import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
        var parentReadOverride: ((uid: String, invoiceId: String) -> RawDocument?)? = null
        var parentLookupOverride: ((uid: String, invoiceId: String) -> RawDocumentLookupResult?)? = null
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
            parentReadOverride?.invoke(uid, invoiceId)?.let { return it }
            val data = parents[uid]?.get(invoiceId) ?: return null
            return RawDocument(id = invoiceId, data = data, isFromCache = false, hasPendingWrites = false)
        }

        override suspend fun getInvoiceParentResult(
            uid: String,
            invoiceId: String,
            fromServer: Boolean,
        ): RawDocumentLookupResult {
            parentLookupOverride?.invoke(uid, invoiceId)?.let { return it }
            val doc = getInvoiceParent(uid, invoiceId, fromServer)
            return RawDocumentLookupResult(
                document = doc,
                isFromCache = doc?.isFromCache ?: false,
                hasPendingWrites = doc?.hasPendingWrites ?: false,
            )
        }

        var childSuspendGate: ((uid: String, invoiceId: String, callIndex: Int) -> CompletableDeferred<Unit>?)? = null

        override suspend fun getInvoiceLineItems(
            uid: String,
            invoiceId: String,
            fromServer: Boolean,
        ): RawCollectionSnapshot {
            val callNum = childCallCounter.computeIfAbsent("$uid/$invoiceId") { AtomicInteger(0) }.incrementAndGet()
            onBeforeChildRead?.invoke(invoiceId, callNum)
            childSuspendGate?.invoke(uid, invoiceId, callNum)?.await()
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
        profileObservationProvider: ((String) -> Flow<ProfileObservation>)? = null,
        incomesObservationProvider: ((String) -> Flow<IncomeObservation>)? = null,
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
        profileObservationProvider = profileObservationProvider,
        incomesObservationProvider = incomesObservationProvider,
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

    // ---- H1A: Exact Persisted Create Intent Reconciliation & Authoritative Metadata ----

    @Test
    fun h1PendingCreateReconcilesExactIntentOnly() = runTest {
        val uid = "alice_h1a"
        var activeUid: String? = uid
        val ds = FakeInvoiceDataSource()
        val repo = makeRepo(ds, { activeUid })
        val vm = FawateeriViewModel(repo, uid)
        advanceUntilIdle()

        val fixedDateMs = 1_735_500_000_000L
        val originalLines = listOf(
            InvoiceLineItem(
                name = "خبز",
                price = 20.0,
                category = InvoiceCategory.GROCERIES.wireValue,
                quantity = 1,
                unitPrice = 20.0,
                slot = 0,
                unitPriceMinor = 2_000L,
                lineTotalMinor = 2_000L,
            ),
            InvoiceLineItem(
                name = "حليب",
                price = 30.0,
                category = InvoiceCategory.GROCERIES.wireValue,
                quantity = 1,
                unitPrice = 30.0,
                slot = 1,
                unitPriceMinor = 3_000L,
                lineTotalMinor = 3_000L,
            ),
        )

        // 1. Simulate batch committed on server followed by ambiguous network timeout
        ds.failCommitAfterApply = RuntimeException("ambiguous_network_timeout")
        var completeCount = 0
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
            onComplete = { completeCount++ },
        )
        advanceUntilIdle()

        assertEquals("Ambiguous failure must NOT invoke onComplete", 0, completeCount)
        assertEquals("Exactly one batch committed before timeout", 1, ds.committedBatches.size)
        val persistedId = ds.parents[uid]!!.keys.single()
        val snapshotParentBefore = ds.parents[uid]!![persistedId]!!.toMap()
        val snapshotRowsBefore = ds.lineItems[uid]!![persistedId]!!.mapValues { it.value.toMap() }

        // 2. Changed row names with SAME count (2) and SAME aggregate (50.00) MUST CONFLICT
        val alteredNames = listOf(
            originalLines[0].copy(name = "منتج مختلف ١"),
            originalLines[1].copy(name = "منتج مختلف ٢"),
        )
        vm.saveInvoice(
            editingInvoiceId = null,
            title = "منتج مختلف ١، منتج مختلف ٢",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = alteredNames,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            customCurrencyLabel = null,
            onComplete = { completeCount++ },
        )
        advanceUntilIdle()
        assertEquals("Altered names with same total/count must NOT succeed", 0, completeCount)
        assertEquals("Conflict must NOT issue any extra batch commit", 1, ds.committedBatches.size)

        // 3. Reordered rows with SAME count & total MUST CONFLICT
        val reorderedLines = listOf(
            originalLines[1].copy(slot = 0),
            originalLines[0].copy(slot = 1),
        )
        val reorderedRes = repo.addInvoice(
            userId = uid,
            title = "حليب، خبز",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = reorderedLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Reordered rows must conflict", reorderedRes.exceptionOrNull() is InvoiceConflictException)

        // 4. Changed category with SAME names, count & total MUST CONFLICT
        val alteredCategory = listOf(
            originalLines[0].copy(category = InvoiceCategory.CLEANING.wireValue),
            originalLines[1],
        )
        val catRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.CLEANING, InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = alteredCategory,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed category must conflict", catRes.exceptionOrNull() is InvoiceConflictException)

        // 5. Same line total via different quantity x unitPrice (2 x 10 vs 1 x 20) MUST CONFLICT
        val alteredQtyUnit = listOf(
            originalLines[0].copy(quantity = 2, unitPrice = 10.0, unitPriceMinor = 1_000L, lineTotalMinor = 2_000L),
            originalLines[1],
        )
        val qtyRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = alteredQtyUnit,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed quantity/unitPrice with same lineTotal must conflict", qtyRes.exceptionOrNull() is InvoiceConflictException)

        // 6. Changed receipt flag/URI or notes with IDENTICAL rows & aggregate MUST CONFLICT
        val alteredNotesRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة مختلفة",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed notes must conflict", alteredNotesRes.exceptionOrNull() is InvoiceConflictException)

        val alteredReceiptUriRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/other",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed receiptPhotoUri must conflict", alteredReceiptUriRes.exceptionOrNull() is InvoiceConflictException)

        val alteredReceiptFlagRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed hasReceiptPhoto must conflict", alteredReceiptFlagRes.exceptionOrNull() is InvoiceConflictException)

        // 7. Changed date or currency MUST CONFLICT
        val alteredDateRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs + 60_000L,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Changed date must conflict", alteredDateRes.exceptionOrNull() is InvoiceConflictException)

        // 8. Pending / cached parent or child metadata MUST fail closed (never false success, never extra write)
        ds.parentReadOverride = { _, id ->
            RawDocument(id = id, data = snapshotParentBefore, isFromCache = false, hasPendingWrites = true)
        }
        val pendingParentRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Pending-write parent must NOT succeed", pendingParentRes.isFailure)
        ds.parentReadOverride = null

        ds.childReadOverride = { _, _, _ ->
            RawCollectionSnapshot(
                documents = snapshotRowsBefore.entries.map { (slot, map) ->
                    RawDocument(id = slot, data = map, isFromCache = true, hasPendingWrites = false)
                },
                isFromCache = true,
                hasPendingWrites = false,
            )
        }
        val cachedChildRes = repo.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = persistedId,
        )
        assertTrue("Cached child snapshot must NOT succeed", cachedChildRes.isFailure)
        ds.childReadOverride = null

        // Verify persisted prior parent & rows remain 100% untouched after all conflict/pending checks
        assertEquals(1, ds.committedBatches.size)
        assertEquals(snapshotParentBefore, ds.parents[uid]!![persistedId])
        assertEquals(snapshotRowsBefore, ds.lineItems[uid]!![persistedId])

        // 9. Back navigation / beginNewInvoiceSession while ambiguous MUST NOT clear pending ID and cause duplicates
        val dsBack = FakeInvoiceDataSource()
        val repoBack = makeRepo(dsBack, { activeUid })
        val vmBack = FawateeriViewModel(repoBack, uid)
        advanceUntilIdle()
        dsBack.failCommitAfterApply = RuntimeException("timeout_before_back")
        var backComplete = 0
        vmBack.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "content://receipt/orig",
            notes = "ملاحظة أولى",
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            onComplete = { backComplete++ },
        )
        advanceUntilIdle()
        assertEquals(0, backComplete)
        assertEquals(1, dsBack.committedBatches.size)

        // User presses Back and opens New Invoice again in the same session
        vmBack.clearPendingCreateSession()
        vmBack.beginNewInvoiceSession()

        // Resubmitting normalized identical values (whitespace trimmed by canonical writer) MUST reconcile without a 2nd batch!
        val normalizedIdenticalLines = listOf(
            originalLines[0].copy(name = "  خبز  "),
            originalLines[1].copy(name = " حليب "),
        )
        vmBack.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = "  content://receipt/orig  ",
            notes = "  ملاحظة أولى  ",
            lineItems = normalizedIdenticalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            onComplete = { backComplete++ },
        )
        advanceUntilIdle()
        assertEquals("Normalized identical replay must invoke onComplete once", 1, backComplete)
        assertEquals("Must NOT create duplicate invoice after back/reopen", 1, dsBack.committedBatches.size)
        assertEquals(1, dsBack.parents[uid]!!.size)

        // 10. Rapid double-tap save before coroutine dispatch emits only ONE commit
        val dsTap = FakeInvoiceDataSource()
        val repoTap = makeRepo(dsTap, { activeUid })
        val vmTap = FawateeriViewModel(repoTap, uid)
        advanceUntilIdle()
        var tapComplete = 0
        repeat(2) {
            vmTap.saveInvoice(
                editingInvoiceId = null,
                title = "خبز، حليب",
                amount = 50.0,
                categories = listOf(InvoiceCategory.GROCERIES),
                hasReceiptPhoto = false,
                receiptPhotoUri = null,
                notes = null,
                lineItems = originalLines,
                invoiceDateMs = fixedDateMs,
                currencyCode = InvoiceCurrencyCode.TRY,
                onComplete = { tapComplete++ },
            )
        }
        advanceUntilIdle()
        assertEquals("Double-tap save must issue exactly one commit", 1, dsTap.committedBatches.size)
        assertEquals("Double-tap save must invoke onComplete once", 1, tapComplete)

        // 11. Rapid double-tap delete before coroutine dispatch issues only ONE tombstone commit
        val targetDeleteId = dsTap.parents[uid]!!.keys.single()
        var deleteComplete = 0
        repeat(2) {
            vmTap.deleteInvoice(
                invoiceId = targetDeleteId,
                editBase = InvoiceEditBase(
                    invoiceId = targetDeleteId,
                    storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                    baseRevision = 1,
                    baseItemCount = 2,
                ),
                onComplete = { deleteComplete++ },
            )
        }
        advanceUntilIdle()
        assertEquals("Double-tap delete must issue exactly one delete batch", 2, dsTap.committedBatches.size)
        assertEquals("Double-tap delete must invoke onComplete once", 1, deleteComplete)

        // 12. Non-existent parent lookup carrying hasPendingWrites=true MUST fail closed (no new batch commit)
        val dsPendingAbsent = FakeInvoiceDataSource()
        val repoPendingAbsent = makeRepo(dsPendingAbsent, { activeUid })
        dsPendingAbsent.parentLookupOverride = { _, _ ->
            RawDocumentLookupResult(document = null, isFromCache = false, hasPendingWrites = true)
        }
        val pendingAbsentRes = repoPendingAbsent.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = "inv_pending_absent",
        )
        assertTrue(
            "Pending-write non-existence must fail closed with authoritative read exception",
            pendingAbsentRes.exceptionOrNull() is InvoiceAuthoritativeReadException,
        )
        assertEquals("Must NOT issue commit on pending-write absence", 0, dsPendingAbsent.committedBatches.size)
        dsPendingAbsent.parentLookupOverride = null

        // 13. Foreign-owned or corrupt persisted parent on retry MUST fail closed (never success, never extra batch)
        val dsForeign = FakeInvoiceDataSource()
        val repoForeign = makeRepo(dsForeign, { activeUid })
        val tsForeign = dsForeign.nextTimestamp()
        dsForeign.seedParent(
            uid,
            "inv_foreign",
            mapOf(
                "userId" to "other_user",
                "schemaVersion" to 2L,
                "state" to "ACTIVE",
                "revision" to 1L,
                "itemCount" to 2L,
                "invoiceDateMs" to fixedDateMs,
                "currencyCode" to "TRY",
                "hasReceiptPhoto" to false,
                "createdAt" to tsForeign,
                "updatedAt" to tsForeign,
            ),
        )
        val foreignRes = repoForeign.addInvoice(
            userId = uid,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = "inv_foreign",
        )
        assertTrue("Foreign owner must fail with integrity exception", foreignRes.exceptionOrNull() is InvoiceDataIntegrityException)
        assertEquals(0, dsForeign.committedBatches.size)

        // 14. Server-generated timestamp difference alone does NOT cause mismatch; conflict resolution allows deliberate new create
        val dsTs = FakeInvoiceDataSource()
        val repoTs = makeRepo(dsTs, { activeUid })
        val vmTs = FawateeriViewModel(repoTs, uid)
        advanceUntilIdle()
        dsTs.failCommitAfterApply = RuntimeException("timeout_for_ts_check")
        var tsComplete = 0
        vmTs.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            onComplete = { tsComplete++ },
        )
        advanceUntilIdle()
        val tsId = dsTs.parents[uid]!!.keys.single()
        // Mutate ONLY server-generated createdAt/updatedAt timestamps on server doc
        val newerTs = Timestamp(1_740_000_000L, 0)
        dsTs.seedParent(uid, tsId, dsTs.parents[uid]!![tsId]!! + mapOf("createdAt" to newerTs, "updatedAt" to newerTs))
        // First trigger a conflict with different currency, then resolve explicitly
        vmTs.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.USD,
            onComplete = { tsComplete++ },
        )
        advanceUntilIdle()
        assertEquals("Changed currency must conflict", 0, tsComplete)
        assertNotNull("Conflict message should be exposed", vmTs.pendingCreateConflict.value)
        // Exact replay still reconciles cleanly despite different server timestamps (zero extra commits)
        vmTs.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            onComplete = { tsComplete++ },
        )
        advanceUntilIdle()
        assertEquals("Exact replay with different server timestamps must succeed once", 1, tsComplete)
        assertEquals("Zero extra batch commits on exact replay", 1, dsTs.committedBatches.size)
        assertNull("Conflict cleared on confirmed replay", vmTs.pendingCreateConflict.value)

        // 15. Auth switch & same-UID sign-out/re-sign-in invalidation: stale callback cannot navigate new session
        val dsAuth = FakeInvoiceDataSource()
        var switchingUid: String? = uid
        val repoAuth = makeRepo(dsAuth, { switchingUid })
        val vmSession1 = FawateeriViewModel(repoAuth, uid)
        advanceUntilIdle()
        var staleCallbackFired = 0
        dsAuth.onBeforeBatchCommit = {
            // Simulate sign-out -> same-UID re-sign-in while old session commit is in-flight
            switchingUid = null
            vmSession1.invalidateSession()
            switchingUid = uid
        }
        vmSession1.saveInvoice(
            editingInvoiceId = null,
            title = "خبز، حليب",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = originalLines,
            invoiceDateMs = fixedDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            onComplete = { staleCallbackFired++ },
        )
        advanceUntilIdle()
        assertEquals("Invalidated session callback MUST NOT fire into new session", 0, staleCallbackFired)
        assertNull("Invalidated session pending operation must be cleared", vmSession1.currentPendingCreateOperation())
    }

    // ---- H1B: Authoritative 3-Stream Coverage, Pre-Hydration Stale, Superseded Gen & Session Invalidation ----

    @Test
    fun h1DashboardCoverageAndSessionInvalidation() = runTest {
        val uid = "alice_h1b"
        var activeUid: String? = uid
        val ds = FakeInvoiceDataSource()
        val ts = ds.nextTimestamp()
        val nowMs = System.currentTimeMillis()

        val incomesFlow = MutableSharedFlow<IncomeObservation>(replay = 1, extraBufferCapacity = 16)
        val profileFlow = MutableSharedFlow<ProfileObservation>(replay = 1, extraBufferCapacity = 16)

        // 1. Cold cache / pending on any stream -> Loading (NEVER zero balance presented as fresh truth)
        ds.emitParentSnapshot(uid, isFromCache = true, hasPendingWrites = false)
        incomesFlow.tryEmit(IncomeObservation(emptyList(), StreamCoverageState.PENDING_INITIAL))
        profileFlow.tryEmit(ProfileObservation(null, StreamCoverageState.PENDING_INITIAL))

        val repo = makeRepo(
            ds = ds,
            uidRef = { activeUid },
            profileObservationProvider = { profileFlow },
            incomesObservationProvider = { incomesFlow },
        )
        val vm = FawateeriViewModel(repo, uid)
        val states = mutableListOf<FawateeriUiState>()
        val collectJob = launch { vm.uiState.collect { states.add(it) } }
        advanceUntilIdle()
        assertEquals("Cold unconfirmed streams must stay Loading", FawateeriUiState.Loading, states.last())

        // Server-confirmed empty invoices + incomes + absent profile -> valid Fresh empty with MONTHLY default
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        incomesFlow.tryEmit(IncomeObservation(emptyList(), StreamCoverageState.CONFIRMED))
        profileFlow.tryEmit(ProfileObservation(null, StreamCoverageState.CONFIRMED))
        advanceUntilIdle()
        val confirmedEmpty = states.last() as FawateeriUiState.Success
        assertFalse(confirmedEmpty.isStaleUpdating)
        assertNull(confirmedEmpty.syncStatusMessage)
        assertEquals(CyclePeriod.MONTHLY, confirmedEmpty.data.selectedPeriod)
        assertTrue(confirmedEmpty.data.allInvoices.isEmpty())

        // 2. Profile permission error MUST emit Error (NEVER silently default to MONTHLY!)
        val dsProfileErr = FakeInvoiceDataSource()
        dsProfileErr.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        val repoProfileErr = makeRepo(
            ds = dsProfileErr,
            uidRef = { uid },
            profileObservationProvider = {
                flow { throw SecurityException("PERMISSION_DENIED_PROFILE") }
            },
            incomesObservationProvider = { flowOf(IncomeObservation(emptyList(), StreamCoverageState.CONFIRMED)) },
        )
        val vmProfileErr = FawateeriViewModel(repoProfileErr, uid)
        val profileErrStates = mutableListOf<FawateeriUiState>()
        val errJob = launch { vmProfileErr.uiState.collect { profileErrStates.add(it) } }
        advanceUntilIdle()
        assertTrue(
            "Profile error must emit FawateeriUiState.Error, got ${profileErrStates.last()}",
            profileErrStates.last() is FawateeriUiState.Error,
        )
        errJob.cancel()

        // 3. Seed verified state: invoices 40.00 + 80.00 = 120.00 and income 200.00 -> remaining = 80.00
        fun seedV2(id: String, rev: Long, amountMinor: Long, name: String) {
            ds.seedParent(
                uid,
                id,
                mapOf(
                    "userId" to uid,
                    "schemaVersion" to 2L,
                    "state" to "ACTIVE",
                    "revision" to rev,
                    "itemCount" to 1L,
                    "invoiceDateMs" to nowMs,
                    "currencyCode" to "TRY",
                    "hasReceiptPhoto" to false,
                    "createdAt" to ts,
                    "updatedAt" to ts,
                ),
            )
            ds.seedLineItem(
                uid,
                id,
                "0",
                mapOf(
                    "userId" to uid,
                    "invoiceId" to id,
                    "slot" to 0L,
                    "revision" to rev,
                    "name" to name,
                    "category" to InvoiceCategory.GROCERIES.wireValue,
                    "quantity" to 1L,
                    "unitPriceMinor" to amountMinor,
                    "updatedAt" to ts,
                ),
            )
        }

        val confirmedIncome200 = listOf(
            IncomeRecord(
                id = "inc_200",
                userId = uid,
                amount = 200.0,
                periodType = CyclePeriod.MONTHLY.wireValue,
                cycleLabel = "الدورة الحالية",
                cycleStartLabel = "اليوم",
                recordedAtMs = nowMs,
            )
        )
        seedV2("inv_1", rev = 1L, amountMinor = 4_000L, name = "خبز")
        seedV2("inv_2", rev = 1L, amountMinor = 8_000L, name = "حليب")
        incomesFlow.tryEmit(IncomeObservation(confirmedIncome200, StreamCoverageState.CONFIRMED))
        profileFlow.tryEmit(
            ProfileObservation(
                UserProfile(id = uid, userId = uid, selectedPeriod = CyclePeriod.MONTHLY.wireValue),
                StreamCoverageState.CONFIRMED,
            )
        )
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()

        val verifiedBaseline = states.last() as FawateeriUiState.Success
        assertFalse(verifiedBaseline.isStaleUpdating)
        assertNull(verifiedBaseline.syncStatusMessage)
        assertEquals(20_000L, verifiedBaseline.data.cycleIncomeMinor)
        assertEquals(12_000L, verifiedBaseline.data.cycleExpensesMinor)
        assertEquals(8_000L, verifiedBaseline.data.remainingBalanceMinor)

        // 4. Pending income update (e.g. local unconfirmed +500) MUST NOT mix into confirmed invoices!
        val unconfirmedIncome700 = confirmedIncome200 + IncomeRecord(
            id = "inc_pending",
            userId = uid,
            amount = 500.0,
            periodType = CyclePeriod.MONTHLY.wireValue,
            cycleLabel = "مؤقت",
            cycleStartLabel = "اليوم",
            recordedAtMs = nowMs + 1000L,
        )
        incomesFlow.tryEmit(IncomeObservation(unconfirmedIncome700, StreamCoverageState.REFRESHING_STALE))
        advanceUntilIdle()
        val staleFromPendingIncome = states.last() as FawateeriUiState.Success
        assertTrue("Pending income must mark UI stale", staleFromPendingIncome.isStaleUpdating)
        assertEquals(FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE, staleFromPendingIncome.syncStatusMessage)
        assertEquals("Must hold prior confirmed income 200.00, NOT mix pending 700.00", 20_000L, staleFromPendingIncome.data.cycleIncomeMinor)
        assertEquals("Remaining stays confirmed 80.00", 8_000L, staleFromPendingIncome.data.remainingBalanceMinor)

        // Changing search query during stale state MUST NOT masquerade as confirmed Fresh!
        vm.onSearchQueryChanged("خبز")
        advanceUntilIdle()
        val filteredWhileStale = states.last() as FawateeriUiState.Success
        assertTrue("Filtering during stale state must stay marked stale", filteredWhileStale.isStaleUpdating)
        assertEquals(1, filteredWhileStale.data.filteredInvoices.size)
        vm.onSearchQueryChanged("")
        incomesFlow.tryEmit(IncomeObservation(confirmedIncome200, StreamCoverageState.CONFIRMED))
        advanceUntilIdle()
        assertFalse((states.last() as FawateeriUiState.Success).isStaleUpdating)

        // 5. Refreshed parent snapshot starts async child hydration -> MUST emit explicit STALE (holding 80.00)
        //    BEFORE child hydration finishes, and superseded generation MUST be cancelled before caching!
        val gen1Gate = CompletableDeferred<Unit>()
        val gen2Gate = CompletableDeferred<Unit>()
        var inv1HydrateCalls = 0
        ds.childSuspendGate = { _, invoiceId, _ ->
            if (invoiceId == "inv_1") {
                inv1HydrateCalls++
                if (inv1HydrateCalls == 1) gen1Gate else gen2Gate
            } else {
                null
            }
        }

        // Generation 1 update: inv_1 rev 2 (intermediate 60.00) suspended on gen1Gate
        seedV2("inv_1", rev = 2L, amountMinor = 6_000L, name = "خبز متوسط")
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()

        val refreshingDuringHydration = states.last() as FawateeriUiState.Success
        assertTrue("Must explicitly mark stale/refreshing while child hydration is in flight", refreshingDuringHydration.isStaleUpdating)
        assertEquals(FawateeriUiState.DEFAULT_STALE_SYNC_MESSAGE, refreshingDuringHydration.syncStatusMessage)
        assertEquals("Must hold old confirmed remaining 80.00 during hydration", 8_000L, refreshingDuringHydration.data.remainingBalanceMinor)

        // Generation 2 supersedes generation 1 BEFORE gen1Gate completes: inv_1 rev 3 = 90.00, inv_2 rev 2 = 40.00 -> total 130.00, remaining 70.00!
        seedV2("inv_1", rev = 3L, amountMinor = 9_000L, name = "خبز محدث")
        seedV2("inv_2", rev = 2L, amountMinor = 4_000L, name = "حليب محدث")
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        // Complete cancelled gen1Gate — superseded generation must NOT emit or pollute fresh state
        gen1Gate.complete(Unit)
        advanceUntilIdle()
        val stillStaleBeforeGen2Complete = states.last() as FawateeriUiState.Success
        assertTrue("Still stale until gen2 hydration finishes", stillStaleBeforeGen2Complete.isStaleUpdating)
        assertEquals("Still holding old confirmed 80.00", 8_000L, stillStaleBeforeGen2Complete.data.remainingBalanceMinor)

        // Complete gen2Gate -> Fresh coherent 90 + 40 = 130 -> remaining 70.00!
        gen2Gate.complete(Unit)
        advanceUntilIdle()
        ds.childSuspendGate = null

        val freshCoherent = states.last() as FawateeriUiState.Success
        assertFalse("Fresh released only after complete matching hydration", freshCoherent.isStaleUpdating)
        assertNull(freshCoherent.syncStatusMessage)
        assertEquals(13_000L, freshCoherent.data.cycleExpensesMinor)
        assertEquals(7_000L, freshCoherent.data.remainingBalanceMinor)

        // 6. Warm same-revision re-emission reuses cache with 0 child queries and stays bounded <= 4
        repo.resetMetrics()
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        val warmMetrics = repo.metricsSnapshot()
        assertEquals(0L, warmMetrics.childQueriesIssued)
        assertEquals(2L, warmMetrics.cacheHits)
        assertTrue(warmMetrics.peakConcurrentChildQueries <= 4)

        // 7. Same-UID sign-out / re-sign-in invalidation cancels old VM & clears session cache
        val stateCountBeforeInvalidate = states.size
        vm.invalidateSession()
        advanceUntilIdle()
        // Re-emitting after invalidation must NOT deliver updates to disposed VM
        seedV2("inv_1", rev = 4L, amountMinor = 1_000L, name = "بعد الخروج")
        ds.emitParentSnapshot(uid, isFromCache = false, hasPendingWrites = false)
        advanceUntilIdle()
        assertEquals("Invalidated VM must stop emitting", stateCountBeforeInvalidate, states.size)

        // New VM for same UID after relogin starts cleanly with fresh cold cache (cacheHits == 0)
        repo.resetMetrics()
        val vmRelogin = FawateeriViewModel(repo, uid)
        val reloginStates = mutableListOf<FawateeriUiState>()
        val reloginJob = launch { vmRelogin.uiState.collect { reloginStates.add(it) } }
        advanceUntilIdle()
        val reloginFresh = reloginStates.last() as FawateeriUiState.Success
        assertFalse(reloginFresh.isStaleUpdating)
        assertEquals("New same-UID session sees fresh rev 4 = 10 + 40 = 50 -> remaining 150", 15_000L, reloginFresh.data.remainingBalanceMinor)
        assertEquals("Cleared session cache forces authoritative hydration on relogin", 0L, repo.metricsSnapshot().cacheHits)

        collectJob.cancel()
        reloginJob.cancel()
    }
}
