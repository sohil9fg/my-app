package com.hadafmand.app.core.holidays

import com.hadafmand.app.core.calendar.CalendarTrustLevel
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.LeapYearOverride
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Strict, offline JSON parser, schema validator, anti-spoofing enforcer, and canonical SHA-256
 * integrity verifier for [OfficialHolidayPack] payloads.
 *
 * Security & integrity guarantees:
 * 1. **Strict Key Whitelisting**: Every JSON object across all 6 schema levels (root, `provenance`,
 *    `provenance.sources[]`, `solarFixedHolidays[]`, `lunarHijriHolidays[]`, `leapYearOverrides[]`)
 *    is validated against an exact allowed-key set; any unknown key is rejected with
 *    [HolidayPackErrorReason.UNKNOWN_JSON_FIELD] so no unverified/unhashed field can enter the pack.
 * 2. **Canonical Payload SHA-256 (`canonical-json-v1-without-packPayloadSha256`)**: Verifies payload
 *    integrity in constant time over every whitelisted field except `packPayloadSha256`. Note that
 *    SHA-256 guarantees integrity only, NOT publisher authenticity.
 * 3. **Authenticity Separation**: Imported packs ([HolidayPackSource.IMPORTED_STORAGE]) are always
 *    tagged [HolidayPackAuthenticity.IMPORTED_UNVERIFIED] and rejected with
 *    [HolidayPackErrorReason.UNAUTHORIZED_OFFICIAL_CLAIM] if any holiday claims [HolidayTrustLevel.OFFICIAL_VERIFIED].
 * 4. **Immutable Verified Leap Years**: No pack may override official verified Jalali years
 *    `1350..1405` (or any year `< 1406`). Permitted overrides must target future years (`>= 1406`)
 *    listed in `coveredYears`, carry a non-blank `sourceNote`, and for imported packs must use
 *    [CalendarTrustLevel.OVERRIDE_APPLIED] (never [CalendarTrustLevel.OFFICIAL_VERIFIED]).
 * 5. **Isolated Sandbox Validation**: Dates are validated against a sandbox [JalaliCalendarEngine]
 *    so the live engine is never mutated prior to complete validation.
 */
object HolidayPackParser {

    const val SUPPORTED_SCHEMA_VERSION: Int = 1
    const val MAX_PACK_SIZE_BYTES: Int = 1 * 1024 * 1024 // 1 MiB strict import ceiling
    const val CANONICAL_HASH_RULE_V1: String = "canonical-json-v1-without-packPayloadSha256"

    private val SHA256_HEX_REGEX = Regex("^[a-fA-F0-9]{64}$")

    private val ROOT_ALLOWED_KEYS: Set<String> = setOf(
        "schemaVersion",
        "packVersion",
        "provenance",
        "sourceAuthority",
        "officialSourceDocumentVersion",
        "officialSourceDocumentSha256",
        "packPayloadSha256",
        "coveredYears",
        "solarFixedHolidays",
        "lunarHijriHolidays",
        "leapYearOverrides"
    )

    private val PROVENANCE_ALLOWED_KEYS: Set<String> = setOf(
        "summaryFa",
        "verificationStatus",
        "payloadHashCanonicalRule",
        "sources"
    )

    private val SOURCE_ALLOWED_KEYS: Set<String> = setOf(
        "titleFa",
        "url",
        "year",
        "publishedDate",
        "verificationStatus"
    )

    private val HOLIDAY_ENTRY_ALLOWED_KEYS: Set<String> = setOf(
        "jalaliDateInt",
        "titleFa",
        "calendarOrigin",
        "trustLevel",
        "isLunarTentative",
        "uncertaintyDays",
        "noteFa",
        "sourceAuthority"
    )

    private val LEAP_OVERRIDE_ALLOWED_KEYS: Set<String> = setOf(
        "year",
        "isLeap",
        "trustLevel",
        "sourceNote"
    )

    /**
     * Parses and validates raw UTF-8 JSON bytes into an immutable [OfficialHolidayPack].
     * Throws [HolidayPackValidationException] on any structural, semantic, security, date, or hash error.
     */
    fun parseAndValidate(
        rawBytes: ByteArray,
        packSource: HolidayPackSource = HolidayPackSource.IMPORTED_STORAGE
    ): OfficialHolidayPack {
        if (rawBytes.isEmpty()) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MALFORMED_JSON,
                message = "Holiday pack input is empty"
            )
        }
        if (rawBytes.size > MAX_PACK_SIZE_BYTES) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.FILE_TOO_LARGE,
                message = "Holiday pack size ${rawBytes.size} bytes exceeds maximum allowed $MAX_PACK_SIZE_BYTES bytes"
            )
        }

        val jsonText = decodeStrictUtf8(rawBytes)
        return parseAndValidate(jsonText = jsonText, packSource = packSource)
    }

    /**
     * Parses and validates a JSON string into an immutable [OfficialHolidayPack].
     */
    fun parseAndValidate(
        jsonText: String,
        packSource: HolidayPackSource = HolidayPackSource.IMPORTED_STORAGE
    ): OfficialHolidayPack {
        val utf8Size = jsonText.toByteArray(StandardCharsets.UTF_8).size
        if (utf8Size == 0) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MALFORMED_JSON,
                message = "Holiday pack JSON text is empty"
            )
        }
        if (utf8Size > MAX_PACK_SIZE_BYTES) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.FILE_TOO_LARGE,
                message = "Holiday pack UTF-8 size $utf8Size bytes exceeds maximum allowed $MAX_PACK_SIZE_BYTES bytes"
            )
        }

        val root = try {
            JSONObject(jsonText)
        } catch (e: JSONException) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MALFORMED_JSON,
                message = "Invalid holiday pack JSON syntax: ${e.message}",
                cause = e
            )
        }

        // Level 1: Root object strict key whitelisting
        requireOnlyAllowedKeys(root, ROOT_ALLOWED_KEYS, path = "root")

        val schemaVersion = requireStrictInt(root, "schemaVersion")
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.UNSUPPORTED_SCHEMA_VERSION,
                message = "Unsupported holiday pack schemaVersion=$schemaVersion (expected $SUPPORTED_SCHEMA_VERSION)"
            )
        }

        val packVersion = requireNonBlankString(root, "packVersion")
        val sourceAuthority = requireNonBlankString(root, "sourceAuthority")
        val officialSourceDocumentVersion = optionalNullableString(root, "officialSourceDocumentVersion")
        val officialSourceDocumentSha256 = optionalNullableString(root, "officialSourceDocumentSha256")
        if (officialSourceDocumentSha256 != null && !SHA256_HEX_REGEX.matches(officialSourceDocumentSha256)) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_HASH_FORMAT,
                message = "officialSourceDocumentSha256 must be null or a valid 64-character hex string"
            )
        }

        val declaredPayloadSha256 = requireNonBlankString(root, "packPayloadSha256")
        if (!SHA256_HEX_REGEX.matches(declaredPayloadSha256)) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_HASH_FORMAT,
                message = "packPayloadSha256 must be a valid 64-character hex string"
            )
        }

        val provenance = parseProvenance(requireJsonObject(root, "provenance"))
        val coveredYears = parseCoveredYears(requireJsonArray(root, "coveredYears"))
        val coveredYearSet = coveredYears.toHashSet()

        val leapYearOverrides = parseLeapYearOverrides(
            rawField = root.opt("leapYearOverrides"),
            coveredYears = coveredYearSet,
            packSource = packSource
        )

        // Validate dates strictly against an isolated sandbox engine carrying candidate overrides.
        val sandboxEngine = JalaliCalendarEngine(initialOverrides = leapYearOverrides)

        val solarFixedHolidays = parseHolidayList(
            array = requireJsonArray(root, "solarFixedHolidays"),
            expectedOrigin = HolidayCalendarOrigin.SOLAR_HIJRI_FIXED,
            coveredYears = coveredYearSet,
            validationEngine = sandboxEngine,
            packSource = packSource,
            jsonPathPrefix = "solarFixedHolidays"
        )
        val lunarHijriHolidays = parseHolidayList(
            array = requireJsonArray(root, "lunarHijriHolidays"),
            expectedOrigin = HolidayCalendarOrigin.LUNAR_HIJRI,
            coveredYears = coveredYearSet,
            validationEngine = sandboxEngine,
            packSource = packSource,
            jsonPathPrefix = "lunarHijriHolidays"
        )

        val packAuthenticity = OfficialHolidayPack.defaultAuthenticityFor(packSource)
        val candidatePack = OfficialHolidayPack(
            schemaVersion = schemaVersion,
            packVersion = packVersion,
            provenance = provenance,
            sourceAuthority = sourceAuthority,
            officialSourceDocumentVersion = officialSourceDocumentVersion,
            officialSourceDocumentSha256 = officialSourceDocumentSha256?.lowercase(),
            packPayloadSha256 = declaredPayloadSha256.lowercase(),
            coveredYears = coveredYears,
            solarFixedHolidays = solarFixedHolidays,
            lunarHijriHolidays = lunarHijriHolidays,
            leapYearOverrides = leapYearOverrides,
            packSource = packSource,
            packAuthenticity = packAuthenticity
        )

        val computedPayloadSha256 = computeCanonicalPayloadSha256(candidatePack)
        if (!constantTimeHexEquals(computedPayloadSha256, candidatePack.packPayloadSha256)) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.HASH_MISMATCH,
                message = "packPayloadSha256 mismatch: declared=${candidatePack.packPayloadSha256}, computed=$computedPayloadSha256"
            )
        }

        return candidatePack
    }

    /**
     * Computes the deterministic lowercase 64-char hex SHA-256 over the canonical UTF-8 payload
     * representation of [pack], excluding the `packPayloadSha256` field to prevent self-reference.
     */
    fun computeCanonicalPayloadSha256(pack: OfficialHolidayPack): String {
        val canonicalPayload = buildCanonicalPayloadString(pack)
        val digestBytes = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPayload.toByteArray(StandardCharsets.UTF_8))
        return digestBytes.joinToString(separator = "") { "%02x".format(it) }
    }

    /**
     * Builds the canonical compact JSON string (without `packPayloadSha256`) used as the exact
     * byte input to SHA-256 integrity verification.
     */
    internal fun buildCanonicalPayloadString(pack: OfficialHolidayPack): String {
        val sb = StringBuilder(4096)
        sb.append('{')
        appendField(sb, "schemaVersion", pack.schemaVersion, first = true)
        appendStringField(sb, "packVersion", pack.packVersion)
        sb.append(",\"provenance\":")
        appendProvenance(sb, pack.provenance)
        appendStringField(sb, "sourceAuthority", pack.sourceAuthority)
        appendNullableStringField(sb, "officialSourceDocumentVersion", pack.officialSourceDocumentVersion)
        appendNullableStringField(sb, "officialSourceDocumentSha256", pack.officialSourceDocumentSha256)

        sb.append(",\"coveredYears\":[")
        pack.coveredYears.forEachIndexed { idx, year ->
            if (idx > 0) sb.append(',')
            sb.append(year)
        }
        sb.append(']')

        sb.append(",\"solarFixedHolidays\":[")
        pack.solarFixedHolidays.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append(',')
            appendHolidayEntry(sb, entry)
        }
        sb.append(']')

        sb.append(",\"lunarHijriHolidays\":[")
        pack.lunarHijriHolidays.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append(',')
            appendHolidayEntry(sb, entry)
        }
        sb.append(']')

        sb.append(",\"leapYearOverrides\":[")
        pack.leapYearOverrides.forEachIndexed { idx, override ->
            if (idx > 0) sb.append(',')
            appendLeapYearOverride(sb, override)
        }
        sb.append(']')

        sb.append('}')
        return sb.toString()
    }

    /**
     * Serializes an [OfficialHolidayPack] into a valid JSON document including its
     * computed [OfficialHolidayPack.packPayloadSha256]. Useful for export and deterministic tests.
     */
    fun serializeToJson(pack: OfficialHolidayPack, recomputePayloadHash: Boolean = false): String {
        val effectiveHash = if (recomputePayloadHash) {
            computeCanonicalPayloadSha256(pack)
        } else {
            pack.packPayloadSha256
        }
        val canonicalWithoutHash = buildCanonicalPayloadString(pack)
        return canonicalWithoutHash.dropLast(1) +
            ",\"packPayloadSha256\":${quoteJson(effectiveHash)}}"
    }

    private fun parseProvenance(obj: JSONObject): HolidayPackProvenance {
        // Level 2: provenance object strict key whitelisting
        requireOnlyAllowedKeys(obj, PROVENANCE_ALLOWED_KEYS, path = "provenance")

        val summaryFa = requireNonBlankString(obj, "summaryFa")
        val verificationStatus = requireNonBlankString(obj, "verificationStatus")
        val canonicalRule = requireNonBlankString(obj, "payloadHashCanonicalRule")
        if (canonicalRule != CANONICAL_HASH_RULE_V1) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Unsupported payloadHashCanonicalRule='$canonicalRule' (expected '$CANONICAL_HASH_RULE_V1')"
            )
        }
        val sourcesArray = requireJsonArray(obj, "sources")
        if (sourcesArray.length() == 0) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "provenance.sources must contain at least one source reference"
            )
        }
        val sources = ArrayList<HolidaySourceReference>(sourcesArray.length())
        for (i in 0 until sourcesArray.length()) {
            val item = sourcesArray.optJSONObject(i)
                ?: throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "provenance.sources[$i] must be a JSON object"
                )
            // Level 3: provenance.sources[i] strict key whitelisting
            requireOnlyAllowedKeys(item, SOURCE_ALLOWED_KEYS, path = "provenance.sources[$i]")

            val titleFa = requireNonBlankString(item, "titleFa")
            val url = requireNonBlankString(item, "url")
            val year = requireStrictInt(item, "year")
            if (year !in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "provenance.sources[$i].year=$year is outside supported range"
                )
            }
            val publishedDate = optionalNullableString(item, "publishedDate")
            val status = requireNonBlankString(item, "verificationStatus")
            sources.add(
                HolidaySourceReference(
                    titleFa = titleFa,
                    url = url,
                    year = year,
                    publishedDate = publishedDate,
                    verificationStatus = status
                )
            )
        }
        return HolidayPackProvenance(
            summaryFa = summaryFa,
            verificationStatus = verificationStatus,
            payloadHashCanonicalRule = canonicalRule,
            sources = sources
        )
    }

    private fun parseCoveredYears(array: JSONArray): List<Int> {
        if (array.length() == 0) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "coveredYears must not be empty"
            )
        }
        val years = ArrayList<Int>(array.length())
        val seen = HashSet<Int>(array.length())
        for (i in 0 until array.length()) {
            val raw = array.opt(i)
            val year = (raw as? Number)?.takeIf { raw is Int || (raw is Long && raw in Int.MIN_VALUE..Int.MAX_VALUE) }?.toInt()
                ?: throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "coveredYears[$i] must be an integer"
                )
            if (year !in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_JALALI_DATE,
                    message = "coveredYears[$i]=$year is outside supported Jalali range"
                )
            }
            if (!seen.add(year)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.DUPLICATE_HOLIDAY_ENTRY,
                    message = "Duplicate year $year in coveredYears"
                )
            }
            years.add(year)
        }
        return years
    }

    private fun parseLeapYearOverrides(
        rawField: Any?,
        coveredYears: Set<Int>,
        packSource: HolidayPackSource
    ): List<LeapYearOverride> {
        if (rawField == null || rawField == JSONObject.NULL) return emptyList()
        val array = rawField as? JSONArray
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_LEAP_YEAR_OVERRIDE,
                message = "leapYearOverrides must be a JSON array when present"
            )
        val overrides = ArrayList<LeapYearOverride>(array.length())
        val seenYears = HashSet<Int>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
                ?: throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_LEAP_YEAR_OVERRIDE,
                    message = "leapYearOverrides[$i] must be a JSON object"
                )
            // Level 6: leapYearOverrides[i] strict key whitelisting
            requireOnlyAllowedKeys(obj, LEAP_OVERRIDE_ALLOWED_KEYS, path = "leapYearOverrides[$i]")

            val year = requireStrictInt(obj, "year")
            if (year !in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_LEAP_YEAR_OVERRIDE,
                    message = "leapYearOverrides[$i].year=$year is outside supported range"
                )
            }
            // Official verified years (1350..1405) and all years outside predicted range (1406..1450) are ineligible.
            if (!JalaliCalendarEngine.isYearEligibleForOverride(year)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE,
                    message = "Cannot override Jalali year $year (only predicted years " +
                        "${JalaliCalendarEngine.OVERRIDE_MIN_YEAR}..${JalaliCalendarEngine.OVERRIDE_MAX_YEAR} are eligible)"
                )
            }
            if (year !in coveredYears) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE,
                    message = "leapYearOverrides[$i].year=$year is not listed in coveredYears"
                )
            }
            if (!seenYears.add(year)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_LEAP_YEAR_OVERRIDE,
                    message = "Duplicate leapYearOverride for year $year"
                )
            }
            val isLeap = requireStrictBoolean(obj, "isLeap")
            val trustLevelName = optionalNullableString(obj, "trustLevel")
                ?: CalendarTrustLevel.OVERRIDE_APPLIED.name
            val trustLevel = runCatching { CalendarTrustLevel.valueOf(trustLevelName) }
                .getOrElse {
                    throw HolidayPackValidationException(
                        reason = HolidayPackErrorReason.INVALID_LEAP_YEAR_OVERRIDE,
                        message = "Invalid CalendarTrustLevel '$trustLevelName' in leapYearOverrides[$i]",
                        cause = it
                    )
                }
            // No pack may forge CalendarTrustLevel.OFFICIAL_VERIFIED (or any non-OVERRIDE_APPLIED level) via override.
            if (trustLevel != CalendarTrustLevel.OVERRIDE_APPLIED) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE,
                    message = "Pack ($packSource) cannot declare leapYearOverrides[$i].trustLevel=$trustLevel (must be OVERRIDE_APPLIED)"
                )
            }
            val sourceNote = requireNonBlankString(obj, "sourceNote")
            overrides.add(
                LeapYearOverride(
                    year = year,
                    isLeap = isLeap,
                    trustLevel = trustLevel,
                    sourceNote = sourceNote
                )
            )
        }
        return overrides
    }

    private fun parseHolidayList(
        array: JSONArray,
        expectedOrigin: HolidayCalendarOrigin,
        coveredYears: Set<Int>,
        validationEngine: JalaliCalendarEngine,
        packSource: HolidayPackSource,
        jsonPathPrefix: String
    ): List<OfficialHolidayEntry> {
        val entries = ArrayList<OfficialHolidayEntry>(array.length())
        val seenDateTitles = HashSet<Pair<Int, String>>(array.length())
        val seenSolarDates = HashSet<Int>(array.length())

        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
                ?: throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "$jsonPathPrefix[$i] must be a JSON object"
                )
            // Level 4 & 5: solarFixedHolidays[i] and lunarHijriHolidays[i] strict key whitelisting
            requireOnlyAllowedKeys(obj, HOLIDAY_ENTRY_ALLOWED_KEYS, path = "$jsonPathPrefix[$i]")

            val jalaliDateInt = requireStrictInt(obj, "jalaliDateInt")
            val parsedDate = try {
                JalaliDateIntValidator.parseOrThrow(jalaliDateInt, validationEngine)
            } catch (e: IllegalArgumentException) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_JALALI_DATE,
                    message = "Invalid jalaliDateInt=$jalaliDateInt at $jsonPathPrefix[$i]: ${e.message}",
                    cause = e
                )
            }
            if (parsedDate.year !in coveredYears) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.INVALID_JALALI_DATE,
                    message = "Holiday date $jalaliDateInt (year ${parsedDate.year}) is not listed in coveredYears"
                )
            }

            val titleFa = requireNonBlankString(obj, "titleFa")
            val originRaw = requireNonBlankString(obj, "calendarOrigin")
            val origin = runCatching { HolidayCalendarOrigin.valueOf(originRaw) }
                .getOrElse {
                    throw HolidayPackValidationException(
                        reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                        message = "Invalid calendarOrigin='$originRaw' at $jsonPathPrefix[$i]",
                        cause = it
                    )
                }
            if (origin != expectedOrigin) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "Origin mismatch at $jsonPathPrefix[$i]: found '$origin', expected '$expectedOrigin'"
                )
            }

            val trustRaw = requireNonBlankString(obj, "trustLevel")
            val trustLevel = runCatching { HolidayTrustLevel.valueOf(trustRaw) }
                .getOrElse {
                    throw HolidayPackValidationException(
                        reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                        message = "Invalid trustLevel='$trustRaw' at $jsonPathPrefix[$i]",
                        cause = it
                    )
                }

            // Anti-spoofing: unauthenticated imported packs cannot claim OFFICIAL_VERIFIED status.
            if (packSource == HolidayPackSource.IMPORTED_STORAGE && trustLevel == HolidayTrustLevel.OFFICIAL_VERIFIED) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNAUTHORIZED_OFFICIAL_CLAIM,
                    message = "Imported unverified holiday pack cannot claim trustLevel=OFFICIAL_VERIFIED at $jsonPathPrefix[$i] (publisher authenticity is not cryptographically verified)"
                )
            }

            val isLunarTentative = requireStrictBoolean(obj, "isLunarTentative")
            val uncertaintyDays = requireStrictInt(obj, "uncertaintyDays")
            val noteFa = requireStringKeyPresent(obj, "noteFa")
            val sourceAuthority = requireNonBlankString(obj, "sourceAuthority")

            if (!seenDateTitles.add(jalaliDateInt to titleFa)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.DUPLICATE_HOLIDAY_ENTRY,
                    message = "Duplicate holiday entry ($jalaliDateInt, '$titleFa') in $jsonPathPrefix"
                )
            }
            if (expectedOrigin == HolidayCalendarOrigin.SOLAR_HIJRI_FIXED && !seenSolarDates.add(jalaliDateInt)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.DUPLICATE_HOLIDAY_ENTRY,
                    message = "Duplicate solar fixed holiday date $jalaliDateInt"
                )
            }

            val entry = try {
                OfficialHolidayEntry(
                    jalaliDateInt = jalaliDateInt,
                    titleFa = titleFa,
                    calendarOrigin = origin,
                    trustLevel = trustLevel,
                    isLunarTentative = isLunarTentative,
                    uncertaintyDays = uncertaintyDays,
                    noteFa = noteFa,
                    sourceAuthority = sourceAuthority
                )
            } catch (e: IllegalArgumentException) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "Semantic validation failed at $jsonPathPrefix[$i]: ${e.message}",
                    cause = e
                )
            }
            entries.add(entry)
        }
        return entries
    }

    private fun requireOnlyAllowedKeys(
        obj: JSONObject,
        allowedKeys: Set<String>,
        path: String
    ) {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowedKeys) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNKNOWN_JSON_FIELD,
                    message = "Unknown JSON field '$key' at $path is not permitted by schema v$SUPPORTED_SCHEMA_VERSION"
                )
            }
        }
    }

    private fun decodeStrictUtf8(rawBytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(rawBytes)).toString()
        } catch (e: CharacterCodingException) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MALFORMED_JSON,
                message = "Holiday pack file is not valid UTF-8 text",
                cause = e
            )
        }
    }

    private fun requireJsonObject(obj: JSONObject, key: String): JSONObject {
        val value = obj.opt(key)
        return value as? JSONObject
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required JSON object field '$key' is missing or invalid"
            )
    }

    private fun requireJsonArray(obj: JSONObject, key: String): JSONArray {
        val value = obj.opt(key)
        return value as? JSONArray
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required JSON array field '$key' is missing or invalid"
            )
    }

    private fun requireNonBlankString(obj: JSONObject, key: String): String {
        val value = obj.opt(key)
        val str = value as? String
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required string field '$key' is missing or not a string"
            )
        if (str.isBlank()) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required string field '$key' must not be blank"
            )
        }
        return str
    }

    private fun requireStringKeyPresent(obj: JSONObject, key: String): String {
        val value = obj.opt(key)
        return value as? String
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required string field '$key' is missing or not a string"
            )
    }

    private fun optionalNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        val str = value as? String
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Optional field '$key' must be a string or null"
            )
        return str.takeIf { it.isNotBlank() }
    }

    private fun requireStrictInt(obj: JSONObject, key: String): Int {
        val value = obj.opt(key)
        return when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                    message = "Integer field '$key' overflowed 32-bit Int"
                )
            }
            else -> throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required integer field '$key' is missing or not an integer"
            )
        }
    }

    private fun requireStrictBoolean(obj: JSONObject, key: String): Boolean {
        val value = obj.opt(key)
        return value as? Boolean
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.MISSING_OR_INVALID_FIELD,
                message = "Required boolean field '$key' is missing or not a boolean"
            )
    }

    private fun constantTimeHexEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    private fun appendField(sb: StringBuilder, key: String, value: Int, first: Boolean = false) {
        if (!first) sb.append(',')
        sb.append(quoteJson(key)).append(':').append(value)
    }

    private fun appendBooleanField(sb: StringBuilder, key: String, value: Boolean, first: Boolean = false) {
        if (!first) sb.append(',')
        sb.append(quoteJson(key)).append(':').append(value)
    }

    private fun appendStringField(sb: StringBuilder, key: String, value: String, first: Boolean = false) {
        if (!first) sb.append(',')
        sb.append(quoteJson(key)).append(':').append(quoteJson(value))
    }

    private fun appendNullableStringField(sb: StringBuilder, key: String, value: String?, first: Boolean = false) {
        if (!first) sb.append(',')
        sb.append(quoteJson(key)).append(':')
        if (value == null) sb.append("null") else sb.append(quoteJson(value))
    }

    private fun appendProvenance(sb: StringBuilder, provenance: HolidayPackProvenance) {
        sb.append('{')
        appendStringField(sb, "summaryFa", provenance.summaryFa, first = true)
        appendStringField(sb, "verificationStatus", provenance.verificationStatus)
        appendStringField(sb, "payloadHashCanonicalRule", provenance.payloadHashCanonicalRule)
        sb.append(",\"sources\":[")
        provenance.sources.forEachIndexed { idx, src ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            appendStringField(sb, "titleFa", src.titleFa, first = true)
            appendStringField(sb, "url", src.url)
            appendField(sb, "year", src.year)
            appendNullableStringField(sb, "publishedDate", src.publishedDate)
            appendStringField(sb, "verificationStatus", src.verificationStatus)
            sb.append('}')
        }
        sb.append("]}")
    }

    private fun appendHolidayEntry(sb: StringBuilder, entry: OfficialHolidayEntry) {
        sb.append('{')
        appendField(sb, "jalaliDateInt", entry.jalaliDateInt, first = true)
        appendStringField(sb, "titleFa", entry.titleFa)
        appendStringField(sb, "calendarOrigin", entry.calendarOrigin.name)
        appendStringField(sb, "trustLevel", entry.trustLevel.name)
        appendBooleanField(sb, "isLunarTentative", entry.isLunarTentative)
        appendField(sb, "uncertaintyDays", entry.uncertaintyDays)
        appendStringField(sb, "noteFa", entry.noteFa)
        appendStringField(sb, "sourceAuthority", entry.sourceAuthority)
        sb.append('}')
    }

    private fun appendLeapYearOverride(sb: StringBuilder, override: LeapYearOverride) {
        sb.append('{')
        appendField(sb, "year", override.year, first = true)
        appendBooleanField(sb, "isLeap", override.isLeap)
        appendStringField(sb, "trustLevel", override.trustLevel.name)
        appendStringField(sb, "sourceNote", override.sourceNote)
        sb.append('}')
    }

    private fun quoteJson(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
