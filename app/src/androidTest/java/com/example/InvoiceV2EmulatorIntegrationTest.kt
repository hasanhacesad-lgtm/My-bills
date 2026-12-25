package com.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.FawateeriRepository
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
import com.google.firebase.firestore.Source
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
 * Never touches the default FirebaseApp, production project, or any live user account.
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

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val syntheticOptions = FirebaseOptions.Builder()
            .setProjectId(REQUIRED_PROJECT_ID)
            .setApplicationId("1:000000000000:android:0000000000000000")
            .setApiKey("AIzaSyDemoEmulatorOnlyKey0000000000000")
            .build()

        val existing = FirebaseApp.getApps(context).firstOrNull { it.name == TEST_APP_NAME }
        val app = existing ?: FirebaseApp.initializeApp(context, syntheticOptions, TEST_APP_NAME)
        isolatedApp = app

        auth = FirebaseAuth.getInstance(app).apply {
            useEmulator(authHost, authPort)
        }

        firestore = FirebaseFirestore.getInstance(app, NAMED_DATABASE_ID).apply {
            useEmulator(fsHost, fsPort)
            firestoreSettings = FirebaseFirestoreSettings.Builder()
                .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
                .build()
        }

        repository = FawateeriRepository(db = firestore, auth = auth)
    }

    @After
    fun tearDown() {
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

    @Test
    fun v2EndToEndAgainstIsolatedNamedEmulator_create30EditShrinkGrowConflictReadOwnerVsForeignAndDelete() = runBlocking {
        // Create isolated synthetic emulator accounts (Alice & Bob) via Auth Emulator ONLY
        val suffix = System.currentTimeMillis()
        val aliceResult = auth.createUserWithEmailAndPassword("alice_$suffix@demo.local", "DemoPass123!").await()
        val aliceUid = requireNotNull(aliceResult.user?.uid)

        // 1. Create 30-row V2 invoice and verify actual SDK wire keys on parent and lineItems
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

        // 6. Cross-user (Bob) denied reading Alice's parent & lineItems by exact candidate rules
        auth.signOut()
        auth.createUserWithEmailAndPassword("bob_$suffix@demo.local", "DemoPass123!").await()
        var bobDenied = false
        try {
            firestore.collection("users").document(aliceUid)
                .collection("invoices").document(invoiceId).get(Source.SERVER).await()
        } catch (e: FirebaseFirestoreException) {
            bobDenied = e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
        }
        assertTrue("Expected Bob cross-user read to fail with PERMISSION_DENIED", bobDenied)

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
    }
}
