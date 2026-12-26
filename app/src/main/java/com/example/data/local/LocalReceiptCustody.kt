package com.example.data.local

import android.content.Context
import android.net.Uri
import com.example.data.ReceiptAttachmentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Room-backed custody manager for on-device receipt image files (R1 / R-D).
 *
 * Guarantees:
 * - All disk IO runs strictly off the main thread (`Dispatchers.IO`).
 * - Receipt files remain strictly local on-device and scoped per workspace owner
 *   (Guest workspace ID vs Account UID).
 * - Reference acquisition and release/cleanup are coordinated per workspace via scoped
 *   mutexes + single-transaction Room checks so concurrent staging/writes and cleanup
 *   never race to delete a newly referenced receipt.
 * - Uses exact parsed JSON references (never loose substring matching) for unconfirmed
 *   outbox payloads, preserving both prior committed and new receipts until authoritative
 *   resolution (and conservatively preserving legacy ops lacking prior-receipt metadata).
 * - Never removes custody tracking rows if physical file deletion fails.
 * - Cross-workspace Guest -> Account copy verifies bytes & SHA-256 and keeps the source intact.
 */
class LocalReceiptCustody(
    private val dao: LocalLedgerDao,
    private val filesDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val workspaceMutexes = ConcurrentHashMap<String, Mutex>()

    internal fun mutexFor(workspaceId: String): Mutex =
        workspaceMutexes.computeIfAbsent(workspaceId) { Mutex() }

    /**
     * Executes [block] inside the scoped custody mutex for [workspaceId] so callers acquiring
     * or updating durable receipt references synchronize atomically with cleanup paths.
     */
    internal suspend fun <T> withWorkspaceCustodyLock(
        workspaceId: String,
        block: suspend () -> T,
    ): T = mutexFor(workspaceId).withLock { block() }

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

        registerStagedReceiptOrCleanup(
            workspaceId = workspaceId,
            ownerScopeId = ownerScopeId,
            staged = staged,
            custodyState = LocalReceiptCustodyState.STAGED,
            ownerRecordId = ownerRecordId,
        )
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

        registerStagedReceiptOrCleanup(
            workspaceId = workspaceId,
            ownerScopeId = ownerScopeId,
            staged = staged,
            custodyState = LocalReceiptCustodyState.STAGED,
            ownerRecordId = ownerRecordId,
        )
    }

    internal var onBeforeRegisterStagedReceipt: (suspend () -> Unit)? = null

    private suspend fun registerStagedReceiptOrCleanup(
        workspaceId: String,
        ownerScopeId: String,
        staged: ReceiptAttachmentStore.StagedReceiptMetadata,
        custodyState: String,
        ownerRecordId: String?,
    ): Result<String> {
        return try {
            onBeforeRegisterStagedReceipt?.invoke()
            mutexFor(workspaceId).withLock {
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
                        custodyState = custodyState,
                        ownerRecordId = ownerRecordId,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                )
            }
            Result.success(staged.opaqueRef)
        } catch (t: Throwable) {
            withContext(NonCancellable + ioDispatcher) {
                ReceiptAttachmentStore.deleteLocalReceiptIfOwned(
                    filesDir = filesDir,
                    uid = ownerScopeId,
                    rawRef = staged.opaqueRef,
                )
            }
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    internal suspend fun markCustodyUnlocked(
        workspaceId: String,
        receiptRef: String?,
        custodyState: String,
        ownerRecordId: String?,
    ) {
        if (receiptRef.isNullOrBlank() || !ReceiptAttachmentStore.isLocalReceiptRef(receiptRef)) return
        val trimmed = receiptRef.trim()
        val existing = dao.getReceipt(workspaceId, trimmed)
        val now = clockMs()
        if (existing != null) {
            dao.updateReceiptCustody(
                workspaceId = workspaceId,
                receiptRef = trimmed,
                custodyState = custodyState,
                ownerRecordId = ownerRecordId,
                updatedAtMs = now,
            )
        }
    }

    suspend fun markCustody(
        workspaceId: String,
        receiptRef: String?,
        custodyState: String,
        ownerRecordId: String?,
    ) = withContext(ioDispatcher) {
        if (receiptRef.isNullOrBlank() || !ReceiptAttachmentStore.isLocalReceiptRef(receiptRef)) return@withContext
        mutexFor(workspaceId).withLock {
            markCustodyUnlocked(
                workspaceId = workspaceId,
                receiptRef = receiptRef,
                custodyState = custodyState,
                ownerRecordId = ownerRecordId,
            )
        }
    }

    private fun evaluateSafeToDelete(
        trimmedRef: String,
        bundle: LocalReceiptRefCheckBundle,
        additionalProtectedRefs: Set<String>,
    ): Boolean {
        if (trimmedRef in additionalProtectedRefs) return false
        if (bundle.invoiceCount > 0) return false
        if (bundle.draftCount > 0) return false
        if (bundle.transferCount > 0) return false
        for (op in bundle.unconfirmedInvoiceOutbox) {
            val extracted = LocalOperationCodec.extractReferencedReceiptRefs(op)
            if (extracted.referencesExact(trimmedRef)) {
                return false
            }
            // Conservatively preserve local files when a legacy pre-closure mutating invoice outbox
            // op lacks explicit previousCommittedReceiptRef metadata until that op is resolved.
            if (extracted.isLegacyWithoutPreviousReceiptMetadata) {
                return false
            }
        }
        return true
    }

    /**
     * Returns true ONLY if zero invoices, drafts, unconfirmed outbox operations (exact JSON ref
     * and prior committed ref), and transfer rows still reference [receiptRef] in [workspaceId].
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
        mutexFor(workspaceId).withLock {
            val bundle = dao.readReceiptRefCheckAtomically(workspaceId, trimmed)
            evaluateSafeToDelete(trimmed, bundle, additionalProtectedRefs)
        }
    }

    /**
     * Safely deletes an owned local receipt file ONLY when completely unreferenced in Room
     * across committed invoices, drafts, unconfirmed outbox operations (both new and prior
     * committed refs), and transfer journals.
     *
     * Never removes the custody DB row if physical deletion fails.
     */
    suspend fun deleteIfUnreferenced(
        workspaceId: String,
        ownerScopeId: String,
        receiptRef: String?,
        additionalProtectedRefs: Set<String> = emptySet(),
        testDeleteOverride: ((File) -> Boolean)? = null,
    ): Boolean = withContext(ioDispatcher) {
        val trimmed = receiptRef?.trim().orEmpty()
        if (trimmed.isEmpty() || !ReceiptAttachmentStore.isLocalReceiptRef(trimmed)) return@withContext false
        if (!ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(trimmed, ownerScopeId)) {
            return@withContext false
        }

        mutexFor(workspaceId).withLock {
            val bundle = dao.readReceiptRefCheckAtomically(workspaceId, trimmed)
            if (!evaluateSafeToDelete(trimmed, bundle, additionalProtectedRefs)) {
                return@withLock false
            }

            val receiptMeta = bundle.receiptEntity
            val outcome = if (testDeleteOverride != null) {
                val ownedFile = ReceiptAttachmentStore.resolveOwnedLocalFile(filesDir, ownerScopeId, trimmed)
                when {
                    ownedFile == null -> ReceiptAttachmentStore.LocalReceiptDeleteOutcome.ALREADY_MISSING
                    testDeleteOverride(ownedFile) -> ReceiptAttachmentStore.LocalReceiptDeleteOutcome.DELETED
                    else -> ReceiptAttachmentStore.LocalReceiptDeleteOutcome.FAILED_IO
                }
            } else {
                ReceiptAttachmentStore.deleteLocalReceiptIfOwnedVerified(
                    filesDir = filesDir,
                    uid = ownerScopeId,
                    rawRef = trimmed,
                    expectedSha256 = receiptMeta?.sha256,
                    expectedSizeBytes = receiptMeta?.sizeBytes,
                )
            }

            when (outcome) {
                ReceiptAttachmentStore.LocalReceiptDeleteOutcome.DELETED -> {
                    dao.deleteReceiptRow(workspaceId, trimmed)
                    true
                }
                ReceiptAttachmentStore.LocalReceiptDeleteOutcome.ALREADY_MISSING -> {
                    dao.deleteReceiptRow(workspaceId, trimmed)
                    false
                }
                ReceiptAttachmentStore.LocalReceiptDeleteOutcome.FAILED_IO,
                ReceiptAttachmentStore.LocalReceiptDeleteOutcome.REJECTED_OWNERSHIP_OR_PATH -> {
                    // Preserve custody row honestly so failed deletion is never silently dropped.
                    false
                }
            }
        }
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

        val registered = registerStagedReceiptOrCleanup(
            workspaceId = accountWorkspaceId,
            ownerScopeId = targetAccountUid,
            staged = copied,
            custodyState = LocalReceiptCustodyState.HELD_BY_TRANSFER,
            ownerRecordId = targetRecordId,
        )
        if (registered.isFailure) return@withContext registered

        // Mark source guest receipt as held by transfer without altering guest file bytes
        markCustody(
            workspaceId = guestWorkspaceId,
            receiptRef = sourceReceiptRef,
            custodyState = LocalReceiptCustodyState.HELD_BY_TRANSFER,
            ownerRecordId = targetRecordId,
        )
        registered
    }
}
