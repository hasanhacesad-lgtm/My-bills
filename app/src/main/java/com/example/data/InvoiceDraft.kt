package com.example.data

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs

enum class DraftFieldError {
    NAME,
    QUANTITY,
    UNIT_PRICE,
    CATEGORY,
    CURRENCY,
    ROW_LIMIT,
    EMPTY_INVOICE,
    TOTAL_OVERFLOW,
    LEGACY_RECONCILIATION,
}

data class DraftLineItem(
    val id: Long,
    val name: String = "",
    val quantityText: String = "1",
    val unitPriceText: String = "",
    val category: InvoiceCategory? = null,
) {
    /**
     * A row is ignored ONLY when it is completely untouched placeholder state:
     * blank name, blank unit price, no category selected, and default quantity "1" (Arabic/Persian/ASCII).
     */
    fun isUntouchedPlaceholder(): Boolean {
        val normQty = InvoiceDraftLogic.normalizeDigits(quantityText.trim())
        return name.isBlank() &&
            unitPriceText.isBlank() &&
            category == null &&
            normQty == "1"
    }
}

data class DraftCategoryAnalysis(
    val category: InvoiceCategory?,
    val amountMinor: Long,
    val percentage: Double,
)

data class DraftLiveSummary(
    val totalMinor: Long,
    val activeRowCount: Int,
    val pricedRowCount: Int,
    val hasOverflow: Boolean,
    val categoryBreakdown: List<DraftCategoryAnalysis>,
)

data class InvoiceDraftInit(
    val rows: List<DraftLineItem>,
    val nextRowId: Long,
    val currencyCode: InvoiceCurrencyCode,
    val customCurrencyLabel: String,
    val legacyReconciliationRequired: Boolean,
    val legacyOriginalAmountMinor: Long?,
    val legacyReasonMessage: String?,
)

data class ValidatedInvoiceSnapshot(
    val title: String,
    val amount: Double,
    val amountMinor: Long,
    val categories: List<InvoiceCategory>,
    val lineItems: List<InvoiceLineItem>,
    val currencyCode: InvoiceCurrencyCode,
    val customCurrencyLabel: String?,
    val hasReceiptPhoto: Boolean,
    val receiptPhotoUri: String?,
    val notes: String?,
    val invoiceDateMs: Long,
)

sealed interface DraftValidationResult {
    data class Valid(val snapshot: ValidatedInvoiceSnapshot) : DraftValidationResult
    data class Invalid(
        val field: DraftFieldError,
        val message: String,
        val rowId: Long? = null,
    ) : DraftValidationResult
}

sealed interface MoneyParseResult {
    data class Valid(val minorUnits: Long) : MoneyParseResult
    data class Invalid(val message: String) : MoneyParseResult
}

sealed interface QuantityParseResult {
    data class Valid(val quantity: Int) : QuantityParseResult
    data class Invalid(val message: String) : QuantityParseResult
}

sealed interface CustomCurrencyResult {
    data class Valid(val label: String) : CustomCurrencyResult
    data class Invalid(val message: String) : CustomCurrencyResult
}

object InvoiceDraftLogic {
    const val MAX_LINE_ITEMS = 30
    const val MAX_CATEGORIES = 6
    const val MAX_ITEM_NAME_LENGTH = 80
    const val MAX_TITLE_LENGTH = 150
    const val MAX_CUSTOM_CURRENCY_LENGTH = 10
    const val MAX_QUANTITY = 999_999
    const val MAX_INVOICE_AMOUNT_MINOR = 10_000_000_000L // 100,000,000.00
    const val MAX_INVOICE_AMOUNT_DOUBLE = 100_000_000.0

    private val SAFE_MONEY_REGEX = Regex("^\\d+([.,]\\d{1,2})?$")
    private val POSITIVE_INT_REGEX = Regex("^\\d+$")

    fun normalizeDigits(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                '\u066B' -> sb.append('.') // Arabic decimal separator ٫
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun doubleToMinorUnits(amount: Double): Long? {
        if (!amount.isFinite()) return null
        return try {
            BigDecimal.valueOf(amount)
                .movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    fun minorUnitsToDouble(minorUnits: Long): Double {
        return BigDecimal.valueOf(minorUnits, 2).toDouble()
    }

    fun parsePositiveMoneyMinor(raw: String): MoneyParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return MoneyParseResult.Invalid("يرجى إدخال السعر")
        }
        val normalized = normalizeDigits(trimmed)
        if (normalized.startsWith("-") || normalized.startsWith("+")) {
            return MoneyParseResult.Invalid("يجب أن يكون السعر رقماً موجباً")
        }
        if (normalized.contains('\u066C')) {
            return MoneyParseResult.Invalid("صيغة السعر غير واضحة؛ أدخل الرقم بدون فواصل آلاف")
        }
        val dotCount = normalized.count { it == '.' }
        val commaCount = normalized.count { it == ',' }
        if ((dotCount > 0 && commaCount > 0) || dotCount > 1 || commaCount > 1) {
            return MoneyParseResult.Invalid("صيغة السعر غير واضحة؛ استخدم فاصلاً عشرياً واحداً فقط")
        }
        if (!SAFE_MONEY_REGEX.matches(normalized)) {
            return MoneyParseResult.Invalid("أدخل سعراً صحيحاً بحد أقصى خانتين عشريتين")
        }
        val canonical = normalized.replace(',', '.')
        val bd = try {
            BigDecimal(canonical)
        } catch (_: NumberFormatException) {
            return MoneyParseResult.Invalid("صيغة السعر غير صالحة")
        }
        val minorBd = bd.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY)
        if (minorBd <= BigDecimal.ZERO) {
            return MoneyParseResult.Invalid("يجب أن يكون السعر أكبر من صفر")
        }
        if (minorBd > BigDecimal.valueOf(MAX_INVOICE_AMOUNT_MINOR)) {
            return MoneyParseResult.Invalid("المبلغ يتجاوز الحد الأقصى المسموح به")
        }
        return MoneyParseResult.Valid(minorBd.longValueExact())
    }

    fun parsePositiveQuantity(raw: String): QuantityParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return QuantityParseResult.Invalid("يرجى إدخال الكمية")
        }
        val normalized = normalizeDigits(trimmed)
        if (!POSITIVE_INT_REGEX.matches(normalized)) {
            return QuantityParseResult.Invalid("يجب أن تكون الكمية عدداً صحيحاً موجباً")
        }
        val parsedLong = normalized.toLongOrNull()
            ?: return QuantityParseResult.Invalid("الكمية كبيرة جداً")
        if (parsedLong <= 0L) {
            return QuantityParseResult.Invalid("يجب أن تكون الكمية ١ أو أكثر")
        }
        if (parsedLong > MAX_QUANTITY) {
            return QuantityParseResult.Invalid("الكمية تتجاوز الحد المسموح به")
        }
        return QuantityParseResult.Valid(parsedLong.toInt())
    }

    fun validateCustomCurrencyLabel(raw: String): CustomCurrencyResult {
        val hasUnsafeChar = raw.any { ch ->
            ch.isISOControl() ||
                Character.getType(ch) == Character.FORMAT.toInt() ||
                Character.getType(ch) == Character.SURROGATE.toInt() ||
                ch == '\n' || ch == '\r' || ch == '\t'
        }
        if (hasUnsafeChar) {
            return CustomCurrencyResult.Invalid("يحتوي اسم العملة على رموز غير مسموح بها")
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return CustomCurrencyResult.Invalid("يرجى إدخال رمز أو اسم العملة المخصصة")
        }
        if (trimmed.length > MAX_CUSTOM_CURRENCY_LENGTH) {
            return CustomCurrencyResult.Invalid("الحد الأقصى للعملة المخصصة ١٠ أحرف")
        }
        return CustomCurrencyResult.Valid(trimmed)
    }

    fun resolveCurrencySymbol(
        currencyCode: InvoiceCurrencyCode,
        customCurrencyLabel: String?,
    ): String {
        return when (currencyCode) {
            InvoiceCurrencyCode.CUSTOM -> customCurrencyLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "عملة"
            else -> currencyCode.defaultSymbol
        }
    }

    fun multiplyExactMinor(quantity: Int, unitPriceMinor: Long): Long? {
        if (quantity <= 0 || unitPriceMinor <= 0L) return null
        val product = BigDecimal.valueOf(quantity.toLong())
            .multiply(BigDecimal.valueOf(unitPriceMinor))
        if (product > BigDecimal.valueOf(MAX_INVOICE_AMOUNT_MINOR)) return null
        return try {
            product.longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    fun lineTotalMinorForRow(row: DraftLineItem): Long? {
        val qty = (parsePositiveQuantity(row.quantityText) as? QuantityParseResult.Valid)?.quantity ?: return null
        val unitMinor = (parsePositiveMoneyMinor(row.unitPriceText) as? MoneyParseResult.Valid)?.minorUnits ?: return null
        return multiplyExactMinor(qty, unitMinor)
    }

    fun draftFromInvoice(invoice: Invoice?): InvoiceDraftInit {
        if (invoice == null) {
            return InvoiceDraftInit(
                rows = listOf(DraftLineItem(id = 1L)),
                nextRowId = 2L,
                currencyCode = InvoiceCurrencyCode.TRY,
                customCurrencyLabel = "",
                legacyReconciliationRequired = false,
                legacyOriginalAmountMinor = null,
                legacyReasonMessage = null,
            )
        }

        val resolvedCode = invoice.resolvedCurrencyCode()
        val customLabel = if (resolvedCode == InvoiceCurrencyCode.CUSTOM) {
            invoice.customCurrencyLabel?.trim().orEmpty()
        } else {
            ""
        }
        val invoiceAmountMinor = doubleToMinorUnits(invoice.amount) ?: 0L

        if (invoice.lineItems.isNotEmpty()) {
            var nextId = 1L
            var itemsSumMinor = 0L
            val rows = invoice.lineItems.map { item ->
                val qty = item.effectiveQuantity()
                val unitPriceMinor = doubleToMinorUnits(item.effectiveUnitPrice()) ?: 0L
                val lineMinor = doubleToMinorUnits(item.price) ?: 0L
                itemsSumMinor += lineMinor
                DraftLineItem(
                    id = nextId++,
                    name = item.name,
                    quantityText = qty.toString(),
                    unitPriceText = if (unitPriceMinor > 0L) FawateeriFormatters.formatEditableMinor(unitPriceMinor) else "",
                    category = InvoiceCategory.fromWire(item.category),
                )
            }
            val mismatch = abs(itemsSumMinor - invoiceAmountMinor) > 1L
            return InvoiceDraftInit(
                rows = rows,
                nextRowId = nextId,
                currencyCode = resolvedCode,
                customCurrencyLabel = customLabel,
                legacyReconciliationRequired = mismatch,
                legacyOriginalAmountMinor = invoiceAmountMinor,
                legacyReasonMessage = if (mismatch) {
                    "مجموع المنتجات (${FawateeriFormatters.formatMinorAmount(itemsSumMinor)}) لا يطابق الإجمالي السابق المحفوظ (${FawateeriFormatters.formatMinorAmount(invoiceAmountMinor)}). راجع البنود ثم أكد التحديث."
                } else {
                    null
                },
            )
        }

        val parsedCategories = invoice.parsedCategories()
        return if (parsedCategories.size == 1 && invoiceAmountMinor > 0L) {
            InvoiceDraftInit(
                rows = listOf(
                    DraftLineItem(
                        id = 1L,
                        name = invoice.title.take(MAX_ITEM_NAME_LENGTH),
                        quantityText = "1",
                        unitPriceText = FawateeriFormatters.formatEditableMinor(invoiceAmountMinor),
                        category = parsedCategories.first(),
                    )
                ),
                nextRowId = 2L,
                currencyCode = resolvedCode,
                customCurrencyLabel = customLabel,
                legacyReconciliationRequired = false,
                legacyOriginalAmountMinor = invoiceAmountMinor,
                legacyReasonMessage = null,
            )
        } else {
            InvoiceDraftInit(
                rows = listOf(DraftLineItem(id = 1L)),
                nextRowId = 2L,
                currencyCode = resolvedCode,
                customCurrencyLabel = customLabel,
                legacyReconciliationRequired = true,
                legacyOriginalAmountMinor = invoiceAmountMinor,
                legacyReasonMessage = "هذه فاتورة سابقة مختلطة بدون تفصيل منتجات (الإجمالي المحفوظ: ${FawateeriFormatters.formatMinorAmount(invoiceAmountMinor)}). أدخل المنتجات وتصنيفاتها يدوياً قبل الحفظ.",
            )
        }
    }

    fun calculateLiveSummary(rows: List<DraftLineItem>): DraftLiveSummary {
        var totalMinor = 0L
        var pricedCount = 0
        var hasOverflow = false
        val byCategory = linkedMapOf<InvoiceCategory?, Long>()

        val activeRowCount = rows.count { !it.isUntouchedPlaceholder() }

        for (row in rows) {
            val lineMinor = lineTotalMinorForRow(row) ?: continue
            if (totalMinor + lineMinor > MAX_INVOICE_AMOUNT_MINOR) {
                hasOverflow = true
                continue
            }
            totalMinor += lineMinor
            pricedCount++
            byCategory[row.category] = (byCategory[row.category] ?: 0L) + lineMinor
        }

        val breakdown = if (totalMinor > 0L) {
            byCategory.entries
                .sortedByDescending { it.value }
                .map { (cat, sumMinor) ->
                    DraftCategoryAnalysis(
                        category = cat,
                        amountMinor = sumMinor,
                        percentage = (sumMinor.toDouble() / totalMinor.toDouble()) * 100.0,
                    )
                }
        } else {
            emptyList()
        }

        return DraftLiveSummary(
            totalMinor = totalMinor,
            activeRowCount = activeRowCount,
            pricedRowCount = pricedCount,
            hasOverflow = hasOverflow,
            categoryBreakdown = breakdown,
        )
    }

    fun deriveInvoiceTitle(itemNames: List<String>): String {
        val cleaned = itemNames.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        val joined = cleaned.joinToString("، ")
        if (joined.length <= MAX_TITLE_LENGTH) return joined

        val sb = StringBuilder()
        for (name in cleaned) {
            val separator = if (sb.isEmpty()) "" else "، "
            if (sb.length + separator.length + name.length <= MAX_TITLE_LENGTH - 1) {
                sb.append(separator).append(name)
            } else {
                break
            }
        }
        return if (sb.isNotEmpty()) {
            "${sb}…"
        } else {
            cleaned.first().take(MAX_TITLE_LENGTH)
        }
    }

    fun validateAndBuildSnapshot(
        rows: List<DraftLineItem>,
        currencyCode: InvoiceCurrencyCode,
        customCurrencyLabel: String,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        invoiceDateMs: Long,
        legacyReconciliationRequired: Boolean = false,
        legacyReconciliationAcknowledged: Boolean = true,
    ): DraftValidationResult {
        if (legacyReconciliationRequired && !legacyReconciliationAcknowledged) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.LEGACY_RECONCILIATION,
                message = "يرجى تأكيد ومراجعة مبالغ الفاتورة السابقة قبل الحفظ",
            )
        }

        val normalizedCustomLabel: String? = if (currencyCode == InvoiceCurrencyCode.CUSTOM) {
            when (val res = validateCustomCurrencyLabel(customCurrencyLabel)) {
                is CustomCurrencyResult.Valid -> res.label
                is CustomCurrencyResult.Invalid -> return DraftValidationResult.Invalid(
                    field = DraftFieldError.CURRENCY,
                    message = res.message,
                )
            }
        } else {
            null
        }

        if (rows.size > MAX_LINE_ITEMS) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.ROW_LIMIT,
                message = "الحد الأقصى هو ٣٠ منتجاً في الفاتورة الواحدة",
            )
        }

        val activeRows = rows.filterNot { it.isUntouchedPlaceholder() }
        if (activeRows.isEmpty()) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.EMPTY_INVOICE,
                message = "يرجى إضافة منتج واحد على الأقل مع السعر والتصنيف",
            )
        }
        if (activeRows.size > MAX_LINE_ITEMS) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.ROW_LIMIT,
                message = "الحد الأقصى هو ٣٠ منتجاً في الفاتورة الواحدة",
            )
        }

        val validatedItems = mutableListOf<InvoiceLineItem>()
        val categoriesInOrder = linkedSetOf<InvoiceCategory>()
        var totalMinor = 0L

        for ((idx, row) in activeRows.withIndex()) {
            val rowNum = FawateeriFormatters.toArabicIndicDigits(idx + 1)
            val cleanName = row.name.trim()
            if (cleanName.isEmpty()) {
                return DraftValidationResult.Invalid(
                    field = DraftFieldError.NAME,
                    message = "يرجى إدخال اسم المنتج في السطر $rowNum",
                    rowId = row.id,
                )
            }
            if (cleanName.length > MAX_ITEM_NAME_LENGTH) {
                return DraftValidationResult.Invalid(
                    field = DraftFieldError.NAME,
                    message = "اسم المنتج في السطر $rowNum يتجاوز ٨٠ حرفاً",
                    rowId = row.id,
                )
            }

            val qty = when (val qRes = parsePositiveQuantity(row.quantityText)) {
                is QuantityParseResult.Valid -> qRes.quantity
                is QuantityParseResult.Invalid -> return DraftValidationResult.Invalid(
                    field = DraftFieldError.QUANTITY,
                    message = "الكمية في السطر $rowNum: ${qRes.message}",
                    rowId = row.id,
                )
            }

            val unitMinor = when (val pRes = parsePositiveMoneyMinor(row.unitPriceText)) {
                is MoneyParseResult.Valid -> pRes.minorUnits
                is MoneyParseResult.Invalid -> return DraftValidationResult.Invalid(
                    field = DraftFieldError.UNIT_PRICE,
                    message = "السعر في السطر $rowNum: ${pRes.message}",
                    rowId = row.id,
                )
            }

            val category = row.category ?: return DraftValidationResult.Invalid(
                field = DraftFieldError.CATEGORY,
                message = "يرجى اختيار تصنيف للمنتج في السطر $rowNum",
                rowId = row.id,
            )

            val lineMinor = multiplyExactMinor(qty, unitMinor)
                ?: return DraftValidationResult.Invalid(
                    field = DraftFieldError.TOTAL_OVERFLOW,
                    message = "إجمالي السطر $rowNum يتجاوز الحد الأقصى المسموح به",
                    rowId = row.id,
                )

            if (totalMinor + lineMinor > MAX_INVOICE_AMOUNT_MINOR) {
                return DraftValidationResult.Invalid(
                    field = DraftFieldError.TOTAL_OVERFLOW,
                    message = "إجمالي الفاتورة يتجاوز الحد الأقصى المسموح به",
                    rowId = row.id,
                )
            }
            totalMinor += lineMinor
            categoriesInOrder.add(category)

            validatedItems.add(
                InvoiceLineItem(
                    name = cleanName,
                    price = minorUnitsToDouble(lineMinor),
                    category = category.wireValue,
                    quantity = qty,
                    unitPrice = minorUnitsToDouble(unitMinor),
                )
            )
        }

        val derivedTitle = deriveInvoiceTitle(validatedItems.map { it.name })
        if (derivedTitle.isEmpty()) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.NAME,
                message = "تعذر إنشاء وصف للفاتورة",
            )
        }

        val categoriesList = categoriesInOrder.toList()
        if (categoriesList.isEmpty() || categoriesList.size > MAX_CATEGORIES) {
            return DraftValidationResult.Invalid(
                field = DraftFieldError.CATEGORY,
                message = "عدد التصنيفات غير صالح",
            )
        }

        val safeDateMs = if (invoiceDateMs > 0L) invoiceDateMs else System.currentTimeMillis()
        val cleanNotes = notes?.trim()?.take(500)?.takeIf { it.isNotEmpty() }
        val cleanReceiptUri = if (hasReceiptPhoto) {
            receiptPhotoUri?.trim()?.take(1000)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        return DraftValidationResult.Valid(
            ValidatedInvoiceSnapshot(
                title = derivedTitle,
                amount = minorUnitsToDouble(totalMinor),
                amountMinor = totalMinor,
                categories = categoriesList,
                lineItems = validatedItems,
                currencyCode = currencyCode,
                customCurrencyLabel = normalizedCustomLabel,
                hasReceiptPhoto = hasReceiptPhoto,
                receiptPhotoUri = cleanReceiptUri,
                notes = cleanNotes,
                invoiceDateMs = safeDateMs,
            )
        )
    }

    /**
     * Repository-level defensive validation before any Firestore create/update write.
     * Refuses silent truncation and enforces consistency between amount, categories, currency, and lineItems.
     */
    fun validateSnapshotForPersistence(
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        lineItems: List<InvoiceLineItem>,
        currencyCode: InvoiceCurrencyCode,
        customCurrencyLabel: String?,
        invoiceDateMs: Long,
    ): ValidatedInvoiceSnapshot {
        val cleanTitle = title.trim()
        require(cleanTitle.isNotEmpty() && cleanTitle.length <= MAX_TITLE_LENGTH) {
            "Title must be between 1 and $MAX_TITLE_LENGTH characters"
        }
        val amountMinor = doubleToMinorUnits(amount)
            ?: throw IllegalArgumentException("Amount must be finite")
        require(amountMinor in 1L..MAX_INVOICE_AMOUNT_MINOR) {
            "Amount out of bounds"
        }
        val distinctCategories = categories.distinct()
        require(distinctCategories.isNotEmpty() && distinctCategories.size <= MAX_CATEGORIES) {
            "Categories count must be between 1 and $MAX_CATEGORIES"
        }
        require(lineItems.size <= MAX_LINE_ITEMS) {
            "Line items cannot exceed $MAX_LINE_ITEMS"
        }
        require(invoiceDateMs in 1L..4_102_444_800_000L) {
            "Invoice date out of bounds"
        }

        val validatedCustomLabel: String? = if (currencyCode == InvoiceCurrencyCode.CUSTOM) {
            when (val res = validateCustomCurrencyLabel(customCurrencyLabel.orEmpty())) {
                is CustomCurrencyResult.Valid -> res.label
                is CustomCurrencyResult.Invalid -> throw IllegalArgumentException(res.message)
            }
        } else {
            require(customCurrencyLabel.isNullOrBlank()) {
                "Custom currency label is only allowed when currencyCode is CUSTOM"
            }
            null
        }

        if (lineItems.isNotEmpty()) {
            var lineSumMinor = 0L
            val itemCategories = linkedSetOf<InvoiceCategory>()
            lineItems.forEach { item ->
                val itemName = item.name.trim()
                require(itemName.isNotEmpty() && itemName.length <= MAX_ITEM_NAME_LENGTH) {
                    "Line item name invalid"
                }
                val qty = item.quantity
                require(qty in 1..MAX_QUANTITY) {
                    "Line item quantity must be positive integer"
                }
                val unitPrice = item.effectiveUnitPrice()
                val unitMinor = doubleToMinorUnits(unitPrice)
                    ?: throw IllegalArgumentException("Line item unit price must be finite")
                require(unitMinor in 1L..MAX_INVOICE_AMOUNT_MINOR) {
                    "Line item unit price out of bounds"
                }
                val expectedLineMinor = multiplyExactMinor(qty, unitMinor)
                    ?: throw IllegalArgumentException("Line item total overflow")
                val actualLineMinor = doubleToMinorUnits(item.price)
                    ?: throw IllegalArgumentException("Line item total must be finite")
                require(abs(expectedLineMinor - actualLineMinor) <= 1L) {
                    "Line item price ($actualLineMinor) does not equal quantity * unitPrice ($expectedLineMinor)"
                }
                lineSumMinor += actualLineMinor
                itemCategories.add(InvoiceCategory.fromWire(item.category))
            }
            require(abs(lineSumMinor - amountMinor) <= 1L) {
                "Invoice amount ($amountMinor) does not match line items sum ($lineSumMinor)"
            }
            require(distinctCategories.toSet() == itemCategories) {
                "Invoice categories do not match line item categories"
            }
        }

        return ValidatedInvoiceSnapshot(
            title = cleanTitle,
            amount = minorUnitsToDouble(amountMinor),
            amountMinor = amountMinor,
            categories = distinctCategories,
            lineItems = lineItems,
            currencyCode = currencyCode,
            customCurrencyLabel = validatedCustomLabel,
            hasReceiptPhoto = false,
            receiptPhotoUri = null,
            notes = null,
            invoiceDateMs = invoiceDateMs,
        )
    }
}
