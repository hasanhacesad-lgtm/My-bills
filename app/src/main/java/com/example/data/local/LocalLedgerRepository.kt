package com.example.data.local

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
import kotlinx.coroutines.flow.combine
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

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
 * - Account workspaces write domain records + immutable outbox operations atomically in a single
 *   Room SQLite transaction so offline mutations are immediately durable and never lose intent.
 * - Reuses `InvoiceDraftLogic` and `InvoiceV2Codec` as the single monetary/validation engine.
 */
class LocalLedgerRepository(
    val database: FawateeriLocalDatabase,
    val receiptCustody: LocalReceiptCustody,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    val dao: LocalLedgerDao = database.localLedgerDao()

    private val secureRandom = SecureRandom()
    private val periodSeqCounter = AtomicLong(0L)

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

    private fun generateOperationId(): String =
        "op_${clockMs()}_${generateSecureHex(8)}"

    // ---- Workspace Mode & Provisioning ----

    suspend fun getOrInitWorkspaceChoice(): AppWorkspaceChoiceEntity {
        val existing = dao.getWorkspaceChoice()
        if (existing != null) return existing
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
        return created
    }

    fun observeWorkspaceChoice(): Flow<AppWorkspaceChoiceEntity?> = dao.observeWorkspaceChoice()

    suspend fun ensureGuestWorkspace(guestWorkspaceId: String): LocalWorkspaceEntity {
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

    suspend fun selectGuestMode(): LocalWorkspaceEntity {
        val choice = getOrInitWorkspaceChoice()
        val guestWs = ensureGuestWorkspace(choice.guestWorkspaceId)
        dao.upsertWorkspaceChoice(
            choice.copy(
                activeMode = LocalWorkspaceMode.GUEST,
                updatedAtMs = clockMs(),
            )
        )
        return guestWs
    }

    suspend fun selectAccountMode(accountUid: String): LocalWorkspaceEntity {
        val choice = getOrInitWorkspaceChoice()
        val accountWs = ensureAccountWorkspace(accountUid)
        dao.upsertWorkspaceChoice(
            choice.copy(
                activeMode = LocalWorkspaceMode.ACCOUNT,
                lastAccountUid = accountUid,
                updatedAtMs = clockMs(),
            )
        )
        return accountWs
    }

    suspend fun setActiveModeAfterSignOut(returnToGuest: Boolean): AppWorkspaceChoiceEntity {
        val choice = getOrInitWorkspaceChoice()
        ensureGuestWorkspace(choice.guestWorkspaceId)
        val updated = choice.copy(
            activeMode = if (returnToGuest) LocalWorkspaceMode.GUEST else LocalWorkspaceMode.UNDECIDED,
            updatedAtMs = clockMs(),
        )
        dao.upsertWorkspaceChoice(updated)
        return updated
    }

    // ---- Coherent Snapshot Observation ----

    fun observeWorkspaceSnapshot(workspaceId: String): Flow<LocalWorkspaceSnapshot> = combine(
        dao.observeWorkspace(workspaceId),
        dao.observeActiveInvoicesWithItems(workspaceId),
        dao.observeActiveIncomes(workspaceId),
        dao.observeUnconfirmedOutbox(workspaceId),
    ) { workspace, rawInvoices, rawIncomes, outbox ->
        val ownerId = workspace?.accountUid ?: workspaceId
        val invoices = rawInvoices.map { LocalLedgerMappers.toDomainInvoice(it, ownerId) }
        val incomes = rawIncomes.map { LocalLedgerMappers.toDomainIncome(it, ownerId) }
        val profile = workspace?.let { LocalLedgerMappers.toDomainUserProfile(it) }
        val pendingCount = outbox.count {
            it.state == LocalOutboxState.PENDING ||
                it.state == LocalOutboxState.IN_FLIGHT ||
                it.state == LocalOutboxState.AMBIGUOUS ||
                it.state == LocalOutboxState.PAUSED_AUTH
        }
        val conflictCount = outbox.count { it.state == LocalOutboxState.CONFLICT }
        LocalWorkspaceSnapshot(
            workspace = workspace,
            invoices = invoices,
            incomes = incomes,
            profile = profile,
            unconfirmedOutbox = outbox,
            pendingSyncCount = pendingCount,
            conflictCount = conflictCount,
        )
    }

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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()
            val ownerScope = if (isAccount) accountUid!! else workspaceId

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

            if (validated.receiptPhotoUri != null) {
                require(ReceiptAttachmentStore.isAllowedPersistedReceiptRefForUid(validated.receiptPhotoUri, ownerScope)) {
                    "Receipt photo reference does not match active workspace owner"
                }
            }

            val invoiceId = explicitInvoiceId?.takeIf { InvoiceV2Codec.isValidId(it) }
                ?: generateLocalRecordId("inv")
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
                )
                LocalOutboxOperationEntity(
                    operationId = generateOperationId(),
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
                receiptCustody.markCustody(
                    workspaceId = workspaceId,
                    receiptRef = validated.receiptPhotoUri,
                    custodyState = if (isAccount) LocalReceiptCustodyState.HELD_BY_OUTBOX else LocalReceiptCustodyState.COMMITTED,
                    ownerRecordId = invoiceId,
                )
            }
            dao.deleteDraft(workspaceId, LocalDraftKind.NEW_INVOICE)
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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val existing = dao.getInvoiceEntity(workspaceId, invoiceId)
                ?: return Result.failure(InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها"))
            if (existing.deletedLocally || existing.remoteDeletedTombstone) {
                return Result.failure(InvoiceConflictException("تم حذف هذه الفاتورة مسبقاً ولا يمكن تعديلها"))
            }

            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()
            val ownerScope = if (isAccount) accountUid!! else workspaceId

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
                localGeneration = existing.localGeneration + 1L,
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
                val baseRev = editBase?.baseRevision ?: existing.remoteRevision
                val baseItemCount = editBase?.baseItemCount ?: existing.remoteItemCount
                val baseLegacyFp = editBase?.legacyFingerprint ?: existing.legacyFingerprint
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
                )
                LocalOutboxOperationEntity(
                    operationId = generateOperationId(),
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
                receiptCustody.markCustody(
                    workspaceId = workspaceId,
                    receiptRef = validated.receiptPhotoUri,
                    custodyState = if (isAccount) LocalReceiptCustodyState.HELD_BY_OUTBOX else LocalReceiptCustodyState.COMMITTED,
                    ownerRecordId = invoiceId,
                )
            }
            if (prevReceiptRef != null && prevReceiptRef != validated.receiptPhotoUri) {
                receiptCustody.deleteIfUnreferenced(
                    workspaceId = workspaceId,
                    ownerScopeId = ownerScope,
                    receiptRef = prevReceiptRef,
                )
            }
            dao.deleteDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val existing = dao.getInvoiceEntity(workspaceId, invoiceId)
                ?: return Result.failure(InvoiceConflictException("الفاتورة غير موجودة أو تم حذفها مسبقاً"))

            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()
            val ownerScope = if (isAccount) accountUid!! else workspaceId
            val now = clockMs()

            // If this is an account invoice that was NEVER sent to server yet (only unattempted PENDING CREATE),
            // we can safely cancel the pending CREATE outbox and hard-delete locally without a remote tombstone!
            val existingOutbox = dao.getUnconfirmedOutboxForRecord(
                workspaceId = workspaceId,
                targetType = LocalOutboxTargetType.INVOICE,
                targetRecordId = invoiceId,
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
                existingOutbox.forEach { dao.deleteOutboxOperation(it.operationId) }
                dao.markInvoiceDeletedWithOptionalOutbox(
                    workspaceId = workspaceId,
                    invoiceId = invoiceId,
                    updatedAtMs = now,
                    syncStatus = LocalSyncStatus.LOCAL_ONLY,
                    hardDeleteLocal = true,
                    outboxOp = null,
                )
                receiptCustody.deleteIfUnreferenced(
                    workspaceId = workspaceId,
                    ownerScopeId = ownerScope,
                    receiptRef = existing.receiptRef,
                )
                return Result.success(Unit)
            }

            val existingFormat = runCatching { InvoiceStorageFormat.valueOf(existing.storageFormat) }
                .getOrDefault(InvoiceStorageFormat.V2_SUBCOLLECTION)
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
                baseRevision = editBase?.baseRevision ?: existing.remoteRevision,
                baseItemCount = editBase?.baseItemCount ?: existing.remoteItemCount,
                originalCreatedAtSeconds = editBase?.originalCreatedAt?.seconds ?: existing.createdAtSeconds,
                originalCreatedAtNanos = editBase?.originalCreatedAt?.nanoseconds ?: existing.createdAtNanos,
                legacyFingerprint = editBase?.legacyFingerprint ?: existing.legacyFingerprint,
                lineItems = emptyList(),
            )
            val deleteOutboxOp = LocalOutboxOperationEntity(
                operationId = generateOperationId(),
                workspaceId = workspaceId,
                accountUid = accountUid!!,
                targetType = LocalOutboxTargetType.INVOICE,
                operationType = LocalOutboxOpType.DELETE,
                targetRecordId = invoiceId,
                payloadJson = LocalOperationCodec.encodeInvoicePayload(opPayload),
                expectedRemoteRevision = opPayload.baseRevision,
                expectedLegacyFingerprint = opPayload.legacyFingerprint,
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
            dao.deleteDraft(workspaceId, LocalDraftKind.EDIT_INVOICE)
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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()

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
                )
                LocalOutboxOperationEntity(
                    operationId = generateOperationId(),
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

            dao.saveIncomeAndPeriodWithOptionalOutbox(
                income = incomeEntity,
                updateWorkspacePeriodTo = if (updateWorkspaceSelectedPeriod) periodType.wireValue else null,
                outboxOp = outboxOp,
            )
            dao.deleteDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)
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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val existing = dao.getIncomeEntity(workspaceId, incomeId)
                ?: return Result.failure(InvoiceConflictException("سجل الدخل غير موجود أو تم حذفه مسبقاً"))

            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()
            val now = clockMs()

            val existingOutbox = dao.getUnconfirmedOutboxForRecord(
                workspaceId = workspaceId,
                targetType = LocalOutboxTargetType.INCOME,
                targetRecordId = incomeId,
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
                return Result.success(Unit)
            }

            val resolvedTarget = expectedTarget ?: IncomeDeleteTarget(
                incomeId = incomeId,
                amountMinor = existing.amountMinor,
                periodType = CyclePeriod.fromWire(existing.periodType),
                recordedAtMs = existing.recordedAtMs,
                cycleLabel = existing.cycleLabel,
            )

            val deleteOp = LocalOutboxOperationEntity(
                operationId = generateOperationId(),
                workspaceId = workspaceId,
                accountUid = accountUid!!,
                targetType = LocalOutboxTargetType.INCOME,
                operationType = LocalOutboxOpType.DELETE,
                targetRecordId = incomeId,
                payloadJson = "{}",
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
            val ws = dao.getWorkspace(workspaceId)
                ?: return Result.failure(IllegalStateException("Local workspace not initialized: $workspaceId"))
            val now = clockMs()
            dao.updateWorkspacePeriod(
                workspaceId = workspaceId,
                period = period.wireValue,
                updatedAtMs = now,
            )
            val isAccount = ws.workspaceType == LocalWorkspaceType.ACCOUNT && !accountUid.isNullOrBlank()
            if (isAccount) {
                dao.supersedePendingPeriodOutbox(workspaceId)
                val seq = periodSeqCounter.incrementAndGet()
                dao.upsertOutboxOperation(
                    LocalOutboxOperationEntity(
                        operationId = generateOperationId(),
                        workspaceId = workspaceId,
                        accountUid = accountUid!!,
                        targetType = LocalOutboxTargetType.PROFILE_PERIOD,
                        operationType = LocalOutboxOpType.UPDATE_PERIOD,
                        targetRecordId = accountUid,
                        payloadJson = LocalOperationCodec.encodePeriodPayload(
                            LocalOperationCodec.PeriodOperationPayload(period = period, clientSeq = seq)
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
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Durable Drafts ----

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
        if (dao.getWorkspace(workspaceId) == null) return
        val now = clockMs()
        dao.upsertDraft(
            LocalDraftEntity(
                workspaceId = workspaceId,
                draftKind = draftKind,
                routeId = routeId,
                editingRecordId = editingRecordId,
                payloadJson = LocalOperationCodec.encodeInvoiceDraft(payload),
                stagedReceiptRef = stagedReceiptRef,
                committedReceiptRef = committedReceiptRef,
                draftVersion = draftVersion,
                updatedAtMs = now,
            )
        )
        if (!stagedReceiptRef.isNullOrBlank()) {
            receiptCustody.markCustody(
                workspaceId = workspaceId,
                receiptRef = stagedReceiptRef,
                custodyState = LocalReceiptCustodyState.HELD_BY_DRAFT,
                ownerRecordId = editingRecordId ?: routeId,
            )
        }
    }

    suspend fun getInvoiceDraft(workspaceId: String, draftKind: String): LocalDraftEntity? =
        dao.getDraft(workspaceId, draftKind)

    suspend fun clearInvoiceDraft(workspaceId: String, draftKind: String) {
        dao.deleteDraft(workspaceId, draftKind)
    }

    suspend fun saveIncomeDraft(
        workspaceId: String,
        routeId: String,
        payload: LocalOperationCodec.DurableIncomeDraftPayload,
        draftVersion: Long,
    ) {
        if (dao.getWorkspace(workspaceId) == null) return
        dao.upsertDraft(
            LocalDraftEntity(
                workspaceId = workspaceId,
                draftKind = LocalDraftKind.INCOME_ENTRY,
                routeId = routeId,
                editingRecordId = null,
                payloadJson = LocalOperationCodec.encodeIncomeDraft(payload),
                stagedReceiptRef = null,
                committedReceiptRef = null,
                draftVersion = draftVersion,
                updatedAtMs = clockMs(),
            )
        )
    }

    suspend fun getIncomeDraft(workspaceId: String): LocalDraftEntity? =
        dao.getDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)

    suspend fun clearIncomeDraft(workspaceId: String) {
        dao.deleteDraft(workspaceId, LocalDraftKind.INCOME_ENTRY)
    }
}
