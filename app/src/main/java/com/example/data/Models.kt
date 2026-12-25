package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class CyclePeriod(val wireValue: String) {
    MONTHLY("MONTHLY"),
    WEEKLY("WEEKLY");

    companion object {
        fun fromWire(raw: String?): CyclePeriod =
            entries.firstOrNull { it.wireValue == raw } ?: MONTHLY
    }
}

enum class InvoiceCategory(val wireValue: String) {
    GROCERIES("GROCERIES"),
    CLEANING("CLEANING"),
    TRANSPORT("TRANSPORT"),
    SERVICES("SERVICES"),
    CLOTHING_SHOES("CLOTHING_SHOES"),
    OTHER("OTHER");

    companion object {
        fun fromWire(raw: String?): InvoiceCategory =
            entries.firstOrNull { it.wireValue == raw } ?: OTHER
    }
}

enum class InvoiceCurrencyCode(
    val wireValue: String,
    val defaultSymbol: String,
) {
    TRY("TRY", "\u20BA"),
    USD("USD", "$"),
    EUR("EUR", "\u20AC"),
    CUSTOM("CUSTOM", "");

    companion object {
        fun fromWire(raw: String?): InvoiceCurrencyCode =
            entries.firstOrNull { it.wireValue == raw?.trim()?.uppercase() } ?: TRY
    }
}

enum class InvoiceSortOrder {
    NEWEST,
    HIGHEST_AMOUNT,
    LOWEST_AMOUNT,
}

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val selectedPeriod: String = CyclePeriod.MONTHLY.wireValue,
    val seededDefaults: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class InvoiceLineItem(
    val name: String = "",
    val price: Double = 0.0,
    val category: String = InvoiceCategory.GROCERIES.wireValue,
    val quantity: Int = 1,
    val unitPrice: Double? = null,
) {
    fun effectiveQuantity(): Int = if (quantity >= 1) quantity else 1

    fun effectiveUnitPrice(): Double {
        val explicit = unitPrice
        if (explicit != null && explicit.isFinite() && explicit > 0.0) {
            return explicit
        }
        val qty = effectiveQuantity()
        return if (qty > 1 && price.isFinite() && price > 0.0) {
            price / qty
        } else {
            price
        }
    }

    fun toMap(): Map<String, Any> {
        val qty = effectiveQuantity()
        val resolvedUnit = effectiveUnitPrice()
        return mapOf(
            "name" to name.trim().take(InvoiceDraftLogic.MAX_ITEM_NAME_LENGTH),
            "price" to price,
            "category" to InvoiceCategory.fromWire(category).wireValue,
            "quantity" to qty,
            "unitPrice" to resolvedUnit,
        )
    }
}

@Keep
@IgnoreExtraProperties
data class Invoice(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val amount: Double = 0.0,
    val categories: List<String> = listOf(InvoiceCategory.GROCERIES.wireValue),
    val hasReceiptPhoto: Boolean = false,
    val invoiceDateMs: Long = 0L,
    val notes: String? = null,
    val receiptPhotoUri: String? = null,
    val lineItems: List<InvoiceLineItem> = emptyList(),
    val currencyCode: String? = null,
    val customCurrencyLabel: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun parsedCategories(): List<InvoiceCategory> {
        val mapped = categories.map { InvoiceCategory.fromWire(it) }.distinct()
        return if (mapped.isEmpty()) listOf(InvoiceCategory.OTHER) else mapped
    }

    fun isMixed(): Boolean = parsedCategories().size > 1

    fun resolvedCurrencyCode(): InvoiceCurrencyCode = InvoiceCurrencyCode.fromWire(currencyCode)

    fun isTryCurrency(): Boolean = resolvedCurrencyCode() == InvoiceCurrencyCode.TRY

    fun displayCurrencySymbol(): String {
        val code = resolvedCurrencyCode()
        return if (code == InvoiceCurrencyCode.CUSTOM) {
            customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "عملة"
        } else {
            code.defaultSymbol
        }
    }

    fun currencyGroupingKey(): String {
        val code = resolvedCurrencyCode()
        return if (code == InvoiceCurrencyCode.CUSTOM) {
            "CUSTOM:${displayCurrencySymbol()}"
        } else {
            code.wireValue
        }
    }
}

@Keep
@IgnoreExtraProperties
data class IncomeRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val amount: Double = 0.0,
    val periodType: String = CyclePeriod.MONTHLY.wireValue,
    val cycleLabel: String = "",
    val cycleStartLabel: String = "",
    val source: String? = null,
    val recordedAtMs: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun parsedPeriod(): CyclePeriod = CyclePeriod.fromWire(periodType)
}
