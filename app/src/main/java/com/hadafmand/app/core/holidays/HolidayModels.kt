package com.hadafmand.app.core.holidays

import com.hadafmand.app.core.calendar.LeapYearOverride

/**
 * Origin calendar system of an official holiday entry.
 * Keeps fixed Solar Hijri holidays strictly separated from moon-sighting-dependent Lunar Hijri holidays.
 */
enum class HolidayCalendarOrigin {
    SOLAR_HIJRI_FIXED,
    LUNAR_HIJRI
}

/**
 * Explicit verification and certainty classification for holiday entries.
 *
 * Security & semantic guarantees:
 * - [OFFICIAL_VERIFIED] is strictly restricted to bundled APK packs ([HolidayPackSource.BUNDLED_ASSET])
 *   covering published official IGUT calendars (1404–1405). Unauthenticated imported packs
 *   ([HolidayPackSource.IMPORTED_STORAGE]) are rejected if they claim [OFFICIAL_VERIFIED].
 * - Projected or tentative future lunar holidays must never be labeled as [OFFICIAL_VERIFIED].
 */
enum class HolidayTrustLevel {
    /** Verified against published official IGUT / شورای فرهنگ عمومی calendars bundled inside the APK (e.g. 1404–1405). */
    OFFICIAL_VERIFIED,

    /** Statutory fixed Iranian Solar Hijri date (e.g. 1406 solar fixed dates independent of moon sighting). */
    STATUTORY_SOLAR_FIXED,

    /** Projected Lunar Hijri holiday subject to official moon sighting (رؤیت هلال) with ±1 day uncertainty. */
    PROJECTED_LUNAR_TENTATIVE,

    /** Entry imported from an external unauthenticated pack without cryptographic publisher signature verification. */
    IMPORTED_UNVERIFIED
}

/**
 * Indicates whether the currently active holiday pack was loaded from the bundled APK asset
 * or from an imported pack stored in app-private storage.
 */
enum class HolidayPackSource {
    BUNDLED_ASSET,
    IMPORTED_STORAGE
}

/**
 * Explicit publisher authenticity state of a loaded [OfficialHolidayPack].
 *
 * Note: `packPayloadSha256` verifies payload integrity only (detecting corruption/tampering
 * relative to the declared hash), NOT publisher authenticity. Until a real public-key
 * cryptographic signature verification scheme is introduced, every imported pack MUST carry
 * [IMPORTED_UNVERIFIED] and can never impersonate an officially verified bundled pack.
 */
enum class HolidayPackAuthenticity {
    /** Bundled inside the signed APK asset bundle and verified via canonical SHA-256. */
    BUNDLED_APK_VERIFIED,

    /** Imported from external user storage; integrity-checked via SHA-256, but NOT publisher-authenticated. */
    IMPORTED_UNVERIFIED
}

/**
 * Security policy controlling `leapYearOverrides` inside externally imported holiday packs.
 *
 * Definitive security invariant for the current release (pre-PKI):
 * Because no trusted publisher public-key digital signature mechanism is provisioned yet,
 * [DENY_IMPORTED_OVERRIDES] is the sole policy for imported packs at BOTH import time and
 * startup reload. Plaintext JSON fields (such as `sourceNote` or `officialSourceDocumentVersion`)
 * never establish publisher authenticity or user consent and cannot unlock calendar overrides.
 * Official verified years (`1350..1405`) are always immutable inside
 * [com.hadafmand.app.core.calendar.JalaliCalendarEngine] itself.
 */
sealed class LeapYearOverridePolicy {
    /**
     * Unconditionally blocks all `leapYearOverrides` in unauthenticated imported packs
     * ([HolidayPackSource.IMPORTED_STORAGE]).
     */
    data object DENY_IMPORTED_OVERRIDES : LeapYearOverridePolicy()
}

/**
 * Transparent diagnostic notice describing a non-fatal recovery, quarantine, or fallback event
 * recorded while loading the active official holiday pack.
 */
data class HolidayPackRecoveryNotice(
    val reason: HolidayPackErrorReason,
    val message: String,
    val quarantinedFileName: String? = null,
    val recoveredFromBackup: Boolean = false
)

/**
 * Explicit loading lifecycle state for [OfficialHolidayPackManager].
 * Eliminates silent pre-load, unpersisted recovery, or error fallbacks.
 */
sealed class HolidayPackLoadState {
    data object Loading : HolidayPackLoadState()

    /**
     * A valid pack is verified and durably active (either the read-only signed APK bundled asset
     * or a persisted active file on disk whose re-read SHA-256 matched).
     */
    data class Ready(
        val pack: OfficialHolidayPack,
        val notice: HolidayPackRecoveryNotice? = null
    ) : HolidayPackLoadState()

    /**
     * A verified healthy backup exists on disk, but durable promotion to the active storage path
     * failed (both rename and Copy + Flush + Sync + Verify fallback failed). The backup file is
     * preserved untouched on disk so a controlled retry can complete durable recovery.
     * Callers MUST NOT treat this state as [Ready].
     */
    data class RecoveryPending(
        val reason: HolidayPackErrorReason,
        val message: String,
        val backupFileName: String,
        val expectedPayloadSha256: String,
        val cause: Throwable? = null
    ) : HolidayPackLoadState()

    data class Error(
        val reason: HolidayPackErrorReason,
        val message: String,
        val cause: Throwable? = null
    ) : HolidayPackLoadState()
}

/**
 * Explicit lookup result distinguishing a verified loaded answer from an unavailable
 * (still loading or errored) state, preventing silent false-negative holiday checks.
 */
sealed class HolidayLookupResult {
    data class Loaded(
        val jalaliDateInt: Int,
        val entries: List<OfficialHolidayEntry>,
        val packVersion: String,
        val packSource: HolidayPackSource,
        val packAuthenticity: HolidayPackAuthenticity
    ) : HolidayLookupResult() {
        val isOfficialHoliday: Boolean get() = entries.isNotEmpty()
    }

    data class Unavailable(
        val loadState: HolidayPackLoadState
    ) : HolidayLookupResult()
}

/**
 * Structured error categories raised when parsing, validating, or importing a holiday pack fails.
 */
enum class HolidayPackErrorReason {
    FILE_TOO_LARGE,
    MALFORMED_JSON,
    UNSUPPORTED_SCHEMA_VERSION,
    UNKNOWN_JSON_FIELD,
    MISSING_OR_INVALID_FIELD,
    INVALID_JALALI_DATE,
    DUPLICATE_HOLIDAY_ENTRY,
    INVALID_HASH_FORMAT,
    HASH_MISMATCH,
    UNAUTHORIZED_OFFICIAL_CLAIM,
    UNAUTHORIZED_LEAP_YEAR_OVERRIDE,
    INVALID_LEAP_YEAR_OVERRIDE,
    INVALID_STORAGE_PATH,
    IO_FAILURE
}

/**
 * Typed validation and import exception carrying a deterministic [reason].
 */
class HolidayPackValidationException(
    val reason: HolidayPackErrorReason,
    override val message: String,
    cause: Throwable? = null
) : IllegalArgumentException(message, cause)

/**
 * Auditable reference entry describing a source document consulted for a covered calendar year.
 */
data class HolidaySourceReference(
    val titleFa: String,
    val url: String,
    val year: Int,
    val publishedDate: String?,
    val verificationStatus: String
) {
    init {
        require(titleFa.isNotBlank()) { "HolidaySourceReference.titleFa must not be blank" }
        require(url.isNotBlank()) { "HolidaySourceReference.url must not be blank" }
        require(verificationStatus.isNotBlank()) { "HolidaySourceReference.verificationStatus must not be blank" }
    }
}

/**
 * Provenance metadata describing the authenticity, scope, canonical hashing rule, and sources
 * of an [OfficialHolidayPack].
 */
data class HolidayPackProvenance(
    val summaryFa: String,
    val verificationStatus: String,
    val payloadHashCanonicalRule: String,
    val sources: List<HolidaySourceReference>
) {
    init {
        require(summaryFa.isNotBlank()) { "HolidayPackProvenance.summaryFa must not be blank" }
        require(verificationStatus.isNotBlank()) { "HolidayPackProvenance.verificationStatus must not be blank" }
        require(payloadHashCanonicalRule.isNotBlank()) {
            "HolidayPackProvenance.payloadHashCanonicalRule must not be blank"
        }
        require(sources.isNotEmpty()) { "HolidayPackProvenance.sources must not be empty" }
    }
}

/**
 * Immutable domain model representing a single Iranian official public holiday.
 *
 * Uncertainty semantics:
 * - [HolidayCalendarOrigin.SOLAR_HIJRI_FIXED]: always `isLunarTentative = false`, `uncertaintyDays = 0`.
 * - Published official Lunar Hijri entries ([HolidayTrustLevel.OFFICIAL_VERIFIED], e.g. 1404 & 1405):
 *   `isLunarTentative = false` (published in official IGUT calendar, NOT a speculative future projection);
 *   `uncertaintyDays` is `0` for elapsed official calendars (1404) or `1` when carrying the standard
 *   ±1 day moon-sighting footnote for an active published calendar year (1405).
 * - Future projected Lunar Hijri entries ([HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE], e.g. 1406):
 *   strictly require `isLunarTentative = true` and `uncertaintyDays >= 1`.
 */
data class OfficialHolidayEntry(
    val jalaliDateInt: Int,
    val titleFa: String,
    val calendarOrigin: HolidayCalendarOrigin,
    val trustLevel: HolidayTrustLevel,
    val isLunarTentative: Boolean,
    val uncertaintyDays: Int,
    val noteFa: String,
    val sourceAuthority: String
) {
    init {
        require(titleFa.isNotBlank()) { "OfficialHolidayEntry.titleFa must not be blank" }
        require(sourceAuthority.isNotBlank()) { "OfficialHolidayEntry.sourceAuthority must not be blank" }
        require(uncertaintyDays in 0..2) {
            "OfficialHolidayEntry.uncertaintyDays must be in 0..2, got $uncertaintyDays"
        }
        if (calendarOrigin == HolidayCalendarOrigin.SOLAR_HIJRI_FIXED) {
            require(!isLunarTentative) {
                "Solar fixed holiday '$titleFa' ($jalaliDateInt) cannot have isLunarTentative=true"
            }
            require(uncertaintyDays == 0) {
                "Solar fixed holiday '$titleFa' ($jalaliDateInt) must have uncertaintyDays=0"
            }
            require(trustLevel != HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE) {
                "Solar fixed holiday '$titleFa' ($jalaliDateInt) cannot use PROJECTED_LUNAR_TENTATIVE"
            }
        }
        if (trustLevel == HolidayTrustLevel.OFFICIAL_VERIFIED && calendarOrigin == HolidayCalendarOrigin.LUNAR_HIJRI) {
            require(!isLunarTentative) {
                "Published OFFICIAL_VERIFIED lunar holiday '$titleFa' ($jalaliDateInt) must use isLunarTentative=false; use PROJECTED_LUNAR_TENTATIVE for tentative future projections"
            }
            require(uncertaintyDays in 0..1) {
                "Published OFFICIAL_VERIFIED lunar holiday '$titleFa' ($jalaliDateInt) must have uncertaintyDays in 0..1"
            }
        }
        if (trustLevel == HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE) {
            require(calendarOrigin == HolidayCalendarOrigin.LUNAR_HIJRI) {
                "PROJECTED_LUNAR_TENTATIVE is only valid for LUNAR_HIJRI entries"
            }
            require(isLunarTentative && uncertaintyDays >= 1) {
                "PROJECTED_LUNAR_TENTATIVE entry '$titleFa' ($jalaliDateInt) must have isLunarTentative=true and uncertaintyDays>=1"
            }
        }
    }

    val jalaliYear: Int
        get() = jalaliDateInt / 10_000
}

/**
 * Immutable, versioned, SHA-256-integrity-verified Iranian official holiday pack.
 */
data class OfficialHolidayPack(
    val schemaVersion: Int,
    val packVersion: String,
    val provenance: HolidayPackProvenance,
    val sourceAuthority: String,
    val officialSourceDocumentVersion: String?,
    val officialSourceDocumentSha256: String?,
    val packPayloadSha256: String,
    val coveredYears: List<Int>,
    val solarFixedHolidays: List<OfficialHolidayEntry>,
    val lunarHijriHolidays: List<OfficialHolidayEntry>,
    val leapYearOverrides: List<LeapYearOverride>,
    val packSource: HolidayPackSource = HolidayPackSource.BUNDLED_ASSET,
    val packAuthenticity: HolidayPackAuthenticity = defaultAuthenticityFor(packSource)
) {
    init {
        when (packSource) {
            HolidayPackSource.BUNDLED_ASSET -> require(packAuthenticity == HolidayPackAuthenticity.BUNDLED_APK_VERIFIED) {
                "BUNDLED_ASSET pack must carry BUNDLED_APK_VERIFIED authenticity"
            }
            HolidayPackSource.IMPORTED_STORAGE -> require(packAuthenticity == HolidayPackAuthenticity.IMPORTED_UNVERIFIED) {
                "IMPORTED_STORAGE pack without publisher signature verification must carry IMPORTED_UNVERIFIED authenticity"
            }
        }
    }

    private val holidaysByDate: Map<Int, List<OfficialHolidayEntry>> by lazy {
        (solarFixedHolidays + lunarHijriHolidays).groupBy { it.jalaliDateInt }
    }

    fun allHolidays(): List<OfficialHolidayEntry> =
        (solarFixedHolidays + lunarHijriHolidays).sortedWith(
            compareBy<OfficialHolidayEntry> { it.jalaliDateInt }
                .thenBy { it.calendarOrigin.ordinal }
                .thenBy { it.titleFa }
        )

    fun holidaysOn(jalaliDateInt: Int): List<OfficialHolidayEntry> =
        holidaysByDate[jalaliDateInt].orEmpty()

    fun isOfficialHoliday(jalaliDateInt: Int): Boolean =
        holidaysByDate.containsKey(jalaliDateInt)

    fun holidaysInYear(year: Int): List<OfficialHolidayEntry> =
        allHolidays().filter { it.jalaliYear == year }

    fun solarFixedHolidaysInYear(year: Int): List<OfficialHolidayEntry> =
        solarFixedHolidays.filter { it.jalaliYear == year }

    fun lunarHijriHolidaysInYear(year: Int): List<OfficialHolidayEntry> =
        lunarHijriHolidays.filter { it.jalaliYear == year }

    companion object {
        fun defaultAuthenticityFor(packSource: HolidayPackSource): HolidayPackAuthenticity =
            when (packSource) {
                HolidayPackSource.BUNDLED_ASSET -> HolidayPackAuthenticity.BUNDLED_APK_VERIFIED
                HolidayPackSource.IMPORTED_STORAGE -> HolidayPackAuthenticity.IMPORTED_UNVERIFIED
            }
    }
}
