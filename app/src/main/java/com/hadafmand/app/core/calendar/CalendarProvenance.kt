package com.hadafmand.app.core.calendar

/**
 * Explicit verification/trust boundary for Solar Hijri calendar leap-year determinations.
 *
 * Ensures published official Iranian calendars are never conflated with unannounced
 * future astronomical predictions or algorithmic fallbacks.
 */
enum class CalendarTrustLevel {
    /** Years 1350..1405 aligned with published calendars of IGUT (University of Tehran). */
    OFFICIAL_VERIFIED,

    /** Years 1406..1450 projected from vernal equinox astronomy at 52.5°E (unannounced officially). */
    ASTRONOMICAL_PREDICTION_UNVERIFIED,

    /** Year whose leap status was explicitly overridden by a user/pack-supplied override entry. */
    OVERRIDE_APPLIED,

    /** Years outside 1350..1450 computed by the fallback solar cycle without official verification. */
    ALGORITHMIC_UNVERIFIED
}

/**
 * Explicit leap-year override for future predicted Iranian Solar Hijri years.
 *
 * Security invariants enforced by [JalaliCalendarEngine] (both in its constructor and in
 * [JalaliCalendarEngine.applyLeapYearOverrides]):
 * - Only predicted future years in [[JalaliCalendarEngine.OVERRIDE_MIN_YEAR]..[JalaliCalendarEngine.OVERRIDE_MAX_YEAR]]
 *   (`1406..1450`) may be overridden. Official verified years (`1350..1405`) and all years
 *   outside `1406..1450` are strictly rejected.
 * - Only [CalendarTrustLevel.OVERRIDE_APPLIED] is accepted; callers can never register
 *   [CalendarTrustLevel.OFFICIAL_VERIFIED] on an override.
 */
data class LeapYearOverride(
    val year: Int,
    val isLeap: Boolean,
    val trustLevel: CalendarTrustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
    val sourceNote: String = ""
) {
    init {
        require(year in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
            "LeapYearOverride year $year is outside supported range " +
                "[${JalaliDate.MIN_SUPPORTED_YEAR}..${JalaliDate.MAX_SUPPORTED_YEAR}]"
        }
    }
}

/**
 * Provenance metadata describing the active leap-year table inside [JalaliCalendarEngine].
 */
data class CalendarSourceProvenance(
    val tableVersion: String,
    val sourceAuthority: String,
    val verificationStatus: String,
    val officialSourceDocumentVersion: String?,
    val officialSourceDocumentSha256: String?,
    val verifiedStartYear: Int,
    val verifiedEndYear: Int,
    val predictedStartYear: Int,
    val predictedEndYear: Int,
    val activeOverridesCount: Int
)

/**
 * Complete resolved representation of a validated Jalali date along with its Gregorian
 * counterpart, Julian Day Number, Iranian weekday, leap flag, and verification trust level.
 */
data class JalaliDateResolution(
    val jalaliDate: JalaliDate,
    val jalaliDateInt: Int,
    val gregorianDate: GregorianDate,
    val jdn: Long,
    val weekday: IranWeekday,
    val isLeapYear: Boolean,
    val trustLevel: CalendarTrustLevel
)
