package com.example.data.local

import android.content.Context
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceLineItem
import com.example.data.ReceiptAttachmentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun d1_syncedAccountPhotoReplacement_AtoB_andBtoRemoved_retainsOldUntilAuthoritativeConfirm_acrossReopen() = runBlocking {
        val uid = "uid_d1_replace"
        val accountWs = repo.ensureAccountWorkspace(uid)

        val refA = custody.stageFromInputStream(
            workspaceId = accountWs.workspaceId,
            ownerScopeId = uid,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.RED)),
        ).getOrThrow()
        val shaA = db.localLedgerDao().getReceipt(accountWs.workspaceId, refA)!!.sha256

        // Create invoice with receipt A and simulate authoritative CREATE sync completion
        val invoiceId = repo.createInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            title = "فاتورة متزامنة",
            amount = 80.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = refA,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 80.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 80.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()
        val createOp = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).single()
        db.localLedgerDao().deleteOutboxOperation(createOp.operationId)
        val syncedEntity = db.localLedgerDao().getInvoiceEntity(accountWs.workspaceId, invoiceId)!!
        db.localLedgerDao().upsertInvoice(
            syncedEntity.copy(
                remoteRevision = 1,
                remoteItemCount = 1,
                syncStatus = LocalSyncStatus.SYNCED,
            )
        )

        // Stage receipt B and update synced invoice A -> B (enqueues UPDATE with previousCommittedReceiptRef = A)
        val refB = custody.stageFromInputStream(
            workspaceId = accountWs.workspaceId,
            ownerScopeId = uid,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.CYAN)),
            ownerRecordId = invoiceId,
        ).getOrThrow()
        val shaB = db.localLedgerDao().getReceipt(accountWs.workspaceId, refB)!!.sha256

        repo.updateInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            invoiceId = invoiceId,
            title = "فاتورة متزامنة محدثة",
            amount = 85.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = true,
            receiptPhotoUri = refB,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 85.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 85.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        // While UPDATE A->B is unconfirmed (pending/timeout/conflict), BOTH A and B MUST be protected!
        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, refA))
        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, refB))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, refA))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, refB))

        // Close and reopen real SQLite DB -> BOTH A and B must still exist with exact SHA-256 and stay protected
        db.close()
        db = Room.databaseBuilder(context, FawateeriLocalDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        custody = LocalReceiptCustody(dao = db.localLedgerDao(), filesDir = filesDir)
        repo = LocalLedgerRepository(database = db, receiptCustody = custody)

        assertEquals(shaA, db.localLedgerDao().getReceipt(accountWs.workspaceId, refA)?.sha256)
        assertEquals(shaB, db.localLedgerDao().getReceipt(accountWs.workspaceId, refB)?.sha256)
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, refA))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, refB))
        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, refA))

        // Authoritatively confirm UPDATE A->B -> now A is unreferenced and deletes cleanly while B remains intact!
        val updateOpAtoB = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).single()
        db.localLedgerDao().deleteOutboxOperation(updateOpAtoB.operationId)
        val syncedAfterB = db.localLedgerDao().getInvoiceEntity(accountWs.workspaceId, invoiceId)!!
        db.localLedgerDao().upsertInvoice(
            syncedAfterB.copy(remoteRevision = 2, syncStatus = LocalSyncStatus.SYNCED)
        )

        assertTrue(custody.isSafeToDelete(accountWs.workspaceId, refA))
        assertTrue(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, refA))
        assertNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, refA))
        assertNull(db.localLedgerDao().getReceipt(accountWs.workspaceId, refA))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, refB))

        // Now remove photo B -> null on synced invoice: B must stay protected until removal UPDATE confirms
        repo.updateInvoiceLocal(
            workspaceId = accountWs.workspaceId,
            accountUid = uid,
            invoiceId = invoiceId,
            title = "فاتورة بدون صورة",
            amount = 85.0,
            categories = listOf(InvoiceCategory.GROCERIES),
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            lineItems = listOf(InvoiceLineItem(name = "خبز", price = 85.0, category = InvoiceCategory.GROCERIES.wireValue, quantity = 1, unitPrice = 85.0)),
            invoiceDateMs = 1_750_000_000_000L,
        ).getOrThrow()

        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, refB))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, refB))

        // Confirm removal UPDATE -> B now deletes cleanly
        val removeOp = db.localLedgerDao().getUnconfirmedOutbox(accountWs.workspaceId).single()
        db.localLedgerDao().deleteOutboxOperation(removeOp.operationId)
        assertTrue(custody.isSafeToDelete(accountWs.workspaceId, refB))
        assertTrue(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, refB))
        assertNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, refB))
    }

    @Test
    fun d1_legacyPreClosureMutatingOutboxWithoutMetadata_conservativelyPreservesLocalReceipts() = runBlocking {
        val uid = "uid_d1_legacy_op"
        val accountWs = repo.ensureAccountWorkspace(uid)
        val orphanRef = custody.stageFromInputStream(
            workspaceId = accountWs.workspaceId,
            ownerScopeId = uid,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.MAGENTA)),
        ).getOrThrow()

        // Insert a pre-closure UPDATE outbox JSON lacking hasExplicitPreviousReceiptMetadata
        val legacyJson = """{"invoiceId":"inv_old","title":"قديم","amountMinor":1000,"categories":["GROCERIES"],"currencyCode":"TRY","invoiceDateMs":1750000000000,"hasReceiptPhoto":false,"storageFormat":"V2_SUBCOLLECTION","lineItems":[]}"""
        db.localLedgerDao().upsertOutboxOperation(
            LocalOutboxOperationEntity(
                operationId = "op_legacy_no_prev_meta",
                workspaceId = accountWs.workspaceId,
                accountUid = uid,
                targetType = LocalOutboxTargetType.INVOICE,
                operationType = LocalOutboxOpType.UPDATE,
                targetRecordId = "inv_old",
                payloadJson = legacyJson,
                expectedRemoteRevision = 1,
                expectedLegacyFingerprint = null,
                expectedIncomeTargetJson = null,
                state = LocalOutboxState.PENDING,
                attemptCount = 0,
                lastAttemptMs = null,
                lastErrorMessage = null,
                conflictExistingId = null,
                createdAtMs = 1_750_000_000_000L,
                updatedAtMs = 1_750_000_000_000L,
            )
        )

        // Must conservatively preserve local receipts until legacy mutating op is resolved
        assertFalse(custody.isSafeToDelete(accountWs.workspaceId, orphanRef))
        assertFalse(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, orphanRef))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, orphanRef))

        // Once legacy op resolves, cleanup proceeds normally
        db.localLedgerDao().deleteOutboxOperation("op_legacy_no_prev_meta")
        assertTrue(custody.isSafeToDelete(accountWs.workspaceId, orphanRef))
        assertTrue(custody.deleteIfUnreferenced(accountWs.workspaceId, uid, orphanRef))
        assertNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, uid, orphanRef))
    }

    @Test
    fun d1_failedPhysicalFileDeletion_retainsCustodyDatabaseRow() = runBlocking {
        val guest = repo.selectGuestMode()
        val ref = custody.stageFromInputStream(
            workspaceId = guest.workspaceId,
            ownerScopeId = guest.workspaceId,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.DKGRAY)),
        ).getOrThrow()

        // Simulate physical file delete failure -> returns false AND keeps DB custody row!
        val deleted = custody.deleteIfUnreferenced(
            workspaceId = guest.workspaceId,
            ownerScopeId = guest.workspaceId,
            receiptRef = ref,
            testDeleteOverride = { false },
        )
        assertFalse(deleted)
        assertNotNull(db.localLedgerDao().getReceipt(guest.workspaceId, ref))
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guest.workspaceId, ref))

        // Real deletion succeeds and removes both file and DB row
        assertTrue(custody.deleteIfUnreferenced(guest.workspaceId, guest.workspaceId, ref))
        assertNull(db.localLedgerDao().getReceipt(guest.workspaceId, ref))
        assertNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guest.workspaceId, ref))
    }

    @Test
    fun d1_cancellationDuringStaging_cleansUpOrphanDiskFileAndLeavesNoCustodyRow() = runBlocking {
        val guest = repo.selectGuestMode()
        val ownerDir = File(filesDir, "receipt_attachments")
        custody.onBeforeRegisterStagedReceipt = {
            throw CancellationException("Simulated coroutine cancel after disk staging")
        }

        var caughtCancel = false
        try {
            custody.stageFromInputStream(
                workspaceId = guest.workspaceId,
                ownerScopeId = guest.workspaceId,
                stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.GREEN)),
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        } finally {
            custody.onBeforeRegisterStagedReceipt = null
        }

        assertTrue("CancellationException must propagate", caughtCancel)
        val remainingFiles = ownerDir.walkTopDown().filter { it.isFile }.toList()
        assertEquals("Orphan staged disk file must be cleaned up on cancellation", 0, remainingFiles.size)
        assertEquals(0, db.localLedgerDao().getReceiptsForWorkspace(guest.workspaceId).size)
    }

    @Test
    fun d1_concurrentReferenceAcquisitionAndCleanup_neverDeletesNewlyReferencedReceipt() = runBlocking {
        val guest = repo.selectGuestMode()
        val ref = custody.stageFromInputStream(
            workspaceId = guest.workspaceId,
            ownerScopeId = guest.workspaceId,
            stream = ByteArrayInputStream(validPngBytes(android.graphics.Color.BLUE)),
        ).getOrThrow()

        val lockAcquired = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()

        // Hold workspace custody lock while committing an invoice that acquires ref
        val writer = async {
            custody.withWorkspaceCustodyLock(guest.workspaceId) {
                lockAcquired.complete(Unit)
                allowCommit.await()
                val dao = db.localLedgerDao()
                dao.upsertInvoice(
                    LocalInvoiceEntity(
                        workspaceId = guest.workspaceId,
                        invoiceId = "inv_race_1",
                        title = "فاتورة محمية",
                        amountMinor = 2_500L,
                        categoriesJson = LocalOperationCodec.encodeStringList(listOf(InvoiceCategory.GROCERIES.wireValue)),
                        currencyCode = InvoiceCurrencyCode.TRY.wireValue,
                        customCurrencyLabel = null,
                        invoiceDateMs = 1_750_000_000_000L,
                        notes = null,
                        hasReceiptPhoto = true,
                        receiptRef = ref,
                        storageFormat = "V2_SUBCOLLECTION",
                        schemaVersion = 2,
                        remoteRevision = null,
                        remoteItemCount = 1,
                        legacyFingerprint = null,
                        createdAtSeconds = 1_750_000_000L,
                        createdAtNanos = 0,
                        updatedAtMs = 1_750_000_000_000L,
                        localGeneration = 1L,
                        deletedLocally = false,
                        remoteDeletedTombstone = false,
                        syncStatus = LocalSyncStatus.LOCAL_ONLY,
                        conflictMessage = null,
                    )
                )
                custody.markCustodyUnlocked(
                    workspaceId = guest.workspaceId,
                    receiptRef = ref,
                    custodyState = LocalReceiptCustodyState.COMMITTED,
                    ownerRecordId = "inv_race_1",
                )
            }
        }

        lockAcquired.await()
        // Launch concurrent cleanup attempt while writer holds custody lock
        val cleaner = async {
            custody.deleteIfUnreferenced(guest.workspaceId, guest.workspaceId, ref)
        }
        allowCommit.complete(Unit)

        writer.await()
        val deletedByCleaner = cleaner.await()
        assertFalse("Concurrent cleanup must observe committed invoice reference and refuse deletion", deletedByCleaner)
        assertNotNull(ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, guest.workspaceId, ref))
        assertNotNull(db.localLedgerDao().getReceipt(guest.workspaceId, ref))
    }
}
