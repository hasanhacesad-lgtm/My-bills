package com.example.data.local

import com.example.data.CyclePeriod
import com.example.data.IncomeRecord
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceLineItem
import com.example.data.InvoiceStorageFormat
import com.example.data.InvoiceV2Codec
import com.example.data.UserProfile
import com.google.firebase.Timestamp

/**
 * Bidirectional mappers between canonical Room entities and existing domain models
 * (Invoice, InvoiceLineItem, IncomeRecord, UserProfile).
 */
object LocalLedgerMappers {

    fun toDomainInvoice(
        withItems: LocalInvoiceWithItems,
        ownerId: String,
    ): Invoice {
        val entity = withItems.invoice
        val orderedEntities = withItems.orderedLineItems()
        val domainItems = orderedEntities.map { item ->
            InvoiceLineItem(
                name = item.name,
                price = InvoiceDraftLogic.minorUnitsToDouble(item.lineTotalMinor),
                category = item.category,
                quantity = item.quantity,
                unitPrice = InvoiceDraftLogic.minorUnitsToDouble(item.unitPriceMinor),
                slot = item.slot,
                unitPriceMinor = item.unitPriceMinor,
                lineTotalMinor = item.lineTotalMinor,
            )
        }
        val categories = LocalOperationCodec.decodeStringList(entity.categoriesJson)
            .ifEmpty {
                domainItems.map { it.category }.distinct().ifEmpty {
                    listOf(InvoiceCategory.OTHER.wireValue)
                }
            }
        val format = runCatching { InvoiceStorageFormat.valueOf(entity.storageFormat) }
            .getOrDefault(InvoiceStorageFormat.V2_SUBCOLLECTION)
        val createdAt = if (entity.createdAtSeconds != null && entity.createdAtNanos != null) {
            Timestamp(entity.createdAtSeconds, entity.createdAtNanos)
        } else {
            null
        }
        val updatedAt = Timestamp(entity.updatedAtMs / 1000L, ((entity.updatedAtMs % 1000L) * 1_000_000L).toInt())

        return Invoice(
            id = entity.invoiceId,
            userId = ownerId,
            title = entity.title,
            amount = InvoiceDraftLogic.minorUnitsToDouble(entity.amountMinor),
            categories = categories,
            hasReceiptPhoto = entity.hasReceiptPhoto,
            invoiceDateMs = entity.invoiceDateMs,
            notes = entity.notes,
            receiptPhotoUri = entity.receiptRef,
            lineItems = domainItems,
            currencyCode = entity.currencyCode,
            customCurrencyLabel = entity.customCurrencyLabel,
            createdAt = createdAt,
            updatedAt = updatedAt,
            amountMinor = entity.amountMinor,
            storageFormat = format,
            schemaVersion = entity.schemaVersion,
            revision = entity.remoteRevision,
            itemCount = entity.remoteItemCount ?: domainItems.size.takeIf { it > 0 },
            legacyFingerprint = entity.legacyFingerprint,
        )
    }

    fun fromDomainInvoice(
        workspaceId: String,
        invoice: Invoice,
        localGeneration: Long,
        syncStatus: String,
        nowMs: Long,
        deletedLocally: Boolean = false,
        remoteDeletedTombstone: Boolean = false,
        conflictMessage: String? = null,
    ): Pair<LocalInvoiceEntity, List<LocalInvoiceLineItemEntity>> {
        val amountMinor = invoice.resolvedAmountMinor()
            ?: InvoiceDraftLogic.doubleToMinorUnits(invoice.amount)
            ?: 0L
        val resolvedCurrency = invoice.resolvedCurrencyCode()
        val categories = invoice.categories.ifEmpty {
            invoice.lineItems.map { it.category }.distinct().ifEmpty {
                listOf(InvoiceCategory.OTHER.wireValue)
            }
        }
        val entity = LocalInvoiceEntity(
            workspaceId = workspaceId,
            invoiceId = invoice.id,
            title = invoice.title,
            amountMinor = amountMinor,
            categoriesJson = LocalOperationCodec.encodeStringList(categories),
            currencyCode = resolvedCurrency.wireValue,
            customCurrencyLabel = if (resolvedCurrency == InvoiceCurrencyCode.CUSTOM) {
                invoice.customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            },
            invoiceDateMs = invoice.invoiceDateMs,
            notes = invoice.notes?.trim()?.takeIf { it.isNotEmpty() },
            hasReceiptPhoto = invoice.hasReceiptPhoto,
            receiptRef = if (invoice.hasReceiptPhoto) invoice.receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() } else null,
            storageFormat = invoice.storageFormat.name,
            schemaVersion = invoice.schemaVersion ?: if (invoice.storageFormat == InvoiceStorageFormat.V2_SUBCOLLECTION) {
                InvoiceV2Codec.SCHEMA_VERSION_V2
            } else {
                null
            },
            remoteRevision = invoice.revision,
            remoteItemCount = invoice.itemCount ?: invoice.lineItems.size.takeIf { it > 0 },
            legacyFingerprint = invoice.legacyFingerprint,
            createdAtSeconds = invoice.createdAt?.seconds,
            createdAtNanos = invoice.createdAt?.nanoseconds,
            updatedAtMs = invoice.updatedAt?.toDate()?.time ?: nowMs,
            localGeneration = localGeneration,
            deletedLocally = deletedLocally,
            remoteDeletedTombstone = remoteDeletedTombstone,
            syncStatus = syncStatus,
            conflictMessage = conflictMessage,
        )

        val lineEntities = invoice.lineItems.mapIndexed { idx, line ->
            val qty = line.effectiveQuantity()
            val unitMinor = line.resolvedUnitPriceMinor()
                ?: InvoiceDraftLogic.doubleToMinorUnits(line.effectiveUnitPrice())
                ?: 1L
            val lineTotalMinor = line.resolvedLineTotalMinor()
                ?: InvoiceDraftLogic.doubleToMinorUnits(line.price)
                ?: (qty.toLong() * unitMinor)
            LocalInvoiceLineItemEntity(
                workspaceId = workspaceId,
                invoiceId = invoice.id,
                slot = line.slot ?: idx,
                name = line.name.trim(),
                category = InvoiceCategory.fromWire(line.category).wireValue,
                quantity = qty,
                unitPriceMinor = unitMinor,
                lineTotalMinor = lineTotalMinor,
            )
        }

        return entity to lineEntities
    }

    fun toDomainIncome(
        entity: LocalIncomeEntity,
        ownerId: String,
    ): IncomeRecord {
        val createdAt = if (entity.createdAtSeconds != null && entity.createdAtNanos != null) {
            Timestamp(entity.createdAtSeconds, entity.createdAtNanos)
        } else {
            null
        }
        val updatedAt = Timestamp(entity.updatedAtMs / 1000L, ((entity.updatedAtMs % 1000L) * 1_000_000L).toInt())
        return IncomeRecord(
            id = entity.incomeId,
            userId = ownerId,
            amount = InvoiceDraftLogic.minorUnitsToDouble(entity.amountMinor),
            periodType = CyclePeriod.fromWire(entity.periodType).wireValue,
            cycleLabel = entity.cycleLabel,
            cycleStartLabel = entity.cycleStartLabel,
            source = entity.source,
            recordedAtMs = entity.recordedAtMs,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    fun fromDomainIncome(
        workspaceId: String,
        income: IncomeRecord,
        localGeneration: Long,
        syncStatus: String,
        nowMs: Long,
        deletedLocally: Boolean = false,
        conflictMessage: String? = null,
    ): LocalIncomeEntity {
        val amountMinor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(income.amount)
            ?: InvoiceDraftLogic.doubleToMinorUnits(income.amount)
            ?: 0L
        return LocalIncomeEntity(
            workspaceId = workspaceId,
            incomeId = income.id,
            amountMinor = amountMinor,
            periodType = CyclePeriod.fromWire(income.periodType).wireValue,
            cycleLabel = income.cycleLabel.trim(),
            cycleStartLabel = income.cycleStartLabel.trim(),
            source = income.source?.trim()?.takeIf { it.isNotEmpty() },
            recordedAtMs = income.recordedAtMs,
            createdAtSeconds = income.createdAt?.seconds,
            createdAtNanos = income.createdAt?.nanoseconds,
            updatedAtMs = income.updatedAt?.toDate()?.time ?: nowMs,
            localGeneration = localGeneration,
            deletedLocally = deletedLocally,
            syncStatus = syncStatus,
            conflictMessage = conflictMessage,
        )
    }

    fun toDomainUserProfile(workspace: LocalWorkspaceEntity): UserProfile {
        val updatedAt = Timestamp(workspace.updatedAtMs / 1000L, ((workspace.updatedAtMs % 1000L) * 1_000_000L).toInt())
        return UserProfile(
            id = workspace.accountUid ?: workspace.workspaceId,
            userId = workspace.accountUid ?: workspace.workspaceId,
            selectedPeriod = CyclePeriod.fromWire(workspace.selectedPeriod).wireValue,
            seededDefaults = workspace.seededDefaults,
            createdAt = updatedAt,
            updatedAt = updatedAt,
        )
    }
}
