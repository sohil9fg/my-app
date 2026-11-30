package com.hadafmand.app.core.calendar

import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin, offline-only Solar Hijri (Jalali) calendar engine compliant with
 * Hadafmand Technical Plan v1.5.
 *
 * Design guarantees:
 * 1. Strictly separated from official holiday data and Android UI layers.
 * 2. Anchored at 1403/01/01 = 2024-03-20 (Gregorian) = JDN 2460390.
 * 3. Does NOT use the 2820-year Birashk/Borkowski algorithmic cycle.
 * 4. Computes exact cumulative Nowruz JDNs from:
 *    - Published official IGUT leap years (1350..1405 -> [CalendarTrustLevel.OFFICIAL_VERIFIED]),
 *    - Astronomical equinox predictions at 52.5°E (1406..1450 -> [CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED]),
 *    - Seamless 33-year solar-cycle fallback outside 1350..1450 ([CalendarTrustLevel.ALGORITHMIC_UNVERIFIED]),
 *    - Optional runtime [LeapYearOverride] entries applied atomically.
 * 5. Guaranteed bijective round-trip (`jalaliToJdn(jdnToJalali(jdn)) == jdn`) across the full supported range.
 */
class JalaliCalendarEngine(
    initialOverrides: List<LeapYearOverride> = emptyList()
) {

    private data class CalendarTableSnapshot(
        val overridesByYear: Map<Int, LeapYearOverride>,
        /**
         * Cumulative JDN of 1 Farvardin for every year in
         * [JalaliDate.MIN_SUPPORTED_YEAR .. JalaliDate.MAX_SUPPORTED_YEAR + 1].
         * Index = year - MIN_SUPPORTED_YEAR.
         */
        val nowruzJdns: LongArray,
        val provenance: CalendarSourceProvenance
    ) {
        val minJdn: Long get() = nowruzJdns.first()
        val maxJdnExclusive: Long get() = nowruzJdns.last()

        fun nowruzJdnOf(year: Int): Long = nowruzJdns[year - JalaliDate.MIN_SUPPORTED_YEAR]
    }

    private val snapshotRef = AtomicReference(
        buildSnapshot(
            overrides = initialOverrides,
            tableVersion = DEFAULT_TABLE_VERSION,
            officialSourceDocumentVersion = null,
            officialSourceDocumentSha256 = null
        )
    )

    fun isLeapYear(year: Int): Boolean {
        validateSupportedYear(year)
        val snapshot = snapshotRef.get()
        return resolveLeapYear(year, snapshot.overridesByYear)
    }

    fun daysInYear(year: Int): Int = if (isLeapYear(year)) 366 else 365

    fun daysInMonth(year: Int, month: Int): Int {
        validateSupportedYear(year)
        require(month in 1..12) { "Invalid Jalali month: $month (expected 1..12)" }
        return when (month) {
            in 1..6 -> 31
            in 7..11 -> 30
            else -> if (isLeapYear(year)) 30 else 29
        }
    }

    fun getTrustLevel(year: Int): CalendarTrustLevel {
        validateSupportedYear(year)
        val snapshot = snapshotRef.get()
        return resolveTrustLevel(year, snapshot.overridesByYear)
    }

    fun getProvenance(): CalendarSourceProvenance = snapshotRef.get().provenance

    /**
     * Validates that [year]/[month]/[day] exists in the active Jalali calendar (including Esfand 30).
     * Throws [IllegalArgumentException] if invalid.
     */
    fun createValidatedDate(year: Int, month: Int, day: Int): JalaliDate {
        validateSupportedYear(year)
        val maxDay = daysInMonth(year, month)
        require(day in 1..maxDay) {
            "Invalid Jalali date $year/$month/$day: month $month of year $year has $maxDay days"
        }
        return JalaliDate(year, month, day)
    }

    fun validateDate(date: JalaliDate): JalaliDate =
        createValidatedDate(date.year, date.month, date.day)

    fun isValidDate(year: Int, month: Int, day: Int): Boolean =
        runCatching { createValidatedDate(year, month, day) }.isSuccess

    fun parseJalaliDateInt(dateInt: Int): JalaliDate =
        JalaliDateIntValidator.parseOrThrow(dateInt, this)

    /**
     * Converts a validated [JalaliDate] to its exact Julian Day Number (JDN).
     */
    fun jalaliToJdn(date: JalaliDate): Long {
        val snapshot = snapshotRef.get()
        val maxDay = daysInMonthWithSnapshot(date.year, date.month, snapshot.overridesByYear)
        require(date.day in 1..maxDay) {
            "Invalid Jalali date ${date.toSlashString()}: month ${date.month} of year ${date.year} has $maxDay days"
        }
        val dayOfYearOffset = dayOfYearZeroBased(date.month, date.day)
        return snapshot.nowruzJdnOf(date.year) + dayOfYearOffset
    }

    /**
     * Converts a Julian Day Number (JDN) to its exact [JalaliDate] via binary search over
     * cumulative Nowruz JDNs (O(log N) over ~400 years).
     */
    fun jdnToJalali(jdn: Long): JalaliDate =
        jdnToJalaliWithSnapshot(jdn, snapshotRef.get())

    private fun jdnToJalaliWithSnapshot(jdn: Long, snapshot: CalendarTableSnapshot): JalaliDate {
        require(jdn in snapshot.minJdn until snapshot.maxJdnExclusive) {
            "JDN $jdn is outside supported Jalali range [${snapshot.minJdn} until ${snapshot.maxJdnExclusive}]"
        }

        val nowruzJdns = snapshot.nowruzJdns
        var low = 0
        var high = nowruzJdns.size - 2 // last valid year index
        while (low <= high) {
            val mid = (low + high) ushr 1
            val start = nowruzJdns[mid]
            val nextStart = nowruzJdns[mid + 1]
            when {
                jdn < start -> high = mid - 1
                jdn >= nextStart -> low = mid + 1
                else -> {
                    val year = JalaliDate.MIN_SUPPORTED_YEAR + mid
                    val dayOfYear = (jdn - start).toInt() // 0..365
                    val (month, day) = monthAndDayFromDayOfYear(dayOfYear)
                    return JalaliDate(year, month, day)
                }
            }
        }
        throw IllegalStateException("Failed to resolve JDN $jdn within Jalali Nowruz table")
    }

    /**
     * Converts a proleptic Gregorian date to Julian Day Number using the standard
     * Fliegel-Van Flandern integer formula.
     */
    fun gregorianToJdn(date: GregorianDate): Long {
        val a = (14 - date.month) / 12
        val y = date.year + 4800 - a
        val m = date.month + 12 * a - 3
        return date.day.toLong() +
            ((153 * m + 2) / 5).toLong() +
            365L * y +
            (y / 4).toLong() -
            (y / 100).toLong() +
            (y / 400).toLong() -
            32_045L
    }

    /**
     * Converts a Julian Day Number back to a proleptic [GregorianDate].
     */
    fun jdnToGregorian(jdn: Long): GregorianDate {
        val a = jdn + 32_044L
        val b = (4L * a + 3L) / 146_097L
        val c = a - (146_097L * b) / 4L
        val d = (4L * c + 3L) / 1_461L
        val e = c - (1_461L * d) / 4L
        val m = (5L * e + 2L) / 153L

        val day = (e - (153L * m + 2L) / 5L + 1L).toInt()
        val month = (m + 3L - 12L * (m / 10L)).toInt()
        val year = (100L * b + d - 4_800L + m / 10L).toInt()
        return GregorianDate(year, month, day)
    }

    fun jalaliToGregorian(date: JalaliDate): GregorianDate =
        jdnToGregorian(jalaliToJdn(date))

    fun gregorianToJalali(date: GregorianDate): JalaliDate =
        jdnToJalali(gregorianToJdn(date))

    fun weekdayOfJdn(jdn: Long): IranWeekday {
        // JDN 2460390 (2024-03-20) is Wednesday -> indexFromSaturday = 4 -> (2460390 + 2) % 7 = 4
        val index = (((jdn + 2L) % 7L) + 7L) % 7L
        return IranWeekday.fromIndexFromSaturday(index.toInt())
    }

    fun weekdayOf(date: JalaliDate): IranWeekday = weekdayOfJdn(jalaliToJdn(date))

    fun plusDays(date: JalaliDate, days: Int): JalaliDate =
        jdnToJalali(jalaliToJdn(date) + days.toLong())

    fun daysBetween(start: JalaliDate, end: JalaliDate): Int =
        (jalaliToJdn(end) - jalaliToJdn(start)).toInt()

    fun resolveDate(date: JalaliDate): JalaliDateResolution {
        val snapshot = snapshotRef.get()
        val maxDay = daysInMonthWithSnapshot(date.year, date.month, snapshot.overridesByYear)
        require(date.day in 1..maxDay) {
            "Invalid Jalali date ${date.toSlashString()}: month ${date.month} of year ${date.year} has $maxDay days"
        }
        val validated = JalaliDate(date.year, date.month, date.day)
        val jdn = snapshot.nowruzJdnOf(validated.year) + dayOfYearZeroBased(validated.month, validated.day)
        return JalaliDateResolution(
            jalaliDate = validated,
            jalaliDateInt = validated.toInt(),
            gregorianDate = jdnToGregorian(jdn),
            jdn = jdn,
            weekday = weekdayOfJdn(jdn),
            isLeapYear = resolveLeapYear(validated.year, snapshot.overridesByYear),
            trustLevel = resolveTrustLevel(validated.year, snapshot.overridesByYear)
        )
    }

    fun resolveJdn(jdn: Long): JalaliDateResolution {
        val snapshot = snapshotRef.get()
        val jalaliDate = jdnToJalaliWithSnapshot(jdn, snapshot)
        return JalaliDateResolution(
            jalaliDate = jalaliDate,
            jalaliDateInt = jalaliDate.toInt(),
            gregorianDate = jdnToGregorian(jdn),
            jdn = jdn,
            weekday = weekdayOfJdn(jdn),
            isLeapYear = resolveLeapYear(jalaliDate.year, snapshot.overridesByYear),
            trustLevel = resolveTrustLevel(jalaliDate.year, snapshot.overridesByYear)
        )
    }

    /**
     * Atomically applies leap-year overrides for supported future predicted years (`1406..1450`)
     * and rebuilds the cumulative Nowruz JDN table from anchor 1403/01/01 = JDN 2460390.
     *
     * Security invariants enforced directly inside the engine (regardless of caller):
     * - Official verified years (`1350..1405`) are strictly immutable and rejected.
     * - Only predicted future years in [OVERRIDE_MIN_YEAR]..[OVERRIDE_MAX_YEAR] (`1406..1450`)
     *   are eligible for overrides.
     * - Every override MUST declare [CalendarTrustLevel.OVERRIDE_APPLIED]; forging
     *   [CalendarTrustLevel.OFFICIAL_VERIFIED] or any other trust level is rejected.
     * - Duplicate years and invalid SHA-256 metadata are rejected before any state change,
     *   preserving the previous calendar table intact on failure.
     */
    fun applyLeapYearOverrides(
        overrides: List<LeapYearOverride>,
        tableVersion: String = DEFAULT_TABLE_VERSION,
        officialSourceDocumentVersion: String? = null,
        officialSourceDocumentSha256: String? = null
    ) {
        val nextSnapshot = buildSnapshot(
            overrides = overrides,
            tableVersion = tableVersion,
            officialSourceDocumentVersion = officialSourceDocumentVersion,
            officialSourceDocumentSha256 = officialSourceDocumentSha256
        )
        snapshotRef.set(nextSnapshot)
    }

    /**
     * Clears all runtime leap-year overrides and restores the immutable base official/predicted table
     * anchored at 1403/01/01 = JDN 2460390. Never alters official verified years `1350..1405`.
     */
    fun clearLeapYearOverrides() {
        applyLeapYearOverrides(emptyList())
    }

    private fun validateSupportedYear(year: Int) {
        require(year in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
            "Jalali year $year is outside supported range " +
                "[${JalaliDate.MIN_SUPPORTED_YEAR}..${JalaliDate.MAX_SUPPORTED_YEAR}]"
        }
    }

    private fun daysInMonthWithSnapshot(
        year: Int,
        month: Int,
        overridesByYear: Map<Int, LeapYearOverride>
    ): Int {
        validateSupportedYear(year)
        require(month in 1..12) { "Invalid Jalali month: $month (expected 1..12)" }
        return when (month) {
            in 1..6 -> 31
            in 7..11 -> 30
            else -> if (resolveLeapYear(year, overridesByYear)) 30 else 29
        }
    }

    private fun dayOfYearZeroBased(month: Int, day: Int): Int =
        if (month <= 6) {
            (month - 1) * 31 + (day - 1)
        } else {
            186 + (month - 7) * 30 + (day - 1)
        }

    private fun monthAndDayFromDayOfYear(dayOfYear: Int): Pair<Int, Int> {
        require(dayOfYear in 0..365) { "Invalid dayOfYear: $dayOfYear" }
        return if (dayOfYear < 186) {
            val month = (dayOfYear / 31) + 1
            val day = (dayOfYear % 31) + 1
            month to day
        } else {
            val remainder = dayOfYear - 186
            val month = (remainder / 30) + 7
            val day = (remainder % 30) + 1
            month to day
        }
    }

    private fun validateAndIndexOverrides(overrides: List<LeapYearOverride>): Map<Int, LeapYearOverride> {
        val overridesMap = LinkedHashMap<Int, LeapYearOverride>(overrides.size)
        for (override in overrides) {
            require(override.year !in VERIFIED_START_YEAR..VERIFIED_END_YEAR) {
                "Official verified Jalali year ${override.year} ($VERIFIED_START_YEAR..$VERIFIED_END_YEAR) is immutable and cannot be overridden"
            }
            require(override.year in OVERRIDE_MIN_YEAR..OVERRIDE_MAX_YEAR) {
                "LeapYearOverride year ${override.year} is outside permitted predicted override range " +
                    "[$OVERRIDE_MIN_YEAR..$OVERRIDE_MAX_YEAR]"
            }
            require(override.trustLevel == CalendarTrustLevel.OVERRIDE_APPLIED) {
                "LeapYearOverride for year ${override.year} must use CalendarTrustLevel.OVERRIDE_APPLIED " +
                    "(got ${override.trustLevel}; OFFICIAL_VERIFIED cannot be registered via override)"
            }
            require(!overridesMap.containsKey(override.year)) {
                "Duplicate LeapYearOverride for year ${override.year}"
            }
            overridesMap[override.year] = override
        }
        return overridesMap
    }

    private fun buildSnapshot(
        overrides: List<LeapYearOverride>,
        tableVersion: String,
        officialSourceDocumentVersion: String?,
        officialSourceDocumentSha256: String?
    ): CalendarTableSnapshot {
        require(tableVersion.isNotBlank()) { "tableVersion must not be blank" }
        if (officialSourceDocumentSha256 != null) {
            require(SHA256_REGEX.matches(officialSourceDocumentSha256)) {
                "officialSourceDocumentSha256 must be a valid 64-character hex string"
            }
        }
        val overridesMap = validateAndIndexOverrides(overrides)

        val yearSpan = JalaliDate.MAX_SUPPORTED_YEAR - JalaliDate.MIN_SUPPORTED_YEAR + 1
        // +1 sentinel element holds Nowruz JDN of MAX_SUPPORTED_YEAR + 1
        val nowruzJdns = LongArray(yearSpan + 1)
        val anchorIndex = ANCHOR_JALALI_YEAR - JalaliDate.MIN_SUPPORTED_YEAR
        nowruzJdns[anchorIndex] = ANCHOR_NOWRUZ_JDN

        // Forward accumulation from anchor 1403 upward
        for (idx in anchorIndex until yearSpan) {
            val year = JalaliDate.MIN_SUPPORTED_YEAR + idx
            val yearDays = if (resolveLeapYear(year, overridesMap)) 366L else 365L
            nowruzJdns[idx + 1] = nowruzJdns[idx] + yearDays
        }

        // Backward accumulation from anchor 1403 downward
        for (idx in (anchorIndex - 1) downTo 0) {
            val year = JalaliDate.MIN_SUPPORTED_YEAR + idx
            val yearDays = if (resolveLeapYear(year, overridesMap)) 366L else 365L
            nowruzJdns[idx] = nowruzJdns[idx + 1] - yearDays
        }

        val provenance = CalendarSourceProvenance(
            tableVersion = tableVersion,
            sourceAuthority = SOURCE_AUTHORITY_IGUT,
            verificationStatus = VERIFICATION_STATUS_DEFAULT,
            officialSourceDocumentVersion = officialSourceDocumentVersion,
            officialSourceDocumentSha256 = officialSourceDocumentSha256,
            verifiedStartYear = VERIFIED_START_YEAR,
            verifiedEndYear = VERIFIED_END_YEAR,
            predictedStartYear = PREDICTED_START_YEAR,
            predictedEndYear = PREDICTED_END_YEAR,
            activeOverridesCount = overridesMap.size
        )

        return CalendarTableSnapshot(
            overridesByYear = overridesMap,
            nowruzJdns = nowruzJdns,
            provenance = provenance
        )
    }

    private fun resolveTrustLevel(
        year: Int,
        overridesByYear: Map<Int, LeapYearOverride>
    ): CalendarTrustLevel {
        if (year in VERIFIED_START_YEAR..VERIFIED_END_YEAR) {
            return CalendarTrustLevel.OFFICIAL_VERIFIED
        }
        if (year in OVERRIDE_MIN_YEAR..OVERRIDE_MAX_YEAR && overridesByYear.containsKey(year)) {
            return CalendarTrustLevel.OVERRIDE_APPLIED
        }
        return when (year) {
            in PREDICTED_START_YEAR..PREDICTED_END_YEAR -> CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            else -> CalendarTrustLevel.ALGORITHMIC_UNVERIFIED
        }
    }

    private fun resolveLeapYear(
        year: Int,
        overridesByYear: Map<Int, LeapYearOverride>
    ): Boolean {
        if (year in VERIFIED_START_YEAR..VERIFIED_END_YEAR) {
            return year in OFFICIAL_VERIFIED_LEAP_YEARS
        }
        if (year in OVERRIDE_MIN_YEAR..OVERRIDE_MAX_YEAR) {
            overridesByYear[year]?.let { return it.isLeap }
        }
        return when (year) {
            in PREDICTED_START_YEAR..PREDICTED_END_YEAR -> year in PREDICTED_ASTRONOMICAL_LEAP_YEARS
            else -> {
                // Fallback solar 33-year cycle strictly for years outside 1350..1450
                // (never Birashk/Borkowski 2820-year formula; tagged ALGORITHMIC_UNVERIFIED).
                val mod33 = ((year % 33) + 33) % 33
                mod33 in FALLBACK_33_YEAR_REMAINDERS
            }
        }
    }

    companion object {
        const val ANCHOR_JALALI_YEAR: Int = 1403
        const val ANCHOR_GREGORIAN_YEAR: Int = 2024
        const val ANCHOR_GREGORIAN_MONTH: Int = 3
        const val ANCHOR_GREGORIAN_DAY: Int = 20
        const val ANCHOR_NOWRUZ_JDN: Long = 2_460_390L

        const val VERIFIED_START_YEAR: Int = 1350
        const val VERIFIED_END_YEAR: Int = 1405
        const val PREDICTED_START_YEAR: Int = 1406
        const val PREDICTED_END_YEAR: Int = 1450

        /** Explicit inclusive bounds for years eligible to receive runtime leap-year overrides. */
        const val OVERRIDE_MIN_YEAR: Int = PREDICTED_START_YEAR
        const val OVERRIDE_MAX_YEAR: Int = PREDICTED_END_YEAR

        fun isYearEligibleForOverride(year: Int): Boolean =
            year in OVERRIDE_MIN_YEAR..OVERRIDE_MAX_YEAR

        const val DEFAULT_TABLE_VERSION: String = "1.5.0-igut-1350-1405-pred-1406-1450"
        const val SOURCE_AUTHORITY_IGUT: String =
            "مرکز تقویم مؤسسه ژئوفیزیک دانشگاه تهران (IGUT)"
        const val VERIFICATION_STATUS_DEFAULT: String =
            "OFFICIAL_PUBLISHED_1350_1405_PREDICTED_1406_1450"

        /**
         * Published official Iranian leap years in 1350..1405 (including the 5-year leap gap 1370->1375).
         */
        val OFFICIAL_VERIFIED_LEAP_YEARS: Set<Int> = setOf(
            1350, 1354, 1358, 1362, 1366, 1370,
            1375, 1379, 1383, 1387, 1391, 1395, 1399, 1403
        )

        /**
         * Unannounced future leap years in 1406..1450 projected from vernal equinox astronomy at 52.5°E
         * (including the 5-year leap gap 1403->1408, so 1407 is non-leap and 1408 is leap).
         */
        val PREDICTED_ASTRONOMICAL_LEAP_YEARS: Set<Int> = setOf(
            1408, 1412, 1416, 1420, 1424, 1428, 1432, 1436, 1441, 1445, 1449
        )

        private val FALLBACK_33_YEAR_REMAINDERS: Set<Int> = setOf(1, 5, 9, 13, 17, 22, 26, 30)
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")
    }
}
