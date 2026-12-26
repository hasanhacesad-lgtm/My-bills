package com.example.data.local

import android.content.Context
import android.net.Uri
import com.example.data.ReceiptAttachmentStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * Room-backed custody manager for on-device receipt image files (R1).
 *
 * Guarantees:
 * - All disk IO runs strictly off the main thread (`Dispatchers.IO`).
 * - Receipt files remain strictly local on-device and scoped per workspace owner
 *   (Guest workspace ID vs Account UID).
 * - Never deletes any local receipt bytes while ANY committed invoice, active draft,
 *   unconfirmed outbox operation, or guest-transfer item in that workspace still references it.
 * - Cross-workspace Guest -> Account copy verifies bytes & SHA-256 and keeps the source intact.
 */
class LocalReceiptCustody(
    private val dao: LocalLedgerDao,
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    suspend fun stagePickedImage(
        context: Context,
        workspaceId: String,
        ownerScopeId: String,
        sourceUri: Uri,
        ownerRecordId: String? = null,
    ): Result<String> = withContext(ioDispatcher) {
        val staged = ReceiptAttachmentStore.stagePickedImageWithMetadata(
            context = context,
            ownerScopeId = ownerScopeId,
            sourceUri = sourceUri,
        ).getOrElse { return@withContext Result.failure(it) }

        val now = clockMs()
        dao.upsertReceipt(
            LocalReceiptEntity(
                workspaceId = workspaceId,
                receiptRef = staged.opaqueRef,
                localId = staged.localId,
                relativePath = staged.relativePath,
                sha256 = staged.sha256,
                sizeBytes = staged.sizeBytes,
                mimeType = staged.mimeType,
                custodyState = LocalReceiptCustodyState.STAGED,
                ownerRecordId = ownerRecordId,
                createdAtMs = now,
                updatedAtMs = now,
            )
        )
        Result.success(staged.opaqueRef)
    }

    internal suspend fun stageFromInputStream(
        workspaceId: String,
        ownerScopeId: String,
        stream: InputStream,
        ownerRecordId: String? = null,
    ): Result<String> = withContext(ioDispatcher) {
        val staged = ReceiptAttachmentStore.stageFromInputStreamWithMetadata(
            filesDir = filesDir,
            ownerScopeId = ownerScopeId,
            stream = stream,
        ).getOrElse { return@withContext Result.failure(it) }

        val now = clockMs()
        dao.upsertReceipt(
            LocalReceiptEntity(
                workspaceId = workspaceId,
                receiptRef = staged.opaqueRef,
                localId = staged.localId,
                relativePath = staged.relativePath,
                sha256 = staged.sha256,
                sizeBytes = staged.sizeBytes,
                mimeType = staged.mimeType,
                custodyState = LocalReceiptCustodyState.STAGED,
                ownerRecordId = ownerRecordId,
                createdAtMs = now,
                updatedAtMs = now,
            )
        )
        Result.success(staged.opaqueRef)
    }

    suspend fun markCustody(
        workspaceId: String,
        receiptRef: String?,
        custodyState: String,
        ownerRecordId: String?,
    ) = withContext(ioDispatcher) {
        if (receiptRef.isNullOrBlank() || !ReceiptAttachmentStore.isLocalReceiptRef(receiptRef)) return@withContext
        val existing = dao.getReceipt(workspaceId, receiptRef)
        val now = clockMs()
        if (existing != null) {
            dao.updateReceiptCustody(
                workspaceId = workspaceId,
                receiptRef = receiptRef,
                custodyState = custodyState,
                ownerRecordId = ownerRecordId,
                updatedAtMs = now,
            )
        }
    }

    /**
     * Returns true ONLY if zero invoices, drafts, unconfirmed outbox items, and transfer rows
     * still reference [receiptRef] in [workspaceId].
     */
    suspend fun isSafeToDelete(
        workspaceId: String,
        receiptRef: String?,
        additionalProtectedRefs: Set<String> = emptySet(),
    ): Boolean = withContext(ioDispatcher) {
        if (receiptRef.isNullOrBlank() || !ReceiptAttachmentStore.isLocalReceiptRef(receiptRef)) {
            return@withContext false
        }
        val trimmed = receiptRef.trim()
        if (trimmed in additionalProtectedRefs) return@withContext false
        if (dao.countInvoicesReferencingReceipt(workspaceId, trimmed) > 0) return@withContext false
        if (dao.countDraftsReferencingReceipt(workspaceId, trimmed) > 0) return@withContext false
        if (dao.countActiveOutboxReferencingReceipt(workspaceId, trimmed) > 0) return@withContext false
        if (dao.countTransferItemsReferencingReceipt(workspaceId, trimmed) > 0) return@withContext false
        true
    }

    /**
     * Safely deletes an owned local receipt file ONLY when completely unreferenced in Room
     * across committed invoices, drafts, unconfirmed outbox operations, and transfer journals.
     */
    suspend fun deleteIfUnreferenced(
        workspaceId: String,
        ownerScopeId: String,
        receiptRef: String?,
        additionalProtectedRefs: Set<String> = emptySet(),
    ): Boolean = withContext(ioDispatcher) {
        val trimmed = receiptRef?.trim().orEmpty()
        if (trimmed.isEmpty() || !ReceiptAttachmentStore.isLocalReceiptRef(trimmed)) return@withContext false
        if (!isSafeToDelete(workspaceId, trimmed, additionalProtectedRefs)) {
            return@withContext false
        }
        val deleted = ReceiptAttachmentStore.deleteLocalReceiptIfOwned(
            filesDir = filesDir,
            uid = ownerScopeId,
            rawRef = trimmed,
        )
        dao.deleteReceiptRow(workspaceId, trimmed)
        deleted
    }

    /**
     * Copies a verified Guest receipt image into Account-owned local storage under a fresh
     * target-scoped opaque ref without ever modifying or deleting the Guest source file.
     */
    suspend fun copyGuestReceiptToAccount(
        guestWorkspaceId: String,
        guestOwnerScopeId: String,
        sourceReceiptRef: String,
        accountWorkspaceId: String,
        targetAccountUid: String,
        targetRecordId: String,
    ): Result<String> = withContext(ioDispatcher) {
        if (!ReceiptAttachmentStore.isLocalReceiptRef(sourceReceiptRef)) {
            return@withContext Result.failure(IllegalArgumentException("Only local-receipt references can be copied"))
        }
        val copied = ReceiptAttachmentStore.copyVerifiedReceiptToOwner(
            filesDir = filesDir,
            sourceOwnerScopeId = guestOwnerScopeId,
            sourceRef = sourceReceiptRef,
            targetOwnerScopeId = targetAccountUid,
        ).getOrElse { return@withContext Result.failure(it) }

        val now = clockMs()
        dao.upsertReceipt(
            LocalReceiptEntity(
                workspaceId = accountWorkspaceId,
                receiptRef = copied.opaqueRef,
                localId = copied.localId,
                relativePath = copied.relativePath,
                sha256 = copied.sha256,
                sizeBytes = copied.sizeBytes,
                mimeType = copied.mimeType,
                custodyState = LocalReceiptCustodyState.HELD_BY_TRANSFER,
                ownerRecordId = targetRecordId,
                createdAtMs = now,
                updatedAtMs = now,
            )
        )
        // Mark source guest receipt as held by transfer without altering guest file bytes
        markCustody(
            workspaceId = guestWorkspaceId,
            receiptRef = sourceReceiptRef,
            custodyState = LocalReceiptCustodyState.HELD_BY_TRANSFER,
            ownerRecordId = targetRecordId,
        )
        Result.success(copied.opaqueRef)
    }
}
