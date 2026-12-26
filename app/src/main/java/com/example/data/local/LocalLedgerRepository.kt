package com.example.data.local

import androidx.room.withTransaction
import com.example.data.CyclePeriod
import com.example.data.IncomeDeleteTarget
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceConflictException
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceEditBase
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceStorageFormat
import com.example.data.InvoiceV2Codec
import com.example.data.NormalizedLineIntent
import com.example.data.ReceiptAttachmentStore
import com.example.data.UserProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.security.SecureRandom

data class LocalWorkspaceSnapshot(
    val workspace: LocalWorkspaceEntity?,
    val invoices: List<Invoice>,
    val incomes: List<IncomeRecord>,
    val profile: UserProfile?,
    val unconfirmedOutbox: List<LocalOutboxOperationEntity>,
    val pendingSyncCount: Int,
    val conflictCount: Int,
) {
    val isGuest: Boolean
        get() = workspace?.workspaceType == LocalWorkspaceType.GUEST
}

/**
 * Canonical local-first repository backed by Room (`FawateeriLocalDatabase`).
 *
 * Guarantees:
 * - Guest workspaces are strictly local (`LOCAL_ONLY`, zero outbox operations, zero cloud calls).
 * - Account workspaces write domain records + immutable monotonically sequenced outbox operations
 *   atomically in a single Room SQLite transaction so offline mutations are immediately durable
 *   and survive same-ms clocks, clock rollback, and process restarts.
 * - Workspace snapshots are read atomically inside a single Room transaction via
 *   `InvalidationTracker.createFlow` so projections never mix records across concurrent commits.
 * - Reuses `InvoiceDraftLogic` and `InvoiceV2Codec` as the single monetary/validation engine.
 */
class LocalLedgerRepository(
    val database: FawateeriLocalDatabase,
    val receiptCustody: LocalReceiptCustody,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    val dao: LocalLedgerDao = database.localLedgerDao()

    private val secureRandom = SecureRandom()

    internal var onBeforePeriodOutboxEnqueueInTx: (() -> Unit)? = null

    companion object {
        fun accountWorkspaceId(accountUid: String): String = "acct_$accountUid"

        fun isGuestWorkspaceId(workspaceId: String): Boolean = workspaceId.startsWith("guest_")
    }

    private fun generateSecureHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return buildString(byteCount * 2) {
            for (b in bytes) {
                append(((b.toInt() and 0xFF) or 0x100).toString(16).substring(1))
            }
        }
    }

    fun generateLocalRecordId(prefix: String): String =
        "${prefix}_${generateSecureHex(10)}"

    internal fun generateSequencedOperationId(sequence: Long): String =
        "op_${sequence.toString().padStart(16, '0')}_${generateSecureHex(8)}"

    /**
     * Allocates the next strictly monotonic sequence number for [workspaceId] inside an active
     * Room transaction, persisted via `local_workspaces.localGeneration` so ordering survives
     * process restarts, same-ms clocks, and clock rollbacks without changing Room schema v1.
     */
    internal suspend fun nextMonotonicOutboxSequenceInTx(workspaceId: String, nowMs: Long): Long {
        val ws = dao.getWorkspace(workspaceId)
            ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
        val maxExistingOpSeq = dao.getAllOutboxOperationIds(workspaceId)
            .mapNotNull { LocalOperationCodec.extractOperationIdSequence(it) }
            .maxOrNull() ?: 0L
        val nextSeq = maxOf(ws.localGeneration, maxExistingOpSeq) + 1L
        dao.bumpWorkspaceGeneration(
            workspaceId = workspaceId,
            nextGeneration = nextSeq,
            updatedAtMs = nowMs,
        )
        return nextSeq
    }

    private fun validateWorkspaceAuthority(
        ws: LocalWorkspaceEntity,
        workspaceId: String,
        accountUid: String?,
    ): Boolean {
        require(ws.workspaceId == workspaceId) { "Workspace ID mismatch" }
        return when (ws.workspaceType) {
            LocalWorkspaceType.GUEST -> {
                require(isGuestWorkspaceId(workspaceId)) { "Guest workspace has invalid ID prefix" }
                require(accountUid.isNullOrBlank()) {
                    "Refusing Account UID '$accountUid' on Guest workspace '$workspaceId'"
                }
                false
            }
            LocalWorkspaceType.ACCOUNT -> {
                require(!isGuestWorkspaceId(workspaceId)) { "Account workspace cannot use Guest ID prefix" }
                require(!accountUid.isNullOrBlank()) {
                    "Authenticated Account UID required for Account workspace '$workspaceId'"
                }
                require(ws.accountUid == accountUid && workspaceId == accountWorkspaceId(accountUid)) {
                    "Cross-account workspace authority mismatch for '$workspaceId'"
                }
                true
            }
            else -> throw IllegalStateException("Unsupported workspace type: ${ws.workspaceType}")
        }
    }

    // ---- Workspace Mode & Provisioning ----

    suspend fun getOrInitWorkspaceChoice(): AppWorkspaceChoiceEntity = database.withTransaction {
        val existing = dao.getWorkspaceChoice()
        if (existing != null) return@withTransaction existing
        val now = clockMs()
        val guestId = "guest_${generateSecureHex(12)}"
        val created = AppWorkspaceChoiceEntity(
            singletonId = 1,
            activeMode = LocalWorkspaceMode.UNDECIDED,
            guestWorkspaceId = guestId,
            lastAccountUid = null,
            updatedAtMs = now,
        )
        dao.upsertWorkspaceChoice(created)
        ensureGuestWorkspace(guestId)
        created
    }

    fun observeWorkspaceChoice(): Flow<AppWorkspaceChoiceEntity?> = dao.observeWorkspaceChoice()

    suspend fun ensureGuestWorkspace(guestWorkspaceId: String): LocalWorkspaceEntity {
        require(isGuestWorkspaceId(guestWorkspaceId)) { "Guest workspace ID must start with guest_" }
        val existing = dao.getWorkspace(guestWorkspaceId)
        if (existing != null) return existing
        val now = clockMs()
        val created = LocalWorkspaceEntity(
            workspaceId = guestWorkspaceId,
            workspaceType = LocalWorkspaceType.GUEST,
            accountUid = null,
            selectedPeriod = CyclePeriod.MONTHLY.wireValue,
            seededDefaults = false,
            cloudCoverageState = LocalCloudCoverageState.LOCAL_ONLY,
            lastConfirmedSyncMs = null,
            localGeneration = 1L,
            updatedAtMs = now,
        )
        dao.upsertWorkspace(created)
        return created
    }

    suspend fun ensureAccountWorkspace(accountUid: String): LocalWorkspaceEntity {
        require(accountUid.isNotBlank()) { "Account UID must not be blank" }
        val wsId = accountWorkspaceId(accountUid)
        val existing = dao.getWorkspace(wsId)
        if (existing != null) return existing
        val now = clockMs()
        val created = LocalWorkspaceEntity(
            workspaceId = wsId,
            workspaceType = LocalWorkspaceType.ACCOUNT,
            accountUid = accountUid,
            selectedPeriod = CyclePeriod.MONTHLY.wireValue,
            seededDefaults = false,
            cloudCoverageState = LocalCloudCoverageState.COLD_UNKNOWN,
            lastConfirmedSyncMs = null,
            localGeneration = 1L,
            updatedAtMs = now,
        )
        dao.upsertWorkspace(created)
        return created
    }

    suspend fun selectGuestMode(): LocalWorkspaceEntity = database.withTransaction {
        val choice = getOrInitWorkspaceChoice()
        val guestWs = ensureGuestWorkspace(choice.guestWorkspaceId)
        dao.upsertWorkspaceChoice(
            choice.copy(
                activeMode = LocalWorkspaceMode.GUEST,
                updatedAtMs = clockMs(),
            )
        )
        guestWs
    }

    suspend fun selectAccountMode(accountUid: String): LocalWorkspaceEntity = database.withTransaction {
        val choice = getOrInitWorkspaceChoice()
        val accountWs = ensureAccountWorkspace(accountUid)
        dao.upsertWorkspaceChoice(
            choice.copy(
                activeMode = LocalWorkspaceMode.ACCOUNT,
                lastAccountUid = accountUid,
                updatedAtMs = clockMs(),
            )
        )
        accountWs
    }

    suspend fun setActiveModeAfterSignOut(returnToGuest: Boolean): AppWorkspaceChoiceEntity =
        database.withTransaction {
            val choice = getOrInitWorkspaceChoice()
            ensureGuestWorkspace(choice.guestWorkspaceId)
            val updated = choice.copy(
                activeMode = if (returnToGuest) LocalWorkspaceMode.GUEST else LocalWorkspaceMode.UNDECIDED,
                updatedAtMs = clockMs(),
            )
            dao.upsertWorkspaceChoice(updated)
            updated
        }

    // ---- Transaction-Consistent Snapshot Observation ----

    suspend fun readWorkspaceSnapshotAtomically(
        workspaceId: String,
        expectedAccountUid: String? = null,
    ): LocalWorkspaceSnapshot {
        val bundle = dao.readWorkspaceSnapshotAtomically(workspaceId)
        val workspace = bundle.workspace
        if (workspace != null && expectedAccountUid != null) {
            validateWorkspaceAuthority(workspace, workspaceId, expectedAccountUid)
        }
        val ownerId = workspace?.accountUid ?: workspaceId
        val invoices = bundle.invoicesWithItems.map { LocalLedgerMappers.toDomainInvoice(it, ownerId) }
        val incomes = bundle.incomes.map { LocalLedgerMappers.toDomainIncome(it, ownerId) }
        val profile = workspace?.let { LocalLedgerMappers.toDomainUserProfile(it) }
        val orderedOutbox = LocalOperationCodec.sortOutboxChronologically(bundle.unconfirmedOutbox)
        val pendingCount = orderedOutbox.count {
            it.state == LocalOutboxState.PENDING ||
                it.state == LocalOutboxState.IN_FLIGHT ||
                it.state == LocalOutboxState.AMBIGUOUS ||
                it.state == LocalOutboxState.PAUSED_AUTH
        }
        val conflictCount = orderedOutbox.count { it.state == LocalOutboxState.CONFLICT }
        return LocalWorkspaceSnapshot(
            workspace = workspace,
            invoices = invoices,
            incomes = incomes,
            profile = profile,
            unconfirmedOutbox = orderedOutbox,
            pendingSyncCount = pendingCount,
            conflictCount = conflictCount,
        )
    }

    fun observeWorkspaceSnapshot(workspaceId: String): Flow<LocalWorkspaceSnapshot> =
        database.invalidationTracker
            .createFlow(
                "local_workspaces",
                "local_invoices",
                "local_invoice_line_items",
                "local_incomes",
                "local_outbox_operations",
                emitInitialState = true,
            )
            .conflate()
            .map { readWorkspaceSnapshotAtomically(workspaceId) }
            .distinctUntilChanged()

    // ---- Atomic Local Invoice Mutations ----

    suspend fun createInvoiceLocal(
        workspaceId: String,
        accountUid: String?,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        explicitInvoiceId: String? = null,
    ): Result<String> {
        return try {
            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                title = title,
                amount = amount,
                categories = categories,
                lineItems = lineItems,
                currencyCode = currencyCode,
                customCurrencyLabel = customCurrencyLabel,
                invoiceDateMs = invoiceDateMs,
                hasReceiptPhoto = hasReceiptPhoto,
                receiptPhotoUri = receiptPhotoUri,
                notes = notes,
            )
            val validatedLines = InvoiceV2Codec.validateLineItemsForV2Write(validated.lineItems)
            val invoiceId = explicitInvoiceId?.takeIf { InvoiceV2Codec.isValidId(it) }
                ?: generateLocalRecordId("inv")

            receiptCustody.withWorkspaceCustodyLock(workspaceId) {
                database.withTransaction {
                    val ws = dao.getWorkspace(workspaceId)
                        ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                    val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                    val ownerScope = if (isAccount) accountUid!! else workspaceId

                    if (validated.receiptPhotoUri != null) {
                        require(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(validated.receiptPhotoUri, ownerScope)) {
                            "Receipt photo reference does not match active workspace owner"
                        }
                    }

                    val now = clockMs()
                    val syncStatus = if (isAccount) LocalSyncStatus.PENDING_SYNC else LocalSyncStatus.LOCAL_ONLY

                    val invoiceEntity = LocalInvoiceEntity(
                        workspaceId = workspaceId,
                        invoiceId = invoiceId,
                        title = validated.title,
                        amountMinor = validated.amountMinor,
                        categoriesJson = LocalOperationCodec.encodeStringList(validated.categories.map { it.wireValue }),
                        currencyCode = validated.currencyCode.wireValue,
                        customCurrencyLabel = validated.customCurrencyLabel,
                        invoiceDateMs = validated.invoiceDateMs,
                        notes = validated.notes,
                        hasReceiptPhoto = validated.hasReceiptPhoto,
                        receiptRef = validated.receiptPhotoUri,
                        storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION.name,
                        schemaVersion = InvoiceV2Codec.SCHEMA_VERSION_V2,
                        remoteRevision = null,
                        remoteItemCount = validatedLines.size,
                        legacyFingerprint = null,
                        createdAtSeconds = now / 1000L,
                        createdAtNanos = ((now % 1000L) * 1_000_000L).toInt(),
                        updatedAtMs = now,
                        localGeneration = 1L,
                        deletedLocally = false,
                        remoteDeletedTombstone = false,
                        syncStatus = syncStatus,
                        conflictMessage = null,
                    )

                    val lineEntities = validatedLines.mapIndexed { slot, line ->
                        LocalInvoiceLineItemEntity(
                            workspaceId = workspaceId,
                            invoiceId = invoiceId,
                            slot = slot,
                            name = line.name,
                            category = line.category.wireValue,
                            quantity = line.quantity,
                            unitPriceMinor = line.unitPriceMinor,
                            lineTotalMinor = line.lineTotalMinor,
                        )
                    }

                    val outboxOp = if (isAccount) {
                        val seq = nextMonotonicOutboxSequenceInTx(workspaceId, now)
                        val opPayload = LocalOperationCodec.InvoiceOperationPayload(
                            invoiceId = invoiceId,
                            title = validated.title,
                            amountMinor = validated.amountMinor,
                            categories = validated.categories.map { it.wireValue },
                            currencyCode = validated.currencyCode,
                            customCurrencyLabel = validated.customCurrencyLabel,
                            invoiceDateMs = validated.invoiceDateMs,
                            notes = validated.notes,
                            hasReceiptPhoto = validated.hasReceiptPhoto,
                            receiptRef = validated.receiptPhotoUri,
                            storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION,
                            baseRevision = null,
                            baseItemCount = null,
                            originalCreatedAtSeconds = null,
                            originalCreatedAtNanos = null,
                            legacyFingerprint = null,
                            lineItems = validatedLines.mapIndexed { slot, line ->
                                NormalizedLineIntent(
                                    slot = slot,
                                    name = line.name,
                                    category = line.category,
                                    quantity = line.quantity,
                                    unitPriceMinor = line.unitPriceMinor,
                                    lineTotalMinor = line.lineTotalMinor,
                                )
                            },
                            intentSeq = seq,
                            dependsOnOperationId = null,
                            previousCommittedReceiptRef = null,
                            previousCommittedReceiptSha256 = null,
                            targetLocalGeneration = 1L,
                            hasExplicitPreviousReceiptMetadata = true,
                        )
                        LocalOutboxOperationEntity(
                            operationId = generateSequencedOperationId(seq),
                            workspaceId = workspaceId,
                            accountUid = accountUid!!,
                            targetType = LocalOutboxTargetType.INVOICE,
                            operationType = LocalOutboxOpType.CREATE,
                            targetRecordId = invoiceId,
                            payloadJson = LocalOperationCodec.encodeInvoicePayload(opPayload),
                            expectedRemoteRevision = null,
                            expectedLegacyFingerprint = null,
                            expectedIncomeTargetJson = null,
                            state = LocalOutboxState.PENDING,
                            attemptCount = 0,
                            lastAttemptMs = null,
                            lastErrorMessage = null,
                            conflictExistingId = null,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                    } else {
                        null
                    }

                    dao.saveInvoiceWithOptionalOutbox(
                        invoice = invoiceEntity,
                        lineItems = lineEntities,
                        outboxOp = outboxOp,
                    )
                    if (validated.receiptPhotoUri != null) {
                        receiptCustody.markCustodyUnlocked(
                            workspaceId = workspaceId,
                            receiptRef = validated.receiptPhotoUri,
                            custodyState = if (isAccount) LocalReceiptCustodyState.HELD_BY_OUTBOX else LocalReceiptCustodyState.COMMITTED,
                            ownerRecordId = invoiceId,
                        )
                    }
                    dao.deleteDraft(workspaceId, LocalDraftKind.NEW_INVOICE)
                }
            }
            Result.success(invoiceId)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateInvoiceLocal(
        workspaceId: String,
        accountUid: String?,
        invoiceId: String,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
        currencyCode: InvoiceCurrencyCode = InvoiceCurrencyCode.TRY,
        customCurrencyLabel: String? = null,
        editBase: InvoiceEditBase? = null,
    ): Result<Unit> {
        return try {
            val validated = InvoiceDraftLogic.validateSnapshotForPersistence(
                title = title,
                amount = amount,
                categories = categories,
                lineItems = lineItems,
                currencyCode = currencyCode,
                customCurrencyLabel = customCurrencyLabel,
                invoiceDateMs = invoiceDateMs,
                hasReceiptPhoto = hasReceiptPhoto,
                receiptPhotoUri = receiptPhotoUri,
                notes = notes,
            )
            val validatedLines = InvoiceV2Codec.validateLineItemsForV2Write(validated.lineItems)

            var guestCleanupCandidate: Pair<String, String>? = null

            receiptCustody.withWorkspaceCustodyLock(workspaceId) {
                database.withTransaction {
                    val ws = dao.getWorkspace(workspaceId)
                        ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                    val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                    val ownerScope = if (isAccount) accountUid!! else workspaceId

                    val existing = dao.getInvoiceEntity(workspaceId, invoiceId)
                        ?: throw InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها")
                    if (existing.deletedLocally || existing.remoteDeletedTombstone) {
                        throw InvoiceConflictException("تم حذف هذه الفاتورة مسبقاً ولا يمكن تعديلها")
                    }

                    if (validated.receiptPhotoUri != null) {
                        require(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(validated.receiptPhotoUri, ownerScope)) {
                            "Receipt photo reference does not match active workspace owner"
                        }
                    }

                    val now = clockMs()
                    val prevReceiptRef = existing.receiptRef
                    val existingFormat = runCatching { InvoiceStorageFormat.valueOf(existing.storageFormat) }
                        .getOrDefault(InvoiceStorageFormat.V2_SUBCOLLECTION)
                    val isLegacyUpgrade = existingFormat == InvoiceStorageFormat.LEGACY_V1
                    val syncStatus = if (isAccount) LocalSyncStatus.PENDING_SYNC else LocalSyncStatus.LOCAL_ONLY
                    val nextLocalGen = existing.localGeneration + 1L

                    val updatedEntity = existing.copy(
                        title = validated.title,
                        amountMinor = validated.amountMinor,
                        categoriesJson = LocalOperationCodec.encodeStringList(validated.categories.map { it.wireValue }),
                        currencyCode = validated.currencyCode.wireValue,
                        customCurrencyLabel = validated.customCurrencyLabel,
                        invoiceDateMs = validated.invoiceDateMs,
                        notes = validated.notes,
                        hasReceiptPhoto = validated.hasReceiptPhoto,
                        receiptRef = validated.receiptPhotoUri,
                        storageFormat = InvoiceStorageFormat.V2_SUBCOLLECTION.name,
                        schemaVersion = InvoiceV2Codec.SCHEMA_VERSION_V2,
                        remoteItemCount = validatedLines.size,
                        updatedAtMs = now,
                        localGeneration = nextLocalGen,
                        syncStatus = syncStatus,
                        conflictMessage = null,
                    )

                    val lineEntities = validatedLines.mapIndexed { slot, line ->
                        LocalInvoiceLineItemEntity(
                            workspaceId = workspaceId,
                            invoiceId = invoiceId,
                            slot = slot,
                            name = line.name,
                            category = line.category.wireValue,
                            quantity = line.quantity,
                            unitPriceMinor = line.unitPriceMinor,
                            lineTotalMinor = line.lineTotalMinor,
                        )
                    }

                    val outboxOp = if (isAccount) {
                        val existingOutbox = LocalOperationCodec.sortOutboxChronologically(
                            dao.getUnconfirmedOutboxForRecord(
                                workspaceId = workspaceId,
                                targetType = LocalOutboxTargetType.INVOICE,
                                targetRecordId = invoiceId,
                            )
                        )
                        val predecessorOp = existingOutbox.lastOrNull()
                        val seq = nextMonotonicOutboxSequenceInTx(workspaceId, now)
                        val baseRev = if (predecessorOp != null) {
                            null
                        } else {
                            editBase?.baseRevision ?: existing.remoteRevision
                        }
                        val baseItemCount = editBase?.baseItemCount ?: existing.remoteItemCount
                        val baseLegacyFp = if (predecessorOp != null) {
                            null
                        } else {
                            editBase?.legacyFingerprint ?: existing.legacyFingerprint
                        }
                        val prevReceiptMeta = if (prevReceiptRef != null &&
                            prevReceiptRef != validated.receiptPhotoUri &&
                            (existing.remoteRevision != null || existing.syncStatus == LocalSyncStatus.SYNCED)
                        ) {
                            dao.getReceipt(workspaceId, prevReceiptRef)
                        } else {
                            null
                        }
                        val preserveCommittedPrevRef = prevReceiptRef != null &&
                            prevReceiptRef != validated.receiptPhotoUri &&
                            (existing.remoteRevision != null || existing.syncStatus == LocalSyncStatus.SYNCED)

                        val opPayload = LocalOperationCodec.InvoiceOperationPayload(
                            invoiceId = invoiceId,
                            title = validated.title,
                            amountMinor = validated.amountMinor,
                            categories = validated.categories.map { it.wireValue },
                            currencyCode = validated.currencyCode,
                            customCurrencyLabel = validated.customCurrencyLabel,
                            invoiceDateMs = validated.invoiceDateMs,
                            notes = validated.notes,
                            hasReceiptPhoto = validated.hasReceiptPhoto,
                            receiptRef = validated.receiptPhotoUri,
                            storageFormat = if (isLegacyUpgrade) InvoiceStorageFormat.LEGACY_V1 else InvoiceStorageFormat.V2_SUBCOLLECTION,
                            baseRevision = baseRev,
                            baseItemCount = baseItemCount,
                            originalCreatedAtSeconds = editBase?.originalCreatedAt?.seconds ?: existing.createdAtSeconds,
                            originalCreatedAtNanos = editBase?.originalCreatedAt?.nanoseconds ?: existing.createdAtNanos,
                            legacyFingerprint = baseLegacyFp,
                            lineItems = validatedLines.mapIndexed { slot, line ->
                                NormalizedLineIntent(
                                    slot = slot,
                                    name = line.name,
                                    category = line.category,
                                    quantity = line.quantity,
                                    unitPriceMinor = line.unitPriceMinor,
                                    lineTotalMinor = line.lineTotalMinor,
                                )
                            },
                            intentSeq = seq,
                            dependsOnOperationId = predecessorOp?.operationId,
                            previousCommittedReceiptRef = if (preserveCommittedPrevRef) prevReceiptRef else null,
                            previousCommittedReceiptSha256 = prevReceiptMeta?.sha256,
                            targetLocalGeneration = nextLocalGen,
                            hasExplicitPreviousReceiptMetadata = true,
                        )
                        if (preserveCommittedPrevRef) {
                            receiptCustody.markCustodyUnlocked(
                                workspaceId = workspaceId,
                                receiptRef = prevReceiptRef,
                                custodyState = LocalReceiptCustodyState.HELD_BY_OUTBOX,
                                ownerRecordId = invoiceId,
                            )
                        }
                        LocalOutboxOperationEntity(
                            operationId = generateSequencedOperationId(seq),
                            workspaceId = workspaceId,
                            accountUid = accountUid!!,
                            targetType = LocalOutboxTargetType.INVOICE,
                            operationType = if (isLegacyUpgrade) LocalOutboxOpType.UPGRADE_V1_TO_V2 else LocalOutboxOpType.UPDATE,
                            targetRecordId = invoiceId,
                            payloadJson = LocalOperationCodec.encodeInvoicePayload(opPayload),
                            expectedRemoteRevision = baseRev,
                            expectedLegacyFingerprint = baseLegacyFp,
                            expectedIncomeTargetJson = null,
                            state = LocalOutboxState.PENDING,
                            attemptCount = 0,
                            lastAttemptMs = null,
                            lastErrorMessage = null,
                            conflictExistingId = null,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                    } else {
                        null
                    }

                    dao.saveInvoiceWithOptionalOutbox(
                        invoice = updatedEntity,
                        lineItems = lineEntities,
                        outboxOp = outboxOp,
                    )

                    if (validated.receiptPhotoUri != null) {
                        receiptCustody.markCustodyUnlocked(
                            workspaceId = workspaceId,
                            receiptRef = validated.receiptPhotoUri,
                            custodyState = if (isAccount) LocalReceiptCustodyState.HELD_BY_OUTBOX else LocalReceiptCustodyState.COMMITTED,
                            ownerRecordId = invoiceId,
                        )
                    }
                    dao.deleteDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)

                    // Only Guest mode may immediately clean up replaced receipts; Account mode
                    // retains prior committed receipts until authoritative sync confirmation.
                    if (!isAccount && prevReceiptRef != null && prevReceiptRef != validated.receiptPhotoUri) {
                        guestCleanupCandidate = ownerScope to prevReceiptRef
                    }
                }
            }

            guestCleanupCandidate?.let { (ownerScope, oldRef) ->
                receiptCustody.deleteIfUnreferenced(
                    workspaceId = workspaceId,
                    ownerScopeId = ownerScope,
                    receiptRef = oldRef,
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteInvoiceLocal(
        workspaceId: String,
        accountUid: String?,
        invoiceId: String,
        editBase: InvoiceEditBase? = null,
    ): Result<Unit> {
        return try {
            var immediateCleanupOwner: String? = null
            val immediateCleanupRefs = linkedSetOf<String>()

            receiptCustody.withWorkspaceCustodyLock(workspaceId) {
                database.withTransaction {
                    val ws = dao.getWorkspace(workspaceId)
                        ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                    val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                    val ownerScope = if (isAccount) accountUid!! else workspaceId

                    val existing = dao.getInvoiceEntity(workspaceId, invoiceId)
                        ?: throw InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها مسبقاً")
                    val now = clockMs()

                    // Read unconfirmed outbox atomically inside the SAME Room transaction as
                    // cancellation/delete so this serializes cleanly against outbox claim!
                    val existingOutbox = LocalOperationCodec.sortOutboxChronologically(
                        dao.getUnconfirmedOutboxForRecord(
                            workspaceId = workspaceId,
                            targetType = LocalOutboxTargetType.INVOICE,
                            targetRecordId = invoiceId,
                        )
                    )
                    val unsentLocalOnlyCreate = isAccount &&
                        existing.remoteRevision == null &&
                        existingOutbox.isNotEmpty() &&
                        existingOutbox.all {
                            it.state == LocalOutboxState.PENDING &&
                                it.attemptCount == 0 &&
                                (it.operationType == LocalOutboxOpType.CREATE || it.operationType == LocalOutboxOpType.UPDATE)
                        }

                    if (!isAccount || unsentLocalOnlyCreate) {
                        existingOutbox.forEach { op ->
                            val extracted = LocalOperationCodec.extractReferencedReceiptRefs(op)
                            extracted.receiptRef?.let { immediateCleanupRefs.add(it) }
                            extracted.previousCommittedReceiptRef?.let { immediateCleanupRefs.add(it) }
                            dao.deleteOutboxOperation(op.operationId)
                        }
                        existing.receiptRef?.let { immediateCleanupRefs.add(it) }
                        dao.markInvoiceDeletedWithOptionalOutbox(
                            workspaceId = workspaceId,
                            invoiceId = invoiceId,
                            updatedAtMs = now,
                            syncStatus = LocalSyncStatus.LOCAL_ONLY,
                            hardDeleteLocal = true,
                            outboxOp = null,
                        )
                        val editDraft = dao.getDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
                        if (editDraft?.editingRecordId == invoiceId) {
                            dao.deleteDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
                        }
                        immediateCleanupOwner = ownerScope
                        return@withTransaction
                    }

                    val predecessorOp = existingOutbox.lastOrNull()
                    val seq = nextMonotonicOutboxSequenceInTx(workspaceId, now)
                    val existingFormat = runCatching { InvoiceStorageFormat.valueOf(existing.storageFormat) }
                        .getOrDefault(InvoiceStorageFormat.V2_SUBCOLLECTION)
                    val effectiveBaseRev = if (predecessorOp != null) {
                        null
                    } else {
                        editBase?.baseRevision ?: existing.remoteRevision
                    }
                    val effectiveLegacyFp = if (predecessorOp != null) {
                        null
                    } else {
                        editBase?.legacyFingerprint ?: existing.legacyFingerprint
                    }
                    val existingReceiptMeta = existing.receiptRef?.let { dao.getReceipt(workspaceId, it) }

                    val opPayload = LocalOperationCodec.InvoiceOperationPayload(
                        invoiceId = invoiceId,
                        title = existing.title,
                        amountMinor = existing.amountMinor,
                        categories = LocalOperationCodec.decodeStringList(existing.categoriesJson),
                        currencyCode = InvoiceCurrencyCode.fromWire(existing.currencyCode),
                        customCurrencyLabel = existing.customCurrencyLabel,
                        invoiceDateMs = existing.invoiceDateMs,
                        notes = existing.notes,
                        hasReceiptPhoto = existing.hasReceiptPhoto,
                        receiptRef = existing.receiptRef,
                        storageFormat = editBase?.storageFormat ?: existingFormat,
                        baseRevision = effectiveBaseRev,
                        baseItemCount = editBase?.baseItemCount ?: existing.remoteItemCount,
                        originalCreatedAtSeconds = editBase?.originalCreatedAt?.seconds ?: existing.createdAtSeconds,
                        originalCreatedAtNanos = editBase?.originalCreatedAt?.nanoseconds ?: existing.createdAtNanos,
                        legacyFingerprint = effectiveLegacyFp,
                        lineItems = emptyList(),
                        intentSeq = seq,
                        dependsOnOperationId = predecessorOp?.operationId,
                        previousCommittedReceiptRef = existing.receiptRef,
                        previousCommittedReceiptSha256 = existingReceiptMeta?.sha256,
                        targetLocalGeneration = existing.localGeneration + 1L,
                        hasExplicitPreviousReceiptMetadata = true,
                    )
                    if (existing.receiptRef != null) {
                        receiptCustody.markCustodyUnlocked(
                            workspaceId = workspaceId,
                            receiptRef = existing.receiptRef,
                            custodyState = LocalReceiptCustodyState.HELD_BY_OUTBOX,
                            ownerRecordId = invoiceId,
                        )
                    }
                    val deleteOutboxOp = LocalOutboxOperationEntity(
                        operationId = generateSequencedOperationId(seq),
                        workspaceId = workspaceId,
                        accountUid = accountUid!!,
                        targetType = LocalOutboxTargetType.INVOICE,
                        operationType = LocalOutboxOpType.DELETE,
                        targetRecordId = invoiceId,
                        payloadJson = LocalOperationCodec.encodeInvoicePayload(opPayload),
                        expectedRemoteRevision = effectiveBaseRev,
                        expectedLegacyFingerprint = effectiveLegacyFp,
                        expectedIncomeTargetJson = null,
                        state = LocalOutboxState.PENDING,
                        attemptCount = 0,
                        lastAttemptMs = null,
                        lastErrorMessage = null,
                        conflictExistingId = null,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )

                    dao.markInvoiceDeletedWithOptionalOutbox(
                        workspaceId = workspaceId,
                        invoiceId = invoiceId,
                        updatedAtMs = now,
                        syncStatus = LocalSyncStatus.PENDING_SYNC,
                        hardDeleteLocal = false,
                        outboxOp = deleteOutboxOp,
                    )
                    val editDraft = dao.getDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
                    if (editDraft?.editingRecordId == invoiceId) {
                        dao.deleteDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
                    }
                }
            }

            immediateCleanupOwner?.let { ownerScope ->
                for (ref in immediateCleanupRefs) {
                    receiptCustody.deleteIfUnreferenced(
                        workspaceId = workspaceId,
                        ownerScopeId = ownerScope,
                        receiptRef = ref,
                    )
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Atomic Local Income & Period Mutations ----

    suspend fun addIncomeLocal(
        workspaceId: String,
        accountUid: String?,
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
        recordedAtMs: Long,
        explicitIncomeId: String? = null,
        updateWorkspaceSelectedPeriod: Boolean = true,
    ): Result<String> {
        return try {
            val amountMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(amount)
                ?: return Result.failure(IllegalArgumentException("Income amount must be exact to 2 decimal places"))
            require(amountMinor in 1L..InvoiceV2Codec.MAX_AMOUNT_MINOR) { "Income amount out of bounds" }
            val cleanLabel = cycleLabel.trim()
            require(cleanLabel.isNotEmpty() && cleanLabel.length <= 40) { "Invalid cycle label" }
            val cleanStartLabel = cycleStartLabel.trim()
            require(cleanStartLabel.length <= 60) { "Invalid cycle start label" }
            val cleanSource = source?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanSource != null) {
                require(cleanSource.length <= 120) { "Invalid income source" }
            }
            require(recordedAtMs in 1L..InvoiceV2Codec.MAX_INVOICE_DATE_MS) { "recordedAtMs out of bounds" }

            val incomeId = explicitIncomeId?.takeIf { InvoiceV2Codec.isValidId(it) }
                ?: generateLocalRecordId("inc")

            database.withTransaction {
                val ws = dao.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                val now = clockMs()
                val syncStatus = if (isAccount) LocalSyncStatus.PENDING_SYNC else LocalSyncStatus.LOCAL_ONLY

                val incomeEntity = LocalIncomeEntity(
                    workspaceId = workspaceId,
                    incomeId = incomeId,
                    amountMinor = amountMinor,
                    periodType = periodType.wireValue,
                    cycleLabel = cleanLabel,
                    cycleStartLabel = cleanStartLabel,
                    source = cleanSource,
                    recordedAtMs = recordedAtMs,
                    createdAtSeconds = now / 1000L,
                    createdAtNanos = ((now % 1000L) * 1_000_000L).toInt(),
                    updatedAtMs = now,
                    localGeneration = 1L,
                    deletedLocally = false,
                    syncStatus = syncStatus,
                    conflictMessage = null,
                )

                val seq = if (isAccount) {
                    nextMonotonicOutboxSequenceInTx(workspaceId, now)
                } else {
                    ws.localGeneration + 1L
                }

                val outboxOp = if (isAccount) {
                    val payload = LocalOperationCodec.IncomeOperationPayload(
                        incomeId = incomeId,
                        amountMinor = amountMinor,
                        periodType = periodType,
                        cycleLabel = cleanLabel,
                        cycleStartLabel = cleanStartLabel,
                        source = cleanSource,
                        recordedAtMs = recordedAtMs,
                        updatesSelectedPeriod = updateWorkspaceSelectedPeriod,
                        intentSeq = seq,
                        targetLocalGeneration = 1L,
                    )
                    LocalOutboxOperationEntity(
                        operationId = generateSequencedOperationId(seq),
                        workspaceId = workspaceId,
                        accountUid = accountUid!!,
                        targetType = LocalOutboxTargetType.INCOME,
                        operationType = if (updateWorkspaceSelectedPeriod) {
                            LocalOutboxOpType.CREATE
                        } else {
                            LocalOutboxOpType.HISTORICAL_INCOME_CREATE
                        },
                        targetRecordId = incomeId,
                        payloadJson = LocalOperationCodec.encodeIncomePayload(payload),
                        expectedRemoteRevision = null,
                        expectedLegacyFingerprint = null,
                        expectedIncomeTargetJson = null,
                        state = LocalOutboxState.PENDING,
                        attemptCount = 0,
                        lastAttemptMs = null,
                        lastErrorMessage = null,
                        conflictExistingId = null,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                } else {
                    null
                }

                dao.upsertIncome(incomeEntity)
                if (updateWorkspaceSelectedPeriod) {
                    dao.updateWorkspacePeriodWithGeneration(
                        workspaceId = workspaceId,
                        period = periodType.wireValue,
                        nextGeneration = seq,
                        updatedAtMs = now,
                    )
                }
                if (outboxOp != null) {
                    dao.upsertOutboxOperation(outboxOp)
                }
                dao.deleteDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)
            }
            Result.success(incomeId)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteIncomeLocal(
        workspaceId: String,
        accountUid: String?,
        incomeId: String,
        expectedTarget: IncomeDeleteTarget? = null,
    ): Result<Unit> {
        return try {
            database.withTransaction {
                val ws = dao.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                val existing = dao.getIncomeEntity(workspaceId, incomeId)
                    ?: throw InvoiceConflictException("سجل الدخل غير موجود أو تم حذفه مسبقاً")
                val now = clockMs()

                val existingOutbox = LocalOperationCodec.sortOutboxChronologically(
                    dao.getUnconfirmedOutboxForRecord(
                        workspaceId = workspaceId,
                        targetType = LocalOutboxTargetType.INCOME,
                        targetRecordId = incomeId,
                    )
                )
                val unsentLocalOnlyCreate = isAccount &&
                    existing.syncStatus == LocalSyncStatus.PENDING_SYNC &&
                    existingOutbox.isNotEmpty() &&
                    existingOutbox.all {
                        it.state == LocalOutboxState.PENDING &&
                            it.attemptCount == 0 &&
                            (it.operationType == LocalOutboxOpType.CREATE ||
                                it.operationType == LocalOutboxOpType.HISTORICAL_INCOME_CREATE)
                    }

                if (!isAccount || unsentLocalOnlyCreate) {
                    existingOutbox.forEach { dao.deleteOutboxOperation(it.operationId) }
                    dao.markIncomeDeletedWithOptionalOutbox(
                        workspaceId = workspaceId,
                        incomeId = incomeId,
                        updatedAtMs = now,
                        syncStatus = LocalSyncStatus.LOCAL_ONLY,
                        hardDeleteLocal = true,
                        outboxOp = null,
                    )
                    return@withTransaction
                }

                val resolvedTarget = expectedTarget ?: IncomeDeleteTarget(
                    incomeId = incomeId,
                    amountMinor = existing.amountMinor,
                    periodType = CyclePeriod.fromWire(existing.periodType),
                    recordedAtMs = existing.recordedAtMs,
                    cycleLabel = existing.cycleLabel,
                )
                val seq = nextMonotonicOutboxSequenceInTx(workspaceId, now)
                val deleteMetaJson = LocalOperationCodec.encodeJsonValue(
                    linkedMapOf<String, Any?>(
                        "intentSeq" to seq,
                        "targetLocalGeneration" to (existing.localGeneration + 1L),
                    )
                )
                val deleteOp = LocalOutboxOperationEntity(
                    operationId = generateSequencedOperationId(seq),
                    workspaceId = workspaceId,
                    accountUid = accountUid!!,
                    targetType = LocalOutboxTargetType.INCOME,
                    operationType = LocalOutboxOpType.DELETE,
                    targetRecordId = incomeId,
                    payloadJson = deleteMetaJson,
                    expectedRemoteRevision = null,
                    expectedLegacyFingerprint = null,
                    expectedIncomeTargetJson = LocalOperationCodec.encodeIncomeDeleteTarget(resolvedTarget),
                    state = LocalOutboxState.PENDING,
                    attemptCount = 0,
                    lastAttemptMs = null,
                    lastErrorMessage = null,
                    conflictExistingId = null,
                    createdAtMs = now,
                    updatedAtMs = now,
                )

                dao.markIncomeDeletedWithOptionalOutbox(
                    workspaceId = workspaceId,
                    incomeId = incomeId,
                    updatedAtMs = now,
                    syncStatus = LocalSyncStatus.PENDING_SYNC,
                    hardDeleteLocal = false,
                    outboxOp = deleteOp,
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateSelectedPeriodLocal(
        workspaceId: String,
        accountUid: String?,
        period: CyclePeriod,
    ): Result<Unit> {
        return try {
            database.withTransaction {
                val ws = dao.getWorkspace(workspaceId)
                    ?: throw IllegalStateException("Local workspace not initialized: $workspaceId")
                val isAccount = validateWorkspaceAuthority(ws, workspaceId, accountUid)
                val now = clockMs()
                val nextSeq = if (isAccount) {
                    nextMonotonicOutboxSequenceInTx(workspaceId, now)
                } else {
                    ws.localGeneration + 1L
                }

                dao.updateWorkspacePeriodWithGeneration(
                    workspaceId = workspaceId,
                    period = period.wireValue,
                    nextGeneration = nextSeq,
                    updatedAtMs = now,
                )

                if (isAccount) {
                    // Only supersede unattempted PENDING/PAUSED_AUTH period ops; never erase
                    // AMBIGUOUS or IN_FLIGHT operations.
                    dao.supersedeUnattemptedPendingPeriodOutbox(workspaceId)
                    onBeforePeriodOutboxEnqueueInTx?.invoke()
                    dao.upsertOutboxOperation(
                        LocalOutboxOperationEntity(
                            operationId = generateSequencedOperationId(nextSeq),
                            workspaceId = workspaceId,
                            accountUid = accountUid!!,
                            targetType = LocalOutboxTargetType.PROFILE_PERIOD,
                            operationType = LocalOutboxOpType.UPDATE_PERIOD,
                            targetRecordId = accountUid,
                            payloadJson = LocalOperationCodec.encodePeriodPayload(
                                LocalOperationCodec.PeriodOperationPayload(
                                    period = period,
                                    clientSeq = nextSeq,
                                )
                            ),
                            expectedRemoteRevision = null,
                            expectedLegacyFingerprint = null,
                            expectedIncomeTargetJson = null,
                            state = LocalOutboxState.PENDING,
                            attemptCount = 0,
                            lastAttemptMs = null,
                            lastErrorMessage = null,
                            conflictExistingId = null,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                    )
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Durable Drafts (Serialized & Version-Guarded) ----

    suspend fun saveInvoiceDraftIfCurrent(
        workspaceId: String,
        draftKind: String,
        routeId: String,
        editingRecordId: String?,
        payload: LocalOperationCodec.DurableInvoiceDraftPayload,
        stagedReceiptRef: String?,
        committedReceiptRef: String?,
        draftVersion: Long,
    ): Boolean = receiptCustody.withWorkspaceCustodyLock(workspaceId) {
        database.withTransaction {
            val ws = dao.getWorkspace(workspaceId) ?: return@withTransaction false
            val existing = dao.getDraft(workspaceId, draftKind)
            if (existing != null && existing.draftVersion > draftVersion) {
                return@withTransaction false
            }
            val ownerId = ws.accountUid ?: workspaceId
            val stampedPayload = if (payload.workspaceOwnerId == null) {
                payload.copy(
                    workspaceOwnerId = ownerId,
                    editingInvoiceId = editingRecordId ?: payload.editingInvoiceId,
                )
            } else {
                payload
            }
            val now = clockMs()
            dao.upsertDraft(
                LocalDraftEntity(
                    workspaceId = workspaceId,
                    draftKind = draftKind,
                    routeId = routeId,
                    editingRecordId = editingRecordId,
                    payloadJson = LocalOperationCodec.encodeInvoiceDraft(stampedPayload),
                    stagedReceiptRef = stagedReceiptRef,
                    committedReceiptRef = committedReceiptRef,
                    draftVersion = draftVersion,
                    updatedAtMs = now,
                )
            )
            if (!stagedReceiptRef.isNullOrBlank()) {
                receiptCustody.markCustodyUnlocked(
                    workspaceId = workspaceId,
                    receiptRef = stagedReceiptRef,
                    custodyState = LocalReceiptCustodyState.HELD_BY_DRAFT,
                    ownerRecordId = editingRecordId ?: routeId,
                )
            }
            true
        }
    }

    suspend fun saveInvoiceDraft(
        workspaceId: String,
        draftKind: String,
        routeId: String,
        editingRecordId: String?,
        payload: LocalOperationCodec.DurableInvoiceDraftPayload,
        stagedReceiptRef: String?,
        committedReceiptRef: String?,
        draftVersion: Long,
    ) {
        saveInvoiceDraftIfCurrent(
            workspaceId = workspaceId,
            draftKind = draftKind,
            routeId = routeId,
            editingRecordId = editingRecordId,
            payload = payload,
            stagedReceiptRef = stagedReceiptRef,
            committedReceiptRef = committedReceiptRef,
            draftVersion = draftVersion,
        )
    }

    suspend fun getInvoiceDraft(workspaceId: String, draftKind: String): LocalDraftEntity? =
        dao.getDraft(workspaceId, draftKind)

    /**
     * Clears an invoice draft only if its stored `draftVersion <= expectedMaxDraftVersion`
     * (or unconditionally when [expectedMaxDraftVersion] is null). Returns any `stagedReceiptRef`
     * that was held by the cleared draft so the caller can run unreferenced cleanup safely.
     */
    suspend fun clearInvoiceDraftIfCurrent(
        workspaceId: String,
        draftKind: String,
        expectedMaxDraftVersion: Long? = null,
    ): String? = receiptCustody.withWorkspaceCustodyLock(workspaceId) {
        database.withTransaction {
            val existing = dao.getDraft(workspaceId, draftKind) ?: return@withTransaction null
            if (expectedMaxDraftVersion != null && existing.draftVersion > expectedMaxDraftVersion) {
                return@withTransaction null
            }
            dao.deleteDraft(workspaceId, draftKind)
            existing.stagedReceiptRef
        }
    }

    suspend fun clearInvoiceDraft(workspaceId: String, draftKind: String) {
        clearInvoiceDraftIfCurrent(workspaceId, draftKind, expectedMaxDraftVersion = null)
    }

    suspend fun saveIncomeDraftIfCurrent(
        workspaceId: String,
        routeId: String,
        payload: LocalOperationCodec.DurableIncomeDraftPayload,
        draftVersion: Long,
    ): Boolean = database.withTransaction {
        val ws = dao.getWorkspace(workspaceId) ?: return@withTransaction false
        val existing = dao.getDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)
        if (existing != null && existing.draftVersion > draftVersion) {
            return@withTransaction false
        }
        val ownerId = ws.accountUid ?: workspaceId
        val stampedPayload = if (payload.workspaceOwnerId == null) {
            payload.copy(workspaceOwnerId = ownerId)
        } else {
            payload
        }
        dao.upsertDraft(
            LocalDraftEntity(
                workspaceId = workspaceId,
                draftKind = LocalDraftKind.INCOME_ENTRY,
                routeId = routeId,
                editingRecordId = null,
                payloadJson = LocalOperationCodec.encodeIncomeDraft(stampedPayload),
                stagedReceiptRef = null,
                committedReceiptRef = null,
                draftVersion = draftVersion,
                updatedAtMs = clockMs(),
            )
        )
        true
    }

    suspend fun saveIncomeDraft(
        workspaceId: String,
        routeId: String,
        payload: LocalOperationCodec.DurableIncomeDraftPayload,
        draftVersion: Long,
    ) {
        saveIncomeDraftIfCurrent(workspaceId, routeId, payload, draftVersion)
    }

    suspend fun getIncomeDraft(workspaceId: String): LocalDraftEntity? =
        dao.getDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)

    suspend fun clearIncomeDraftIfCurrent(
        workspaceId: String,
        expectedMaxDraftVersion: Long? = null,
    ): Boolean = database.withTransaction {
        val existing = dao.getDraft(workspaceId, LocalDraftKind.INCOME_ENTRY) ?: return@withTransaction false
        if (expectedMaxDraftVersion != null && existing.draftVersion > expectedMaxDraftVersion) {
            return@withTransaction false
        }
        dao.deleteDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)
        true
    }

    suspend fun clearIncomeDraft(workspaceId: String) {
        clearIncomeDraftIfCurrent(workspaceId, expectedMaxDraftVersion = null)
    }
}
