package com.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.CyclePeriod
import com.example.data.FawateeriRepository
import com.example.data.IncomeDeleteTarget
import com.example.data.IncomeSaveOutcome
import com.example.data.InvoiceCategory
import com.example.data.InvoiceConflictException
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceStorageFormat
import com.example.data.InvoiceV2Codec
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL

/**
 * Gate C06: Local Android Firestore SDK + FawateeriRepository integration test against an
 * isolated local Firestore + Auth emulator targeting the configured named database
 * (ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d).
 *
 * FAIL-CLOSED ISOLATION GUARD:
 * Refuses to execute unless instrumentation arguments explicitly configure:
 * - fawateeriEmulatorProjectId == "demo-no-project"
 * - fawateeriFirestoreEmulatorHost in {127.0.0.1, localhost, 10.0.2.2} with valid port
 * - fawateeriAuthEmulatorHost in {127.0.0.1, localhost, 10.0.2.2} with valid port
 *
 * Verifies effective FirebaseFirestoreSettings (host, SSL=false, MemoryCacheSettings),
 * synthetic FirebaseApp options, and named database ID AFTER all settings operations
 * and BEFORE any Auth or Firestore network traffic. Never touches the default FirebaseApp,
 * production project, or any real user account.
 */
@RunWith(AndroidJUnit4::class)
class InvoiceV2EmulatorIntegrationTest {

    companion object {
        private const val REQUIRED_PROJECT_ID = "demo-no-project"
        private const val NAMED_DATABASE_ID = "ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d"
        private const val TEST_APP_NAME = "fawateeri_h3b_isolated_emulator_test_app"
        private val ALLOWED_EMULATOR_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")
    }

    private var isolatedApp: FirebaseApp? = null
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var repository: FawateeriRepository
    private lateinit var firestoreHost: String
    private var firestorePort: Int = -1

    @Before
    fun setUpIsolatedEmulator() {
        val args = InstrumentationRegistry.getArguments()
        val projectId = args.getString("fawateeriEmulatorProjectId").orEmpty()
        val firestoreHostSpec = args.getString("fawateeriFirestoreEmulatorHost").orEmpty()
        val authHostSpec = args.getString("fawateeriAuthEmulatorHost").orEmpty()

        // Fail-closed guard BEFORE any Firebase SDK initialization or network access
        require(projectId == REQUIRED_PROJECT_ID) {
            "Refusing to run emulator integration test without explicit fawateeriEmulatorProjectId=$REQUIRED_PROJECT_ID"
        }
        val (fsHost, fsPort) = parseLocalHostPort(firestoreHostSpec, "fawateeriFirestoreEmulatorHost")
        val (authHost, authPort) = parseLocalHostPort(authHostSpec, "fawateeriAuthEmulatorHost")
        firestoreHost = fsHost
        firestorePort = fsPort

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val syntheticOptions = FirebaseOptions.Builder()
            .setProjectId(REQUIRED_PROJECT_ID)
            .setApplicationId("1:000000000000:android:0000000000000000")
            .setApiKey("AIzaSyDemoEmulatorOnlyKey0000000000000")
            .build()

        val existing = FirebaseApp.getApps(context).firstOrNull { it.name == TEST_APP_NAME }
        val app = existing ?: FirebaseApp.initializeApp(context, syntheticOptions, TEST_APP_NAME)
        isolatedApp = app

        // Assert synthetic FirebaseApp identity before touching Auth/Firestore
        assertEquals(REQUIRED_PROJECT_ID, app.options.projectId)
        assertEquals(TEST_APP_NAME, app.name)

        auth = FirebaseAuth.getInstance(app).apply {
            useEmulator(authHost, authPort)
        }

        // Apply cache settings FIRST, then bind emulator host/SSL so useEmulator is never overwritten.
        firestore = FirebaseFirestore.getInstance(app, NAMED_DATABASE_ID).apply {
            firestoreSettings = FirebaseFirestoreSettings.Builder()
                .setHost("$fsHost:$fsPort")
                .setSslEnabled(false)
                .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
                .build()
            useEmulator(fsHost, fsPort)
        }

        // Verify effective settings AFTER all configuration and BEFORE any auth/data traffic.
        val effectiveSettings = firestore.firestoreSettings
        assertEquals(
            "Effective Firestore host must point strictly to the local emulator",
            "$fsHost:$fsPort",
            effectiveSettings.host,
        )
        assertFalse(
            "Effective Firestore SSL must be false for local emulator isolation",
            effectiveSettings.isSslEnabled,
        )
        assertTrue(
            "Effective Firestore cache must be MemoryCacheSettings",
            effectiveSettings.cacheSettings is MemoryCacheSettings,
        )
        assertTrue(
            "Firestore instance must be bound to the configured named database",
            FirebaseFirestore.getInstance(app, NAMED_DATABASE_ID) === firestore,
        )
        assertEquals(
            "Firestore instance must belong to isolated synthetic FirebaseApp",
            TEST_APP_NAME,
            firestore.app.name,
        )

        repository = FawateeriRepository(db = firestore, auth = auth)
    }

    @After
    fun tearDown() {
        runCatching { auth.signOut() }
        isolatedApp?.delete()
        isolatedApp = null
    }

    private fun parseLocalHostPort(spec: String, argName: String): Pair<String, Int> {
        val parts = spec.split(":")
        require(parts.size == 2) { "Missing or invalid $argName (expected host:port)" }
        val host = parts[0]
        val port = parts[1].toIntOrNull() ?: -1
        require(host in ALLOWED_EMULATOR_HOSTS) {
            "Refusing non-local emulator host '$host' for $argName"
        }
        require(port in 1..65535) { "Invalid emulator port '$port' for $argName" }
        return host to port
    }

    private fun buildRows(count: Int, prefix: String): List<InvoiceLineItem> =
        (0 until count).map { idx ->
            val cat = InvoiceCategory.entries[idx % InvoiceCategory.entries.size]
            val unitMinor = 1500L + idx * 100L
            val qty = (idx % 2) + 1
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

    /**
     * Emulator-only privileged fixture seeder for legacy V1 documents.
     * Uses `Authorization: Bearer owner` exclusively against the verified local emulator
     * endpoint so production security rules remain strictly un-relaxed.
     */
    private fun seedLegacyV1InvoiceViaLocalEmulatorAdmin(
        uid: String,
        invoiceId: String,
        title: String,
        amount: Double,
        invoiceDateMs: Long,
    ) {
        require(firestoreHost in ALLOWED_EMULATOR_HOSTS) { "Admin seeding restricted to local emulator host" }
        require(isolatedApp?.options?.projectId == REQUIRED_PROJECT_ID) { "Admin seeding restricted to demo-no-project" }

        val url = URL(
            "http://$firestoreHost:$firestorePort/v1/projects/$REQUIRED_PROJECT_ID/databases/$NAMED_DATABASE_ID/documents/users/$uid/invoices?documentId=$invoiceId"
        )
        val nowIso = "2026-01-01T10:00:00Z"
        val body = """
            {
              "fields": {
                "userId": { "stringValue": "$uid" },
                "title": { "stringValue": "$title" },
                "amount": { "doubleValue": $amount },
                "categories": { "arrayValue": { "values": [ { "stringValue": "GROCERIES" } ] } },
                "hasReceiptPhoto": { "booleanValue": false },
                "invoiceDateMs": { "integerValue": "$invoiceDateMs" },
                "currencyCode": { "stringValue": "TRY" },
                "createdAt": { "timestampValue": "$nowIso" },
                "updatedAt": { "timestampValue": "$nowIso" }
              }
            }
        """.trimIndent()

        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "Bearer owner")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            doOutput = true
            connectTimeout = 5000
            readTimeout = 5000
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            check(status in 200..299) {
                "Emulator admin V1 seed failed with HTTP $status"
            }
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun v2EndToEndAgainstIsolatedNamedEmulator_create30EditShrinkGrowConflictReadOwnerVsForeignAndDelete() = runBlocking {
        // Create isolated synthetic emulator accounts (Alice & Bob) via Auth Emulator ONLY
        val suffix = System.currentTimeMillis()
        val aliceResult = auth.createUserWithEmailAndPassword("alice_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        // 1. Create 30-row V2 invoice and verify actual SDK wire keys on parent and /lineItems/{slot}
        val lines30 = buildRows(30, "سلعة")
        val sum30 = lines30.sumOf { it.lineTotalMinor!! }
        val origDateMs = 1_735_000_000_000L

        val createRes = repository.addInvoice(
            userId = aliceUid,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines30.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum30),
            categories = lines30.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "اختبار محاكي محلي",
            lineItems = lines30,
            invoiceDateMs = origDateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
        )
        assertTrue("30-row V2 create failed: ${createRes.exceptionOrNull()}", createRes.isSuccess)
        val invoiceId = createRes.getOrThrow()

        val rawParentSnap = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(invoiceId).get(Source.SERVER).await()
        val parentData = requireNotNull(rawParentSnap.data)
        assertTrue(InvoiceV2Codec.V2_ACTIVE_ALLOWED_KEYS.containsAll(parentData.keys))
        assertFalse(parentData.containsKey("amount"))
        assertFalse(parentData.containsKey("lineItems"))
        assertEquals(2L, parentData["schemaVersion"])
        assertEquals("ACTIVE", parentData["state"])
        assertEquals(1L, parentData["revision"])
        assertEquals(30L, parentData["itemCount"])

        val rawSlot0Snap = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(invoiceId)
            .collection("lineItems").document("0").get(Source.SERVER).await()
        assertEquals(InvoiceV2Codec.V2_LINE_ITEM_EXACT_KEYS, requireNotNull(rawSlot0Snap.data).keys)

        // 2. Read assembled 30-row invoice via FawateeriRepository
        val observed1 = repository.observeInvoices(aliceUid).first().first { it.id == invoiceId }
        assertEquals(InvoiceStorageFormat.V2_SUBCOLLECTION, observed1.storageFormat)
        assertEquals(sum30, observed1.amountMinor)
        assertEquals(30, observed1.lineItems.size)

        // Capture two competing bases at rev 1
        val baseClientA = observed1.toEditBase()
        val baseClientB = observed1.toEditBase()

        // 3. Shrink 30 -> 2 (Client A succeeds rev 1 -> 2)
        val lines2 = buildRows(2, "مقلص")
        val sum2 = lines2.sumOf { it.lineTotalMinor!! }
        val shrinkRes = repository.updateInvoice(
            userId = aliceUid,
            invoiceId = invoiceId,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines2.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum2),
            categories = lines2.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = lines2,
            invoiceDateMs = origDateMs,
            editBase = baseClientA,
        )
        assertTrue("Shrink 30->2 failed: ${shrinkRes.exceptionOrNull()}", shrinkRes.isSuccess)

        // 4. Competing stale edit (Client B at base rev 1) MUST be rejected with conflict
        val conflictRes = repository.updateInvoice(
            userId = aliceUid,
            invoiceId = invoiceId,
            title = "تعديل متعارض",
            amount = lines2[0].price,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(lines2[0]),
            invoiceDateMs = origDateMs,
            editBase = baseClientB,
        )
        assertTrue(conflictRes.isFailure)
        assertTrue(conflictRes.exceptionOrNull() is InvoiceConflictException)

        // 5. Grow 2 -> 30 (rev 2 -> 3)
        val observed2 = repository.observeInvoices(aliceUid).first().first { it.id == invoiceId }
        assertEquals(2, observed2.revision)
        assertEquals(2, observed2.lineItems.size)
        val growRes = repository.updateInvoice(
            userId = aliceUid,
            invoiceId = invoiceId,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines30.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sum30),
            categories = lines30.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = lines30,
            invoiceDateMs = origDateMs,
            editBase = observed2.toEditBase(),
        )
        assertTrue("Grow 2->30 failed: ${growRes.exceptionOrNull()}", growRes.isSuccess)

        // 6. Cross-user (Bob) denied reading BOTH Alice's parent AND /lineItems/0 child by exact security rules
        auth.signOut()
        auth.createUserWithEmailAndPassword("bob_$suffix@demo.local", "DemoPass123!").await()

        var bobParentDenied = false
        try {
            firestore.collection("users").document(aliceUid)
                .collection("invoices").document(invoiceId).get(Source.SERVER).await()
        } catch (e: FirebaseFirestoreException) {
            bobParentDenied = e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
        }
        assertTrue("Expected Bob cross-user parent read to fail with PERMISSION_DENIED", bobParentDenied)

        var bobChildDenied = false
        try {
            firestore.collection("users").document(aliceUid)
                .collection("invoices").document(invoiceId)
                .collection("lineItems").document("0").get(Source.SERVER).await()
        } catch (e: FirebaseFirestoreException) {
            bobChildDenied = e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
        }
        assertTrue("Expected Bob cross-user lineItems/0 read to fail with PERMISSION_DENIED", bobChildDenied)

        // 7. Re-sign in as Alice and execute atomic 30-row logical tombstone delete
        auth.signOut()
        auth.signInWithEmailAndPassword("alice_$suffix@demo.local", "DemoPass123!").await()
        val observed3 = repository.observeInvoices(aliceUid).first().first { it.id == invoiceId }
        assertEquals(3, observed3.revision)
        val deleteRes = repository.deleteInvoice(aliceUid, invoiceId, editBase = observed3.toEditBase())
        assertTrue("Logical tombstone delete failed: ${deleteRes.exceptionOrNull()}", deleteRes.isSuccess)

        val tombstoneSnap = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(invoiceId).get(Source.SERVER).await()
        val tombData = requireNotNull(tombstoneSnap.data)
        assertEquals(InvoiceV2Codec.V2_DELETED_EXACT_KEYS, tombData.keys)
        assertEquals("DELETED", tombData["state"])
        assertEquals(0L, tombData["itemCount"])
        assertTrue(tombData["deletedAt"] is Timestamp)

        val remainingRows = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(invoiceId).collection("lineItems").get(Source.SERVER).await()
        assertEquals(0, remainingRows.size())

        // 8. Deleted tombstone cannot be resurrected via update
        val resurrectRes = repository.updateInvoice(
            userId = aliceUid,
            invoiceId = invoiceId,
            title = "محاولة إعادة إحياء",
            amount = lines2[0].price,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(lines2[0]),
            invoiceDateMs = origDateMs,
            editBase = observed3.toEditBase(),
        )
        assertTrue("Deleted tombstone must reject resurrection", resurrectRes.isFailure)
    }

    @Test
    fun v2SameIdReplayConflictAndAuthorityMetadata_realSdkSemantics() = runBlocking {
        val suffix = System.currentTimeMillis() + 101L
        val aliceResult = auth.createUserWithEmailAndPassword("alice_replay_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        val stableId = "inv_stable_$suffix"
        val lines = buildRows(2, "تكرار")
        val sumMinor = lines.sumOf { it.lineTotalMinor!! }
        val dateMs = 1_735_100_000_000L

        val firstCreate = repository.addInvoice(
            userId = aliceUid,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sumMinor),
            categories = lines.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة أصلية",
            lineItems = lines,
            invoiceDateMs = dateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = stableId,
        )
        assertTrue(firstCreate.isSuccess)
        assertEquals(stableId, firstCreate.getOrThrow())

        // Exact replay under same pendingInvoiceId returns same ID without duplicate documents
        val exactReplay = repository.addInvoice(
            userId = aliceUid,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sumMinor),
            categories = lines.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة أصلية",
            lineItems = lines,
            invoiceDateMs = dateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = stableId,
        )
        assertTrue(exactReplay.isSuccess)
        assertEquals(stableId, exactReplay.getOrThrow())

        // Modified payload under same pendingInvoiceId MUST conflict and NOT overwrite
        val conflictingReplay = repository.addInvoice(
            userId = aliceUid,
            title = InvoiceDraftLogic.deriveInvoiceTitle(lines.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(sumMinor),
            categories = lines.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ملاحظة معدّلة",
            lineItems = lines,
            invoiceDateMs = dateMs,
            currencyCode = InvoiceCurrencyCode.TRY,
            pendingInvoiceId = stableId,
        )
        assertTrue(conflictingReplay.isFailure)
        assertTrue(conflictingReplay.exceptionOrNull() is InvoiceConflictException)

        // Verify real SDK Source.SERVER count and MetadataChanges.INCLUDE authority flags
        val serverDocs = firestore.collection("users").document(aliceUid)
            .collection("invoices").get(Source.SERVER).await()
        assertEquals(1, serverDocs.size())

        val authoritativeMeta = callbackFlow {
            val reg = firestore.collection("users").document(aliceUid)
                .collection("invoices").document(stableId)
                .addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
                    if (err != null) {
                        close(err)
                        return@addSnapshotListener
                    }
                    if (snap != null && !snap.metadata.isFromCache && !snap.metadata.hasPendingWrites()) {
                        trySend(snap)
                    }
                }
            awaitClose { reg.remove() }
        }.first()
        assertFalse(authoritativeMeta.metadata.isFromCache)
        assertFalse(authoritativeMeta.metadata.hasPendingWrites())
    }

    @Test
    fun incomeAndProfileLifecycle_exactCentsAtomicPeriodReplayAndDeleteCas() = runBlocking {
        val suffix = System.currentTimeMillis() + 202L
        val aliceResult = auth.createUserWithEmailAndPassword("alice_inc_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        val initRes = repository.ensureWorkspaceInitialized(aliceUid)
        assertTrue("Workspace init failed: ${initRes.exceptionOrNull()}", initRes.isSuccess)

        val stableIncomeId = "inc_stable_$suffix"
        val recordedAtMs = 1_735_200_000_000L
        val saveRes = repository.addIncomeWithPeriod(
            userId = aliceUid,
            amount = 1234.56,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "أسبوع حالي",
            cycleStartLabel = "1 يناير",
            source = "راتب",
            recordedAtMs = recordedAtMs,
            pendingIncomeId = stableIncomeId,
        )
        assertTrue("Income save failed: ${saveRes.exceptionOrNull()}", saveRes.isSuccess)
        val outcome = saveRes.getOrThrow()
        assertTrue(outcome is IncomeSaveOutcome.FullSuccess)
        assertEquals(stableIncomeId, (outcome as IncomeSaveOutcome.FullSuccess).incomeId)

        // Exact replay produces zero duplicates
        val replayRes = repository.addIncomeWithPeriod(
            userId = aliceUid,
            amount = 1234.56,
            periodType = CyclePeriod.WEEKLY,
            cycleLabel = "أسبوع حالي",
            cycleStartLabel = "1 يناير",
            source = "راتب",
            recordedAtMs = recordedAtMs,
            pendingIncomeId = stableIncomeId,
        )
        assertTrue(replayRes.isSuccess)
        val serverIncomes = firestore.collection("users").document(aliceUid)
            .collection("incomes").get(Source.SERVER).await()
        assertEquals(1, serverIncomes.size())
        assertEquals(1234.56, serverIncomes.documents.first().getDouble("amount") ?: 0.0, 0.0001)

        val profileSnap = firestore.collection("users").document(aliceUid).get(Source.SERVER).await()
        assertEquals("WEEKLY", profileSnap.getString("selectedPeriod"))

        // CAS delete succeeds for exact matching target
        val deleteRes = repository.deleteIncome(
            userId = aliceUid,
            incomeId = stableIncomeId,
            expectedTarget = IncomeDeleteTarget(
                incomeId = stableIncomeId,
                amountMinor = 123456L,
                periodType = CyclePeriod.WEEKLY,
                recordedAtMs = recordedAtMs,
                cycleLabel = "أسبوع حالي",
            ),
        )
        assertTrue("Income CAS delete failed: ${deleteRes.exceptionOrNull()}", deleteRes.isSuccess)
        val afterDelete = firestore.collection("users").document(aliceUid)
            .collection("incomes").get(Source.SERVER).await()
        assertEquals(0, afterDelete.size())
    }

    @Test
    fun legacyV1Coexistence_privilegedEmulatorSeedReadOnlyCasUpgradeAndStaleDelete() = runBlocking {
        val suffix = System.currentTimeMillis() + 303L
        val aliceResult = auth.createUserWithEmailAndPassword("alice_v1_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        val v1UpgradeId = "legacy_upgrade_$suffix"
        val v1DeleteId = "legacy_delete_$suffix"
        val dateMs = 1_734_000_000_000L

        // Seed two legacy V1 invoices exclusively via local emulator admin REST API
        seedLegacyV1InvoiceViaLocalEmulatorAdmin(aliceUid, v1UpgradeId, "فاتورة قديمة للترقية", 75.50, dateMs)
        seedLegacyV1InvoiceViaLocalEmulatorAdmin(aliceUid, v1DeleteId, "فاتورة قديمة للحذف", 40.25, dateMs)

        // 1. Read-only coexistence observes LEGACY_V1 without silent rewrite
        val observed = repository.observeInvoices(aliceUid).first()
        val legacyUpgrade = observed.first { it.id == v1UpgradeId }
        val legacyDelete = observed.first { it.id == v1DeleteId }
        assertEquals(InvoiceStorageFormat.LEGACY_V1, legacyUpgrade.storageFormat)
        assertEquals(7550L, legacyUpgrade.amountMinor)
        assertEquals(InvoiceStorageFormat.LEGACY_V1, legacyDelete.storageFormat)
        assertEquals(4025L, legacyDelete.amountMinor)

        // 2. Stale legacy delete with wrong fingerprint MUST fail CAS conflict
        val staleDeleteBase = legacyDelete.toEditBase().copy(legacyFingerprint = "0000_stale_fingerprint")
        val staleDeleteRes = repository.deleteInvoice(aliceUid, v1DeleteId, editBase = staleDeleteBase)
        assertTrue(staleDeleteRes.isFailure)
        assertTrue(staleDeleteRes.exceptionOrNull() is InvoiceConflictException)

        // 3. Valid legacy CAS delete removes unmodified V1 doc
        val validDeleteRes = repository.deleteInvoice(aliceUid, v1DeleteId, editBase = legacyDelete.toEditBase())
        assertTrue("Valid legacy CAS delete failed: ${validDeleteRes.exceptionOrNull()}", validDeleteRes.isSuccess)
        val deletedDoc = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(v1DeleteId).get(Source.SERVER).await()
        assertFalse(deletedDoc.exists())

        // 4. Explicit CAS upgrade V1 -> V2 on edit atomically writes V2 parent + lineItems
        val upgradedRows = buildRows(2, "محدّث")
        val upgradedSum = upgradedRows.sumOf { it.lineTotalMinor!! }
        val upgradeRes = repository.updateInvoice(
            userId = aliceUid,
            invoiceId = v1UpgradeId,
            title = InvoiceDraftLogic.deriveInvoiceTitle(upgradedRows.map { it.name }),
            amount = InvoiceDraftLogic.minorUnitsToDouble(upgradedSum),
            categories = upgradedRows.map { InvoiceCategory.fromWire(it.category) }.distinct(),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = "ترقية صريحة",
            lineItems = upgradedRows,
            invoiceDateMs = dateMs,
            editBase = legacyUpgrade.toEditBase(),
        )
        assertTrue("V1->V2 upgrade failed: ${upgradeRes.exceptionOrNull()}", upgradeRes.isSuccess)

        val upgradedParent = firestore.collection("users").document(aliceUid)
            .collection("invoices").document(v1UpgradeId).get(Source.SERVER).await()
        assertEquals(2L, upgradedParent.getLong("schemaVersion"))
        assertEquals(1L, upgradedParent.getLong("revision"))
        assertEquals("ACTIVE", upgradedParent.getString("state"))
    }

    @Test
    fun historicalGuestTransferIncome_preservesTargetAccountSelectedPeriod() = runBlocking {
        val suffix = System.currentTimeMillis() + 404L
        val aliceResult = auth.createUserWithEmailAndPassword("alice_hist_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        // Active account preference is WEEKLY
        val periodRes = repository.updateSelectedPeriod(aliceUid, CyclePeriod.WEEKLY)
        assertTrue(periodRes.isSuccess)

        // Transfer an older historical MONTHLY Guest income without overwriting selectedPeriod
        val historicalId = "tr_inc_hist_$suffix"
        val historicalTs = 1_730_000_000_000L
        val histRes = repository.addHistoricalIncomeOnly(
            userId = aliceUid,
            amount = 1000.0,
            periodType = CyclePeriod.MONTHLY,
            cycleLabel = "دورة تاريخية",
            cycleStartLabel = "1 تشرين الثاني",
            source = "ضيف",
            recordedAtMs = historicalTs,
            pendingIncomeId = historicalId,
        )
        assertTrue("Historical income write failed: ${histRes.exceptionOrNull()}", histRes.isSuccess)

        // Verify income exists AND target account selectedPeriod remains WEEKLY
        val incomeDoc = firestore.collection("users").document(aliceUid)
            .collection("incomes").document(historicalId).get(Source.SERVER).await()
        assertTrue(incomeDoc.exists())
        assertEquals(1000.0, incomeDoc.getDouble("amount") ?: 0.0, 0.001)
        assertEquals("MONTHLY", incomeDoc.getString("periodType"))

        val profileDoc = firestore.collection("users").document(aliceUid)
            .get(Source.SERVER).await()
        assertEquals("WEEKLY", profileDoc.getString("selectedPeriod"))
    }
}
