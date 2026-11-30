package com.hadafmand.app.core.calendar

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

/**
 * Complete school-timezone-aware timestamp resolved into Solar Hijri (Jalali) date,
 * Gregorian date, weekday, time-of-day, and provenance trust level.
 */
data class SchoolDateTime(
    val epochUtcMillis: Long,
    val schoolTimeZoneId: String,
    val jalaliDate: JalaliDate,
    val jalaliDateInt: Int,
    val gregorianDate: GregorianDate,
    val weekday: IranWeekday,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val minuteOfDay: Int,
    val utcOffsetMinutes: Int,
    val dateTrustLevel: CalendarTrustLevel
)

/**
 * Immutable snapshot describing the active configuration of [SchoolClock].
 */
data class SchoolClockState(
    val schoolTimeZoneId: String,
    val defaultTimeZoneId: String,
    val currentEpochUtcMillis: Long,
    val currentUtcOffsetMinutes: Int,
    val calendarProvenance: CalendarSourceProvenance
)

/**
 * Offline, UI-independent school clock enforcing an explicit school timezone
 * (defaulting to [DEFAULT_SCHOOL_TIMEZONE_ID] = "Asia/Tehran") instead of relying on
 * [TimeZone.getDefault].
 *
 * Compatible with Android minSdk 24 using [GregorianCalendar] with an explicitly resolved
 * [TimeZone], guaranteeing deterministic school-day boundaries regardless of device locale
 * or device default timezone changes.
 */
class SchoolClock(
    val calendarEngine: JalaliCalendarEngine,
    initialTimeZoneId: String = DEFAULT_SCHOOL_TIMEZONE_ID,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() }
) {

    private val timeZoneIdRef = AtomicReference(validateTimeZoneId(initialTimeZoneId))

    fun currentTimeZoneId(): String = timeZoneIdRef.get()

    /**
     * Updates the active school timezone ID after strict validation against JVM timezone IDs.
     * Never silently falls back to GMT for unrecognized IDs.
     */
    fun setSchoolTimeZoneId(newTimeZoneId: String) {
        timeZoneIdRef.set(validateTimeZoneId(newTimeZoneId))
    }

    fun resetToDefaultTimeZone() {
        timeZoneIdRef.set(DEFAULT_SCHOOL_TIMEZONE_ID)
    }

    fun currentEpochUtcMillis(): Long = nowUtcMillisProvider()

    fun getClockState(): SchoolClockState {
        val tzId = timeZoneIdRef.get()
        val nowMillis = nowUtcMillisProvider()
        val offsetMinutes = resolveStrictTimeZone(tzId).getOffset(nowMillis) / MILLIS_PER_MINUTE
        return SchoolClockState(
            schoolTimeZoneId = tzId,
            defaultTimeZoneId = DEFAULT_SCHOOL_TIMEZONE_ID,
            currentEpochUtcMillis = nowMillis,
            currentUtcOffsetMinutes = offsetMinutes,
            calendarProvenance = calendarEngine.getProvenance()
        )
    }

    fun now(timeZoneId: String = currentTimeZoneId()): SchoolDateTime =
        toSchoolDateTime(nowUtcMillisProvider(), timeZoneId)

    fun todayJalaliDate(timeZoneId: String = currentTimeZoneId()): JalaliDate =
        now(timeZoneId).jalaliDate

    fun todayJalaliDateInt(timeZoneId: String = currentTimeZoneId()): Int =
        now(timeZoneId).jalaliDateInt

    /**
     * Converts any UTC epoch timestamp into a [SchoolDateTime] evaluated strictly in [timeZoneId]
     * (defaulting to the active school timezone, e.g. Asia/Tehran).
     */
    fun toSchoolDateTime(
        epochUtcMillis: Long,
        timeZoneId: String = currentTimeZoneId()
    ): SchoolDateTime {
        val validTzId = validateTimeZoneId(timeZoneId)
        val timeZone = resolveStrictTimeZone(validTzId)
        val calendar = GregorianCalendar(timeZone, Locale.US).apply {
            timeInMillis = epochUtcMillis
        }

        val gregorianDate = GregorianDate(
            year = calendar.get(Calendar.YEAR),
            month = calendar.get(Calendar.MONTH) + 1,
            day = calendar.get(Calendar.DAY_OF_MONTH)
        )
        val jdn = calendarEngine.gregorianToJdn(gregorianDate)
        val resolution = calendarEngine.resolveJdn(jdn)

        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val second = calendar.get(Calendar.SECOND)
        val minuteOfDay = hour * 60 + minute
        val offsetMinutes = timeZone.getOffset(epochUtcMillis) / MILLIS_PER_MINUTE

        return SchoolDateTime(
            epochUtcMillis = epochUtcMillis,
            schoolTimeZoneId = validTzId,
            jalaliDate = resolution.jalaliDate,
            jalaliDateInt = resolution.jalaliDateInt,
            gregorianDate = gregorianDate,
            weekday = resolution.weekday,
            hour = hour,
            minute = minute,
            second = second,
            minuteOfDay = minuteOfDay,
            utcOffsetMinutes = offsetMinutes,
            dateTrustLevel = resolution.trustLevel
        )
    }

    /**
     * Converts a validated school [jalaliDate] and [minuteOfDay] (`0..1439`) in [timeZoneId]
     * into its exact UTC epoch milliseconds.
     */
    fun toEpochUtcMillis(
        jalaliDate: JalaliDate,
        minuteOfDay: Int = 0,
        second: Int = 0,
        timeZoneId: String = currentTimeZoneId()
    ): Long {
        require(minuteOfDay in 0 until MINUTES_PER_DAY) {
            "minuteOfDay $minuteOfDay is invalid (expected 0..1439)"
        }
        require(second in 0..59) {
            "second $second is invalid (expected 0..59)"
        }
        val validatedDate = calendarEngine.validateDate(jalaliDate)
        val gregorian = calendarEngine.jalaliToGregorian(validatedDate)
        val timeZone = resolveStrictTimeZone(validateTimeZoneId(timeZoneId))

        val hour = minuteOfDay / 60
        val minute = minuteOfDay % 60
        val calendar = GregorianCalendar(timeZone, Locale.US).apply {
            clear()
            set(Calendar.YEAR, gregorian.year)
            set(Calendar.MONTH, gregorian.month - 1)
            set(Calendar.DAY_OF_MONTH, gregorian.day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }
        return calendar.timeInMillis
    }

    fun startOfSchoolDayUtcMillis(
        jalaliDate: JalaliDate,
        timeZoneId: String = currentTimeZoneId()
    ): Long = toEpochUtcMillis(jalaliDate, minuteOfDay = 0, second = 0, timeZoneId = timeZoneId)

    /**
     * Computes the inclusive end millisecond of [jalaliDate] as `startOf(nextDay) - 1`,
     * avoiding DST or 23/25-hour transition ambiguities.
     */
    fun endOfSchoolDayUtcMillis(
        jalaliDate: JalaliDate,
        timeZoneId: String = currentTimeZoneId()
    ): Long {
        val nextDay = calendarEngine.plusDays(jalaliDate, 1)
        return startOfSchoolDayUtcMillis(nextDay, timeZoneId) - 1L
    }

    fun schoolDayRangeUtcMillis(
        jalaliDate: JalaliDate,
        timeZoneId: String = currentTimeZoneId()
    ): LongRange = startOfSchoolDayUtcMillis(jalaliDate, timeZoneId)..endOfSchoolDayUtcMillis(jalaliDate, timeZoneId)

    /**
     * Resolves the Iranian academic year starting year for a given Jalali date.
     * The Iranian school year begins on 1 Mehr (month 7): dates in months 7..12 belong to
     * academic year `year` (e.g. 1404-1405), while dates in months 1..6 belong to `year - 1`.
     */
    fun resolveAcademicYearStart(date: JalaliDate): Int {
        val validated = calendarEngine.validateDate(date)
        return if (validated.month >= ACADEMIC_YEAR_START_MONTH) validated.year else validated.year - 1
    }

    companion object {
        const val DEFAULT_SCHOOL_TIMEZONE_ID: String = "Asia/Tehran"
        const val MINUTES_PER_DAY: Int = 1_440
        const val ACADEMIC_YEAR_START_MONTH: Int = 7
        private const val MILLIS_PER_MINUTE: Int = 60_000

        private val AVAILABLE_TIMEZONE_IDS: Set<String> by lazy {
            TimeZone.getAvailableIDs().toHashSet()
        }

        fun isValidTimeZoneId(timeZoneId: String): Boolean =
            timeZoneId.isNotBlank() && timeZoneId in AVAILABLE_TIMEZONE_IDS

        fun validateTimeZoneId(timeZoneId: String): String {
            require(isValidTimeZoneId(timeZoneId)) {
                "Invalid schoolTimeZoneId: '$timeZoneId' is not a recognized IANA/JVM timezone ID"
            }
            return timeZoneId
        }

        private fun resolveStrictTimeZone(validTimeZoneId: String): TimeZone =
            TimeZone.getTimeZone(validTimeZoneId)
    }
}
