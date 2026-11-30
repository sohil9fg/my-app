package com.hadafmand.app.core.calendar

/**
 * Days of the week ordered according to the Iranian school calendar (Saturday = 0 .. Friday = 6).
 */
enum class IranWeekday(
    val indexFromSaturday: Int,
    val persianName: String,
    val shortPersianName: String,
    val isStandardWeekend: Boolean = false
) {
    SATURDAY(0, "شنبه", "ش"),
    SUNDAY(1, "یکشنبه", "ی"),
    MONDAY(2, "دوشنبه", "د"),
    TUESDAY(3, "سه‌شنبه", "س"),
    WEDNESDAY(4, "چهارشنبه", "چ"),
    THURSDAY(5, "پنجشنبه", "پ"),
    FRIDAY(6, "جمعه", "ج", isStandardWeekend = true);

    companion object {
        fun fromIndexFromSaturday(index: Int): IranWeekday =
            entries.firstOrNull { it.indexFromSaturday == index }
                ?: throw IllegalArgumentException("Invalid IranWeekday index: $index (expected 0..6)")
    }
}

/**
 * Twelve months of the Solar Hijri (Jalali) calendar.
 */
enum class JalaliMonth(
    val number: Int,
    val persianName: String
) {
    FARVARDIN(1, "فروردین"),
    ORDIBEHESHT(2, "اردیبهشت"),
    KHORDAD(3, "خرداد"),
    TIR(4, "تیر"),
    MORDAD(5, "مرداد"),
    SHAHRIVAR(6, "شهریور"),
    MEHR(7, "مهر"),
    ABAN(8, "آبان"),
    AZAR(9, "آذر"),
    DEY(10, "دی"),
    BAHMAN(11, "بهمن"),
    ESFAND(12, "اسفند");

    companion object {
        fun fromNumber(month: Int): JalaliMonth =
            entries.firstOrNull { it.number == month }
                ?: throw IllegalArgumentException("Invalid Jalali month number: $month (expected 1..12)")
    }
}

/**
 * Immutable Solar Hijri (Jalali) calendar date value.
 *
 * Full calendar validity (such as Esfand 30 in leap vs non-leap years) is enforced by
 * [JalaliCalendarEngine.validateDate] and [JalaliDateIntValidator].
 */
data class JalaliDate(
    val year: Int,
    val month: Int,
    val day: Int
) : Comparable<JalaliDate> {

    init {
        require(year in MIN_SUPPORTED_YEAR..MAX_SUPPORTED_YEAR) {
            "Jalali year $year is outside supported range [$MIN_SUPPORTED_YEAR..$MAX_SUPPORTED_YEAR]"
        }
        require(month in 1..12) {
            "Jalali month $month is invalid (expected 1..12)"
        }
        val structuralMaxDay = when (month) {
            in 1..6 -> 31
            in 7..11 -> 30
            else -> 30 // Exact 29 vs 30 check for Esfand requires JalaliCalendarEngine
        }
        require(day in 1..structuralMaxDay) {
            "Jalali day $day is invalid for month $month (expected 1..$structuralMaxDay)"
        }
    }

    val jalaliMonth: JalaliMonth
        get() = JalaliMonth.fromNumber(month)

    /**
     * Canonical integer date representation in YYYYMMDD format (e.g., 14040101),
     * designed for lexicographical/numeric ordering and B-Tree indexing in Room/SQLite.
     */
    fun toInt(): Int = year * 10_000 + month * 100 + day

    fun toSlashString(): String =
        "${year.toString().padStart(4, '0')}/${month.toString().padStart(2, '0')}/${day.toString().padStart(2, '0')}"

    fun toPersianDisplayString(): String =
        "${toPersianDigits(day.toString())} ${jalaliMonth.persianName} ${toPersianDigits(year.toString())}"

    override fun compareTo(other: JalaliDate): Int = toInt().compareTo(other.toInt())

    companion object {
        const val MIN_SUPPORTED_YEAR: Int = 1200
        const val MAX_SUPPORTED_YEAR: Int = 1600

        fun toPersianDigits(input: String): String {
            val builder = StringBuilder(input.length)
            for (ch in input) {
                builder.append(
                    if (ch in '0'..'9') ('۰'.code + (ch - '0')).toChar() else ch
                )
            }
            return builder.toString()
        }
    }
}

/**
 * Immutable proleptic Gregorian calendar date value.
 */
data class GregorianDate(
    val year: Int,
    val month: Int,
    val day: Int
) : Comparable<GregorianDate> {

    init {
        require(month in 1..12) {
            "Gregorian month $month is invalid (expected 1..12)"
        }
        val maxDay = daysInGregorianMonth(year, month)
        require(day in 1..maxDay) {
            "Gregorian day $day is invalid for $year-$month (expected 1..$maxDay)"
        }
    }

    fun toIsoString(): String =
        "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    override fun compareTo(other: GregorianDate): Int {
        if (year != other.year) return year.compareTo(other.year)
        if (month != other.month) return month.compareTo(other.month)
        return day.compareTo(other.day)
    }

    companion object {
        fun isGregorianLeapYear(year: Int): Boolean =
            (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

        fun daysInGregorianMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isGregorianLeapYear(year)) 29 else 28
            else -> throw IllegalArgumentException("Invalid Gregorian month: $month")
        }
    }
}

/**
 * Strict parser and validator for canonical YYYYMMDD [JalaliDateInt] values.
 */
object JalaliDateIntValidator {

    fun parseOrThrow(dateInt: Int, engine: JalaliCalendarEngine): JalaliDate {
        require(dateInt in 12_000_101..16_001_230) {
            "JalaliDateInt $dateInt is outside supported YYYYMMDD bounds"
        }
        val year = dateInt / 10_000
        val month = (dateInt % 10_000) / 100
        val day = dateInt % 100
        return engine.createValidatedDate(year, month, day)
    }

    fun isValid(dateInt: Int, engine: JalaliCalendarEngine): Boolean =
        runCatching { parseOrThrow(dateInt, engine) }.isSuccess

    fun requireValid(dateInt: Int, engine: JalaliCalendarEngine): Int {
        parseOrThrow(dateInt, engine)
        return dateInt
    }
}
