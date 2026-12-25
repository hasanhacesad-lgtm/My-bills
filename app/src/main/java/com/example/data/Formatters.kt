package com.example.data

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Calendar
import java.util.Locale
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
        val rounded = kotlin.math.round(amount).toLong()
        return if (rounded < 0) "-${wholeFormat.format(abs(rounded))}" else wholeFormat.format(rounded)
    }

    fun formatDecimalAmount(amount: Double): String {
        return decimalFormat.format(amount)
    }

    fun toArabicIndicDigits(value: Int): String {
        return value.toString().map { ch ->
            if (ch in '0'..'9') arabicIndicDigits[ch - '0'] else ch
        }.joinToString("")
    }

    fun formatArabicDayMonth(epochMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMs }
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthIdx = cal.get(Calendar.MONTH).coerceIn(0, 11)
        return "${toArabicIndicDigits(day)} ${arabicMonths[monthIdx]}"
    }

    fun currentArabicMonthName(): String {
        val cal = Calendar.getInstance()
        return arabicMonths[cal.get(Calendar.MONTH).coerceIn(0, 11)]
    }

    fun currentMonthStartArabic(): String {
        return "١ ${currentArabicMonthName()}"
    }

    fun currentWeekStartArabic(): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -6)
        return formatArabicDayMonth(cal.timeInMillis)
    }

    fun startOfTodayMs(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun startOfWeekMs(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -6)
        }.timeInMillis
    }

    fun startOfMonthMs(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}
