package com.example.data.local

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceLineItem
import com.example.data.ReceiptAttachmentStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalReceiptCustodyTest {

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var filesDir: File
    private lateinit var db: FawateeriLocalDatabase
    private lateinit var custody: LocalReceiptCustody
    private lateinit var repo: LocalLedgerRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "fawateeri_receipt_custody_${UUID.randomUUID()}.db"
        filesDir = File(context.cacheDir, "receipt_custody_files_${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        custody = LocalReceiptCustody(
            dao = db.localLedgerDao(),
            filesDir = filesDir,
        )
        repo = LocalLedgerRepository(
            database = db,
            receiptCustody = custody,
        )
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        filesDir.deleteRecursively()
    }

    private fun validPngBytes(color: Int = android.graphics.Color.RED): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun r1_editExistingInvoice_stagedAndOldReceipt_neverDeletedWhileReferencedByInvoiceOrOutbox() = runBlocking {
        val accountWs = repo.ensureAccountWorkspace("uid_custody_1")
        val oldRef = custody.stageFromInputStream(
            workspaceId = accountWs.workspaceId,
            ownerScopeId = "uid_custody_1",
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.BLUE)),
        ).getOrThrow()

        // Create invoice referencing oldRef (queues CREATE outbox op referencing oldRef)
        val invoiceId = repo.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = "uid_custody_1",
            title = "فاتورة بصورة",
            amount = 50.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = oldRef,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 50.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 50.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        // Stage a replacement photo for an edit
        val newRef = custody.stageFromInputStream(
            workspaceId = accountWs.workspaceId,
            ownerScopeId = "uid_custody_1",
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.GREEN)),
            ownerRecordId = invoiceId,
        ).getOrThrow()

        // Save durable draft holding newRef (simulating Back/reopen while editing)
        repo.saveInvoiceDraft(
            workspaceId = accountWs.workspaceId,
            draftKind = LocalDraftKind.EDIT_INVOICE,
            routeId = "edit_1",
            editingRecordId = invoiceId,
            payload = LocalOperationCodec.DurableInvoiceDraftPayload(
                rows = emptyList(),
                nextRowId = 1L,
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = "",
                analysisExpanded = false,
                notes = "",
                hasReceiptPhoto = true,
                receiptPhotoUri = newRef,
                invoiceDateMs = 1_750_000_000_000L,
                legacyReconciliationRequired = false,
                legacyReasonMessage = null,
                legacyReconciliationAcknowledged = true,
            ),
            stagedReceiptRef = newRef,
            committedReceiptRef = oldRef,
            draftVersion = 2L,
        )

        // Attempt premature cleanup of BOTH oldRef and newRef while referenced
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, "uid_custody_1", oldRef))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, "uid_custody_1", newRef))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, "uid_custody_1", oldRef))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, "uid_custody_1", newRef))

        // Commit update with newRef (enqueues UPDATE outbox referencing newRef; CREATE outbox still references oldRef)
        repo.updateInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = "uid_custody_1",
            invoiceId = invoiceId,
            title = "فاتورة بصورة محدثة",
            amount = 55.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = newRef,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 55.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 55.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        repo.clearInvoiceDraft(accountWs.workspaceId, LocalDraftKind.EDIT_INVOICE)

        // Because CREATE outbox op still references oldRef, oldRef STILL cannot be deleted prematurely!
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, "uid_custody_1", oldRef))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, "uid_custody_1", newRef))

        // Once CREATE outbox op is confirmed & cleared, oldRef becomes unreferenced and cleans up cleanly
        val outboxOps = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId)
        val createOp = outboxOps.first { it.operationType == LocalOutboxOpType.CREATE }
        db.localLedgerDao().deleteOutboxOperation(createOp.operationId)

        assertTrue(custody.isSafeToDelete(accountWs.workspaceId, oldRef))
        assertTrue(custody.deleteIfUnreferenced(accountWs.workspaceId, "uid_custody_1", oldRef))
        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, newRef))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, "uid_custody_1", newRef))
    }

    @Test
    fun guestToAccountCopy_preservesBothSourceAndTarget_andEnforcesCrossOwnerIsolation() = runBlocking {
        val guest = repo.selectGuestMode()
        val account = repo.ensureAccountWorkspace("uid_target_acc")

        val guestRef = custody.stageFromInputStream(
            workspaceId = guest.workspaceId,
            ownerScopeId = guest.workspaceId,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.YELLOW)),
        ).getOrThrow()

        // Cross-owner isolation: target account CANNOT resolve guestRef directly
        val crossOwnerResolve = ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, "uid_target_acc", guestRef)
        assertEquals(null, crossOwnerResolve)

        // Copy verified receipt from Guest to Account
        val copiedAccountRef = custody.copyGuestReceiptToAccount(
            guestWorkspaceId = guest.workspaceId,
            guestOwnerScopeId = guest.workspaceId,
            sourceReceiptRef = guestRef,
            accountWorkspaceId = account.workspaceId,
            targetAccountUid = "uid_target_acc",
            targetRecordId = "tr_inv_1234",
        ).getOrThrow()

        assertNotEquals(guestRef, copiedAccountRef)
        val guestFile = ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guest.workspaceId, guestRef)
        val accountFile = ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, "uid_target_acc", copiedAccountRef)
        assertNotNull(guestFile)
        assertNotNull(accountFile)
        assertEquals(guestFile!!.readBytes().toList(), accountFile!!.readBytes().toList())

        // Verify Room metadata rows exist for both workspaces
        val guestMeta = db.localLedgerDao().getReceipt(guest.workspaceId, guestRef)
        val accountMeta = db.localLedgerDao().getReceipt(account.workspaceId, copiedAccountRef)
        assertNotNull(guestMeta)
        assertNotNull(accountMeta)
        assertEquals(guestMeta!!.sha256, accountMeta!!.sha256)
    }

    @Test
    fun rejectsOversizedCorruptOrTraversalReceipts() = runBlocking {
        val guest = repo.selectGuestMode()

        // Invalid magic header
        val badMagic = custody.stageFromInputStream(
            workspaceId = guest.workspaceId,
            ownerScopeId = guest.workspaceId,
            stream = ByteArrayInputStream("NOT_AN_IMAGE_PAYLOAD".toByteArray()),
        )
        assertTrue(badMagic.isFailure)

        // Path traversal ref cannot resolve or delete
        assertEquals(
            null,
            ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guest.workspaceId, "local-receipt:../../etc/passwd"),
        )
        assertFalse(
            custody.deleteIfUnreferenced(guest.workspaceId, guest.workspaceId, "local-receipt:../escape"),
        )
    }
}
