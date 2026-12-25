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
    OTHER("OTHER");

    companion object {
        fun fromWire(raw: String?): InvoiceCategory =
            entries.firstOrNull { it.wireValue == raw } ?: OTHER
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
) {
    fun toMap(): Map<String, Any> = mapOf(
        "name" to name.trim().take(80),
        "price" to price,
        "category" to InvoiceCategory.fromWire(category).wireValue,
    )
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
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun parsedCategories(): List<InvoiceCategory> {
        val mapped = categories.map { InvoiceCategory.fromWire(it) }.distinct()
        return if (mapped.isEmpty()) listOf(InvoiceCategory.OTHER) else mapped
    }

    fun isMixed(): Boolean = parsedCategories().size > 1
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
