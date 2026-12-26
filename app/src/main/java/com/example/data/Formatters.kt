package com.example.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

object FawateeriFormatters {
    private val usSymbols = DecimalFormatSymbols(Locale.US)
    private val wholeFormat = DecimalFormat("#,##0", usSymbols)
    private val decimalFormat = DecimalFormat("#,##0.00", usSymbols)

    private val arabicMonths = listOf(
        "يناير",
        "فبراير",
        "مارس",
        "أبريل",
        "مايو",
        "يونيو",
        "يوليو",
        "أغسطس",
        "سبتمبر",
        "أكتوبر",
        "نوفمبر",
        "ديسمبر",
    )

    private val arabicIndicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')

    fun formatWholeAmount(amount: Double): String {
        if (!amount.isFinite()) return "0"
        val rounded = kotlin.math.round(amount).toLong()
        return formatWholeLongSafe(rounded)
    }

    fun formatWholeMinor(amountMinor: Long): String {
        val rounded = BigDecimal.valueOf(amountMinor, 2)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
        return formatWholeLongSafe(rounded)
    }

    /**
     * Exact monetary display from canonical minor units (A06):
     * - Omits `.00` ONLY when the value is an exact whole number (`amountMinor % 100L == 0L`).
     * - Otherwise preserves exact two decimal places including `-0.40`, `0.01`, `10.50`.
     * - Safe for `Long.MIN_VALUE` and thread-safe without unsynchronized `DecimalFormat`.
     */
    fun formatExactMinor(amountMinor: Long): String {
        return if (amountMinor % 100L == 0L) {
            formatWholeLongSafe(amountMinor / 100L)
        } else {
            formatMinorAmount(amountMinor)
        }
    }

    /**
     * Exact monetary display from validated Double amount (used for income/legacy displays).
     */
    fun formatExactAmount(amount: Double): String {
        val minor = InvoiceDraftLogic.doubleToMinorUnits(amount) ?: return "0"
        return formatExactMinor(minor)
    }

    fun formatDecimalAmount(amount: Double): String {
        val minor = InvoiceDraftLogic.doubleToMinorUnits(amount) ?: return "0.00"
        return formatMinorAmount(minor)
    }

    fun formatMinorAmount(amountMinor: Long): String {
        val bd = BigDecimal.valueOf(amountMinor, 2)
        val isNegative = bd.signum() < 0
        val absBd = bd.abs()
        val majorBig = absBd.toBigInteger()
        val cents = absBd.remainder(BigDecimal.ONE).movePointRight(2).intValueExact()
        val majorStr = synchronized(wholeFormat) { wholeFormat.format(majorBig) }
        val sign = if (isNegative) "-" else ""
        return "$sign$majorStr.${cents.toString().padStart(2, '0')}"
    }

    private fun formatWholeLongSafe(value: Long): String {
        val bd = BigDecimal.valueOf(value)
        val isNegative = bd.signum() < 0
        val formattedAbs = synchronized(wholeFormat) { wholeFormat.format(bd.abs()) }
        return if (isNegative) "-$formattedAbs" else formattedAbs
    }

    fun formatEditableMinor(amountMinor: Long): String {
        val bd = BigDecimal.valueOf(amountMinor, 2).abs()
        val majorBig = bd.toBigInteger()
        val cents = bd.remainder(BigDecimal.ONE).movePointRight(2).intValueExact()
        return if (cents == 0) {
            majorBig.toString()
        } else if (cents % 10 == 0) {
            "$majorBig.${cents / 10}"
        } else {
            "$majorBig.${cents.toString().padStart(2, '0')}"
        }
    }

    fun toArabicIndicDigits(value: Int): String {
        return value.toString().map { ch ->
            if (ch in '0'..'9') arabicIndicDigits[ch - '0'] else ch
        }.joinToString("")
    }

    fun formatArabicDayMonth(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthIdx = cal.get(Calendar.MONTH).coerceIn(0, 11)
        return "${toArabicIndicDigits(day)} ${arabicMonths[monthIdx]}"
    }

    fun formatArabicFullDate(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = epochMs }
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthIdx = cal.get(Calendar.MONTH).coerceIn(0, 11)
        val year = cal.get(Calendar.YEAR)
        return "${toArabicIndicDigits(day)} ${arabicMonths[monthIdx]} ${toArabicIndicDigits(year)}"
    }

    fun arabicMonthName(monthZeroBased: Int): String = arabicMonths[monthZeroBased.coerceIn(0, 11)]

    fun currentArabicMonthName(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        return arabicMonths[cal.get(Calendar.MONTH).coerceIn(0, 11)]
    }

    fun currentMonthStartArabic(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        return "١ ${currentArabicMonthName(nowMs, timeZone)}"
    }

    fun currentWeekStartArabic(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        return formatArabicDayMonth(startOfWeekMs(nowMs, timeZone), timeZone)
    }

    fun startOfDayMs(
        epochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = epochMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun startOfTodayMs(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long = startOfDayMs(nowMs, timeZone)

    fun startOfNextDayMs(
        epochMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = epochMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
    }

    /**
     * Calendar week window starting on Saturday (standard Arabic week start) or the start of
     * the current calendar week in device timezone, using Calendar arithmetic (DST-safe).
     */
    fun startOfWeekMs(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            firstDayOfWeek = Calendar.SATURDAY
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            val currentDow = get(Calendar.DAY_OF_WEEK)
            val diff = (currentDow - Calendar.SATURDAY + 7) % 7
            add(Calendar.DAY_OF_YEAR, -diff)
        }.timeInMillis
    }

    fun startOfMonthMs(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun formatArabicProductCount(count: Int): String = when {
        count == 0 -> "لا توجد منتجات"
        count == 1 -> "منتج واحد"
        count == 2 -> "منتجان"
        count in 3..10 -> "$count منتجات"
        else -> "$count منتج"
    }

    fun formatArabicInvoiceCount(count: Int): String = when {
        count == 0 -> "لا توجد فواتير"
        count == 1 -> "فاتورة واحدة"
        count == 2 -> "فاتورتان"
        count in 3..10 -> "$count فواتير"
        else -> "$count فاتورة"
    }

    fun categoryArabicName(category: InvoiceCategory): String = when (category) {
        InvoiceCategory.GROCERIES -> "مواد غذائية"
        InvoiceCategory.CLEANING -> "منظفات"
        InvoiceCategory.TRANSPORT -> "مواصلات"
        InvoiceCategory.SERVICES -> "خدمات"
        InvoiceCategory.CLOTHING_SHOES -> "ملابس وأحذية"
        InvoiceCategory.OTHER -> "أخرى"
    }
}
