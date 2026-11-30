package com.hadafmand.app.core.holidays

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.HadafmandApplication
import com.hadafmand.app.core.calendar.CalendarTrustLevel
import com.hadafmand.app.core.calendar.GregorianDate
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.LeapYearOverride
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Comprehensive verification tests for Sub-phase D (hardened after independent audit):
 * [HolidayModels], [HolidayPackParser], [HolidayPackFileStore], [OfficialHolidayPackManager],
 * startup loading via [HadafmandApplication]/[com.hadafmand.app.di.AppContainer], and
 * `assets/holidays/official_holidays_1404_1406_v1.json`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfficialHolidayPackTest {

    private lateinit var context: Context
    private lateinit var engine: JalaliCalendarEngine
    private lateinit var tempStorageDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        engine = JalaliCalendarEngine()
        tempStorageDir = File(context.cacheDir, "holiday_pack_test_${UUID.randomUUID()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempStorageDir.deleteRecursively()
    }

    private fun createManager(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        storageDir: File = tempStorageDir,
        activeFileName: String = OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME,
        fileStore: HolidayPackFileStore = DefaultHolidayPackFileStore(),
        bundledPackOpener: () -> InputStream = {
            context.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
        },
        defaultOverridePolicy: LeapYearOverridePolicy = LeapYearOverridePolicy.DENY_IMPORTED_OVERRIDES
    ): OfficialHolidayPackManager = OfficialHolidayPackManager(
        calendarEngine = engine,
        storageDir = storageDir,
        bundledPackOpener = bundledPackOpener,
        ioDispatcher = dispatcher,
        activeFileName = activeFileName,
        fileStore = fileStore,
        defaultOverridePolicy = defaultOverridePolicy
    )

    // -------------------------------------------------------------------------
    // 1. Bundled Asset Pack & Semantic Separation
    // -------------------------------------------------------------------------

    @Test
    fun bundledAssetPack_loadsCleanlyAndCovers1404To1406() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)

        val pack = manager.loadActivePack()

        assertEquals(HolidayPackParser.SUPPORTED_SCHEMA_VERSION, pack.schemaVersion)
        assertEquals("1404-1406-v1.0.0", pack.packVersion)
        assertEquals(HolidayPackSource.BUNDLED_ASSET, pack.packSource)
        assertEquals(HolidayPackAuthenticity.BUNDLED_APK_VERIFIED, pack.packAuthenticity)
        assertEquals(listOf(1404, 1405, 1406), pack.coveredYears)
        assertEquals(30, pack.solarFixedHolidays.size)
        assertEquals(54, pack.lunarHijriHolidays.size)
        assertTrue(pack.leapYearOverrides.isEmpty())
        assertEquals(3, pack.provenance.sources.size)
        assertEquals(pack, manager.getActivePackSnapshot())
        assertEquals(pack, manager.activePackFlow.value)
        assertEquals(HolidayPackLoadState.Ready(pack), manager.loadStateFlow.value)
        assertTrue(manager.isOfficialHoliday(14040101))
        assertTrue(manager.isOfficialHoliday(14050125))
        assertTrue(manager.isOfficialHoliday(14061208))
        assertFalse(manager.isOfficialHoliday(14040710))
    }

    @Test
    fun bundledPack_strictlySeparatesSolarFixedAndLunarHijriHolidaysIncludingOverlaps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pack = createManager(dispatcher).loadActivePack()

        assertTrue(pack.solarFixedHolidays.all { it.calendarOrigin == HolidayCalendarOrigin.SOLAR_HIJRI_FIXED })
        assertTrue(pack.lunarHijriHolidays.all { it.calendarOrigin == HolidayCalendarOrigin.LUNAR_HIJRI })

        assertEquals(10, pack.solarFixedHolidaysInYear(1404).size)
        assertEquals(10, pack.solarFixedHolidaysInYear(1405).size)
        assertEquals(10, pack.solarFixedHolidaysInYear(1406).size)

        assertEquals(18, pack.lunarHijriHolidaysInYear(1404).size)
        assertEquals(19, pack.lunarHijriHolidaysInYear(1405).size)
        assertEquals(17, pack.lunarHijriHolidaysInYear(1406).size)

        // Overlapping date in 1404: 2 Farvardin is both Norouz (solar) and Imam Ali Martyrdom (lunar)
        val overlaps14040102 = pack.holidaysOn(14040102)
        assertEquals(2, overlaps14040102.size)
        assertEquals(
            setOf(HolidayCalendarOrigin.SOLAR_HIJRI_FIXED, HolidayCalendarOrigin.LUNAR_HIJRI),
            overlaps14040102.map { it.calendarOrigin }.toSet()
        )

        // Overlapping date in 1405: 14 Khordad is both Imam Khomeini Demise (solar) and Eid Ghadir (lunar)
        val overlaps14050314 = pack.holidaysOn(14050314)
        assertEquals(2, overlaps14050314.size)
        assertEquals(
            setOf(HolidayCalendarOrigin.SOLAR_HIJRI_FIXED, HolidayCalendarOrigin.LUNAR_HIJRI),
            overlaps14050314.map { it.calendarOrigin }.toSet()
        )
    }

    @Test
    fun bundledPack_enforcesDistinctLunarUncertaintyBetweenPublished1404_1405AndProjected1406() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pack = createManager(dispatcher).loadActivePack()

        // Solar fixed holidays must NEVER be lunar tentative or have uncertaintyDays > 0
        for (solar in pack.solarFixedHolidays) {
            assertFalse("Solar holiday ${solar.jalaliDateInt} must not be tentative", solar.isLunarTentative)
            assertEquals("Solar holiday ${solar.jalaliDateInt} must have uncertaintyDays=0", 0, solar.uncertaintyDays)
        }

        // 1404 published official calendar: OFFICIAL_VERIFIED, isLunarTentative=false, uncertaintyDays=0
        assertTrue(pack.solarFixedHolidaysInYear(1404).all { it.trustLevel == HolidayTrustLevel.OFFICIAL_VERIFIED })
        for (lunar1404 in pack.lunarHijriHolidaysInYear(1404)) {
            assertEquals(HolidayTrustLevel.OFFICIAL_VERIFIED, lunar1404.trustLevel)
            assertFalse("Published 1404 lunar holiday must not be tentative", lunar1404.isLunarTentative)
            assertEquals("Elapsed published 1404 lunar holiday must have uncertaintyDays=0", 0, lunar1404.uncertaintyDays)
        }

        // 1405 published official calendar: OFFICIAL_VERIFIED, isLunarTentative=false, uncertaintyDays=1 (sighting footnote)
        assertTrue(pack.solarFixedHolidaysInYear(1405).all { it.trustLevel == HolidayTrustLevel.OFFICIAL_VERIFIED })
        for (lunar1405 in pack.lunarHijriHolidaysInYear(1405)) {
            assertEquals(HolidayTrustLevel.OFFICIAL_VERIFIED, lunar1405.trustLevel)
            assertFalse("Published 1405 lunar holiday must not be tentative", lunar1405.isLunarTentative)
            assertEquals("Published 1405 lunar holiday carries ±1 day sighting footnote", 1, lunar1405.uncertaintyDays)
        }

        // Year 1406 strict separation: solar fixed -> STATUTORY_SOLAR_FIXED; lunar -> PROJECTED_LUNAR_TENTATIVE
        val solar1406 = pack.solarFixedHolidaysInYear(1406)
        assertTrue(solar1406.all { it.trustLevel == HolidayTrustLevel.STATUTORY_SOLAR_FIXED })

        val lunar1406 = pack.lunarHijriHolidaysInYear(1406)
        assertTrue(lunar1406.isNotEmpty())
        for (entry in lunar1406) {
            assertEquals(HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE, entry.trustLevel)
            assertTrue("Projected 1406 lunar holiday must be isLunarTentative=true", entry.isLunarTentative)
            assertTrue("Projected 1406 lunar holiday must have uncertaintyDays>=1", entry.uncertaintyDays >= 1)
        }
        assertTrue(
            "No 1406 holiday may be falsely labeled OFFICIAL_VERIFIED",
            pack.holidaysInYear(1406).none { it.trustLevel == HolidayTrustLevel.OFFICIAL_VERIFIED }
        )
    }

    @Test
    fun bundledPack_verifiesRealCanonicalSha256AndHasNoFakeOfficialDocumentHash() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pack = createManager(dispatcher).loadActivePack()

        assertNull(
            "officialSourceDocumentSha256 must remain null when raw official PDF binary was not verified",
            pack.officialSourceDocumentSha256
        )
        assertEquals(HolidayPackParser.CANONICAL_HASH_RULE_V1, pack.provenance.payloadHashCanonicalRule)
        assertEquals(64, pack.packPayloadSha256.length)
        assertEquals(
            "Bundled packPayloadSha256 must match canonical SHA-256 computation",
            HolidayPackParser.computeCanonicalPayloadSha256(pack),
            pack.packPayloadSha256
        )
    }

    // -------------------------------------------------------------------------
    // 2. Security: Leap-Year Override Guardrails, Anti-Spoofing & Key Whitelist
    // -------------------------------------------------------------------------

    @Test
    fun parser_rejectsLeapYearOverridesForOfficialVerifiedYearsAndOutOfScopeYears() {
        // Attempt to tamper with official verified years 1350, 1403, 1404, 1405
        for (protectedYear in listOf(1350, 1403, 1404, 1405)) {
            val attackPack = buildValidImportedPack(
                coveredYears = listOf(protectedYear),
                solarDateInt = protectedYear * 10_000 + 101,
                lunarDateInt = protectedYear * 10_000 + 115,
                leapYearOverrides = listOf(
                    LeapYearOverride(
                        year = protectedYear,
                        isLeap = !engine.isLeapYear(protectedYear),
                        trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                        sourceNote = "Unauthorized attempt on verified year $protectedYear"
                    )
                )
            )
            val json = HolidayPackParser.serializeToJson(attackPack, recomputePayloadHash = true)
            assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
                HolidayPackParser.parseAndValidate(json, HolidayPackSource.IMPORTED_STORAGE)
            }
        }

        // Future year 1407 NOT listed in coveredYears must be rejected
        val uncoveredOverridePack = buildValidImportedPack(
            coveredYears = listOf(1406),
            solarDateInt = 14060101,
            lunarDateInt = 14060114,
            leapYearOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Out-of-scope override for uncovered year 1407"
                )
            )
        )
        val uncoveredJson = HolidayPackParser.serializeToJson(uncoveredOverridePack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
            HolidayPackParser.parseAndValidate(uncoveredJson, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Imported pack claiming CalendarTrustLevel.OFFICIAL_VERIFIED on future override must be rejected
        val spoofedCalendarTrustPack = buildValidImportedPack(
            coveredYears = listOf(1407),
            solarDateInt = 14070101,
            lunarDateInt = 14070115,
            leapYearOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED,
                    sourceNote = "Spoofed official calendar trust claim"
                )
            )
        )
        val spoofedJson = HolidayPackParser.serializeToJson(spoofedCalendarTrustPack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
            HolidayPackParser.parseAndValidate(spoofedJson, HolidayPackSource.IMPORTED_STORAGE)
        }
    }

    @Test
    fun parser_rejectsOfficialVerifiedSpoofingInImportedPacksAndMarksAuthenticityUnverified() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        // Imported pack claiming OFFICIAL_VERIFIED on a solar holiday even with valid SHA-256
        val spoofedSolarPack = buildValidImportedPack(
            packVersion = "1405-spoofed-official",
            solarTrustLevel = HolidayTrustLevel.OFFICIAL_VERIFIED
        )
        val spoofedSolarJson = HolidayPackParser.serializeToJson(spoofedSolarPack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_OFFICIAL_CLAIM) {
            manager.importFromStream(ByteArrayInputStream(spoofedSolarJson.toByteArray(StandardCharsets.UTF_8)))
        }

        // Imported pack claiming OFFICIAL_VERIFIED on a lunar holiday
        val spoofedLunarPack = buildValidImportedPack(
            packVersion = "1405-spoofed-lunar",
            lunarEntry = OfficialHolidayEntry(
                jalaliDateInt = 14050125,
                titleFa = "شهادت امام جعفر صادق (ع)",
                calendarOrigin = HolidayCalendarOrigin.LUNAR_HIJRI,
                trustLevel = HolidayTrustLevel.OFFICIAL_VERIFIED,
                isLunarTentative = false,
                uncertaintyDays = 0,
                noteFa = "ادعای رسمی بدون امضای معتبر",
                sourceAuthority = "مرکز تقویم مؤسسه ژئوفیزیک دانشگاه تهران (IGUT)"
            )
        )
        val spoofedLunarJson = HolidayPackParser.serializeToJson(spoofedLunarPack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_OFFICIAL_CLAIM) {
            HolidayPackParser.parseAndValidate(spoofedLunarJson, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Legitimate imported pack must explicitly carry IMPORTED_UNVERIFIED authenticity
        val validImported = buildValidImportedPack(packVersion = "1405-unverified-user-pack")
        val validJson = HolidayPackParser.serializeToJson(validImported, recomputePayloadHash = true)
        val parsed = manager.importFromStream(ByteArrayInputStream(validJson.toByteArray(StandardCharsets.UTF_8)))
        assertEquals(HolidayPackSource.IMPORTED_STORAGE, parsed.packSource)
        assertEquals(HolidayPackAuthenticity.IMPORTED_UNVERIFIED, parsed.packAuthenticity)
    }

    @Test
    fun parser_rejectsUnknownJsonKeysAtAllSixSchemaLevels() {
        val basePack = buildValidImportedPack(
            coveredYears = listOf(1407),
            solarDateInt = 14070101,
            lunarDateInt = 14070115,
            leapYearOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Override for key whitelist test"
                )
            )
        )
        val validJson = HolidayPackParser.serializeToJson(basePack, recomputePayloadHash = true)

        // Level 1: Root object unknown key
        val rootMutated = JSONObject(validJson).apply { put("injectedRootKey", "evil") }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(rootMutated, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Level 2: provenance object unknown key
        val provenanceMutated = JSONObject(validJson).apply {
            getJSONObject("provenance").put("injectedProvenanceKey", true)
        }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(provenanceMutated, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Level 3: provenance.sources[0] unknown key
        val sourceMutated = JSONObject(validJson).apply {
            getJSONObject("provenance").getJSONArray("sources").getJSONObject(0)
                .put("injectedSourceKey", "unhashed")
        }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(sourceMutated, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Level 4: solarFixedHolidays[0] unknown key
        val solarMutated = JSONObject(validJson).apply {
            getJSONArray("solarFixedHolidays").getJSONObject(0)
                .put("injectedSolarKey", 42)
        }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(solarMutated, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Level 5: lunarHijriHolidays[0] unknown key
        val lunarMutated = JSONObject(validJson).apply {
            getJSONArray("lunarHijriHolidays").getJSONObject(0)
                .put("injectedLunarKey", "unverified")
        }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(lunarMutated, HolidayPackSource.IMPORTED_STORAGE)
        }

        // Level 6: leapYearOverrides[0] unknown key
        val overrideMutated = JSONObject(validJson).apply {
            getJSONArray("leapYearOverrides").getJSONObject(0)
                .put("injectedOverrideKey", "bypass")
        }.toString()
        assertValidationError(HolidayPackErrorReason.UNKNOWN_JSON_FIELD) {
            HolidayPackParser.parseAndValidate(overrideMutated, HolidayPackSource.IMPORTED_STORAGE)
        }
    }

    @Test
    fun officialVerifiedYears1350To1405_remainCompletelyImmutableAfterInvalidOrUnauthorizedImports() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        val expectedLeapSnapshot = (1350..1405).associateWith { engine.isLeapYear(it) }
        val expectedTrustSnapshot = (1350..1405).associateWith { engine.getTrustLevel(it) }

        for (targetYear in listOf(1350, 1375, 1403, 1404, 1405)) {
            val attackPack = buildValidImportedPack(
                coveredYears = listOf(targetYear),
                solarDateInt = targetYear * 10_000 + 101,
                lunarDateInt = targetYear * 10_000 + 115,
                leapYearOverrides = listOf(
                    LeapYearOverride(
                        year = targetYear,
                        isLeap = !expectedLeapSnapshot.getValue(targetYear),
                        trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                        sourceNote = "Attack on $targetYear"
                    )
                )
            )
            val bytes = HolidayPackParser.serializeToJson(attackPack, recomputePayloadHash = true)
                .toByteArray(StandardCharsets.UTF_8)

            assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
                manager.importFromStream(
                    inputStream = ByteArrayInputStream(bytes),
                    overridePolicy = LeapYearOverridePolicy.DENY_IMPORTED_OVERRIDES
                )
            }
        }

        for (year in 1350..1405) {
            assertEquals("Official year $year leap status must never change", expectedLeapSnapshot[year], engine.isLeapYear(year))
            assertEquals("Official year $year trust level must stay OFFICIAL_VERIFIED", expectedTrustSnapshot[year], engine.getTrustLevel(year))
        }
        assertEquals(0, engine.getProvenance().activeOverridesCount)
    }

    // -------------------------------------------------------------------------
    // 3. Import, SAF content:// URI, Policy & Engine Coordination
    // -------------------------------------------------------------------------

    @Test
    fun importFromStream_validPackPersistsUpdatesSnapshotAndSurvivesReload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        val customPack = buildValidImportedPack(packVersion = "1405-custom-v2.0.0")
        val jsonBytes = HolidayPackParser.serializeToJson(customPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

        val imported = manager.importFromStream(ByteArrayInputStream(jsonBytes))

        assertEquals("1405-custom-v2.0.0", imported.packVersion)
        assertEquals(HolidayPackSource.IMPORTED_STORAGE, imported.packSource)
        assertEquals(HolidayPackAuthenticity.IMPORTED_UNVERIFIED, imported.packAuthenticity)
        assertEquals(imported, manager.getActivePackSnapshot())
        assertTrue(File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME).exists())

        // Fresh manager pointed at the same storage directory reloads the persisted imported pack
        val freshManager = createManager(dispatcher)
        val reloaded = freshManager.loadActivePack()
        assertEquals("1405-custom-v2.0.0", reloaded.packVersion)
        assertEquals(HolidayPackSource.IMPORTED_STORAGE, reloaded.packSource)
        assertEquals(HolidayPackAuthenticity.IMPORTED_UNVERIFIED, reloaded.packAuthenticity)

        // Reset restores bundled default pack
        val restored = freshManager.resetToBundledPack()
        assertEquals("1404-1406-v1.0.0", restored.packVersion)
        assertEquals(HolidayPackSource.BUNDLED_ASSET, restored.packSource)
        assertEquals(HolidayPackAuthenticity.BUNDLED_APK_VERIFIED, restored.packAuthenticity)
    }

    @Test
    fun importAndStartup_unconditionallyRejectImportedLeapYearOverridesUnderDefinitiveDenyPolicy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        val bundled = manager.loadActivePack()

        assertFalse("1407 is non-leap in default v1.5 table", engine.isLeapYear(1407))
        assertFalse("1407/12/30 is invalid before override", engine.isValidDate(1407, 12, 30))

        val overridePack = buildValidImportedPack(
            packVersion = "1407-override-v1.0.0",
            coveredYears = listOf(1407),
            solarDateInt = 14071230, // Structurally valid against sandbox override, but blocked by DENY_IMPORTED_OVERRIDES
            lunarDateInt = 14070115,
            leapYearOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Plaintext metadata note must NOT unlock override without PKI signature"
                )
            )
        )
        val jsonBytes = HolidayPackParser.serializeToJson(overridePack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

        // Definitive DENY_IMPORTED_OVERRIDES policy blocks imported overrides even with metadata strings
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
            manager.importFromStream(ByteArrayInputStream(jsonBytes))
        }
        assertFalse("Engine must remain unchanged when policy rejects override", engine.isLeapYear(1407))
        assertEquals(bundled.packVersion, manager.getActivePackSnapshot()?.packVersion)
        assertEquals(0, engine.getProvenance().activeOverridesCount)

        // Startup reload enforces the exact same policy, quarantines unauthorized file, and keeps bundled active
        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val quarantineFile = File(
            tempStorageDir,
            "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.QUARANTINE_SUFFIX}"
        )
        activeFile.writeBytes(jsonBytes)

        val freshManager = createManager(dispatcher)
        val reloaded = freshManager.loadActivePack()
        assertEquals(HolidayPackSource.BUNDLED_ASSET, reloaded.packSource)
        assertEquals("1404-1406-v1.0.0", reloaded.packVersion)
        assertFalse("Unauthorized active file must be moved out of active path", activeFile.exists())
        assertTrue("Unauthorized active file must be preserved in quarantine after inspection", quarantineFile.exists())
        assertTrue(quarantineFile.readBytes().contentEquals(jsonBytes))
        val readyState = freshManager.loadStateFlow.value as HolidayPackLoadState.Ready
        assertNotNull("Transparent notice must explain unauthorized override rejection", readyState.notice)
        assertEquals(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE, readyState.notice?.reason)
        assertFalse("Engine must remain unchanged after startup quarantine", engine.isLeapYear(1407))
        assertEquals(GregorianDate(2029, 3, 20), engine.jalaliToGregorian(JalaliDate(1408, 1, 1)))
    }

    @Test
    fun importFromSafUri_succeedsWithRealContentUriViaContentResolver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        val safPack = buildValidImportedPack(
            packVersion = "1406-saf-import-v1",
            coveredYears = listOf(1406),
            solarDateInt = 14060101,
            lunarDateInt = 14060114
        )
        val jsonBytes = HolidayPackParser.serializeToJson(safPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        val contentUri = Uri.parse("content://com.hadafmand.app.saf.test/holidays/pack_1406.json")

        Shadows.shadowOf(context.contentResolver)
            .registerInputStream(contentUri, ByteArrayInputStream(jsonBytes))

        val imported = manager.importFromSafUri(
            contentResolver = context.contentResolver,
            uri = contentUri
        )

        assertEquals("1406-saf-import-v1", imported.packVersion)
        assertEquals(HolidayPackSource.IMPORTED_STORAGE, imported.packSource)
        assertEquals(HolidayPackAuthenticity.IMPORTED_UNVERIFIED, imported.packAuthenticity)
        assertTrue(manager.isOfficialHoliday(14060101))
        assertTrue(File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME).exists())
    }

    @Test
    fun importFromSafUri_rejectsWhenOpenInputStreamReturnsNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        val authority = "com.hadafmand.app.saf.nullprovider"
        Robolectric.buildContentProvider(NullStreamContentProvider::class.java)
            .create(authority)

        val missingUri = Uri.parse("content://$authority/missing_pack.json")
        assertNull(
            "Precondition: ContentResolver.openInputStream must return null for NullStreamContentProvider",
            context.contentResolver.openInputStream(missingUri)
        )

        assertValidationError(HolidayPackErrorReason.IO_FAILURE) {
            manager.importFromSafUri(
                contentResolver = context.contentResolver,
                uri = missingUri
            )
        }
        assertEquals("1404-1406-v1.0.0", manager.getActivePackSnapshot()?.packVersion)
    }

    // -------------------------------------------------------------------------
    // 4. Crash Recovery, Corruption Handling & Real Post-Validation Rollback
    // -------------------------------------------------------------------------

    @Test
    fun importFromStream_postValidationIoFailureTriggersRealRollbackAndPreservesEngineAndDisk() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val realStore = DefaultHolidayPackFileStore()
        var failTempPromote = false
        var failTempWrite = false

        val faultInjectingStore = object : HolidayPackFileStore by realStore {
            override fun writeAndSync(file: File, data: ByteArray) {
                if (failTempWrite && file.name.endsWith(OfficialHolidayPackManager.TEMP_SUFFIX)) {
                    throw IOException("Simulated disk full during temp write")
                }
                realStore.writeAndSync(file, data)
            }

            override fun rename(from: File, to: File): Boolean {
                if (failTempPromote && from.name.endsWith(OfficialHolidayPackManager.TEMP_SUFFIX)) {
                    return false // Fails AFTER activeFile has already been moved to .bak!
                }
                return realStore.rename(from, to)
            }
        }

        val manager = createManager(
            dispatcher = dispatcher,
            fileStore = faultInjectingStore
        )
        manager.loadActivePack()

        // Install healthy baseline imported pack first (no override -> 1407 remains non-leap)
        val baselinePack = buildValidImportedPack(
            packVersion = "1406-baseline-healthy",
            coveredYears = listOf(1406),
            solarDateInt = 14060101,
            lunarDateInt = 14060114
        )
        val baselineBytes = HolidayPackParser.serializeToJson(baselinePack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        manager.importFromStream(ByteArrayInputStream(baselineBytes))

        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val backupFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}")
        val tempFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.TEMP_SUFFIX}")
        val journalFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.JOURNAL_SUFFIX}")
        assertTrue(activeFile.readBytes().contentEquals(baselineBytes))

        // Valid candidate pack (no overrides under DENY_IMPORTED_OVERRIDES) to exercise disk rollback
        val candidatePack = buildValidImportedPack(
            packVersion = "1406-failing-commit",
            coveredYears = listOf(1406),
            solarDateInt = 14060102,
            lunarDateInt = 14060115
        )
        val candidateBytes = HolidayPackParser.serializeToJson(candidatePack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

        // Failure A: Write failure during .tmp write
        failTempWrite = true
        assertValidationError(HolidayPackErrorReason.IO_FAILURE) {
            manager.importFromStream(ByteArrayInputStream(candidateBytes))
        }
        failTempWrite = false
        assertTrue("Active file must remain untouched after temp write failure", activeFile.readBytes().contentEquals(baselineBytes))
        assertFalse("1407 must remain non-leap after temp write failure", engine.isLeapYear(1407))

        // Failure B: Rename failure AFTER activeFile was moved to .bak -> exercises full rollback path!
        failTempPromote = true
        assertValidationError(HolidayPackErrorReason.IO_FAILURE) {
            manager.importFromStream(ByteArrayInputStream(candidateBytes))
        }
        failTempPromote = false

        // Verify rollback restored activeFile from .bak, cleaned staging files, and kept engine intact
        assertTrue("Active file must be restored from .bak during rollback", activeFile.exists())
        assertTrue("Restored active file bytes must equal baseline", activeFile.readBytes().contentEquals(baselineBytes))
        assertFalse("Backup file must not linger after rollback", backupFile.exists())
        assertFalse("Temp file must be deleted on rollback", tempFile.exists())
        assertFalse("Journal file must be deleted on rollback", journalFile.exists())
        assertEquals("1406-baseline-healthy", manager.getActivePackSnapshot()?.packVersion)
        assertFalse("JalaliCalendarEngine must remain unchanged after rollback", engine.isLeapYear(1407))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
    }

    @Test
    fun loadActivePack_recoversFromBackupAfterSimulatedMidCommitCrashAndCleansOrphans() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val healthyPack = buildValidImportedPack(
            packVersion = "1406-pre-crash-healthy",
            coveredYears = listOf(1406),
            solarDateInt = 14060101,
            lunarDateInt = 14060114
        )
        val healthyBytes = HolidayPackParser.serializeToJson(healthyPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

        // Simulate a crash right after renaming activeFile -> .bak while .tmp & .journal remain
        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val backupFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}")
        val tempFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.TEMP_SUFFIX}")
        val legacyTempFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.TEMP_SUFFIX}.legacy-uuid")
        val journalFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.JOURNAL_SUFFIX}")

        backupFile.writeBytes(healthyBytes)
        tempFile.writeText("{partial-uncommitted-payload")
        legacyTempFile.writeText("{orphan-legacy-tmp")
        journalFile.writeText("COMMITTING\n")
        assertFalse(activeFile.exists())

        val manager = createManager(dispatcher)
        val recovered = manager.loadActivePack()

        assertEquals("1406-pre-crash-healthy", recovered.packVersion)
        assertEquals(HolidayPackSource.IMPORTED_STORAGE, recovered.packSource)
        assertEquals(HolidayPackAuthenticity.IMPORTED_UNVERIFIED, recovered.packAuthenticity)
        assertTrue("Recovered .bak must be promoted back to activeFile", activeFile.exists())
        assertTrue(activeFile.readBytes().contentEquals(healthyBytes))
        assertFalse("Recovered .bak should be moved into activeFile", backupFile.exists())
        assertFalse("Orphan .tmp must be deleted on startup", tempFile.exists())
        assertFalse("Legacy orphan .tmp.<uuid> must be deleted on startup", legacyTempFile.exists())
        assertFalse("Stale .journal must be deleted on startup", journalFile.exists())
    }

    @Test
    fun loadActivePack_recoversFromCorruptedActiveFileUsingBackupOrFallsBackCleanlyToBundled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val backupFile = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}")

        // Case A: Active file is corrupted on disk, valid .bak exists -> recover .bak
        val backupPack = buildValidImportedPack(packVersion = "1405-healthy-backup")
        val backupBytes = HolidayPackParser.serializeToJson(backupPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        activeFile.writeText("{corrupted-active-json")
        backupFile.writeBytes(backupBytes)

        val managerA = createManager(dispatcher)
        val recoveredFromBackup = managerA.loadActivePack()
        assertEquals("1405-healthy-backup", recoveredFromBackup.packVersion)
        assertTrue(activeFile.exists())
        assertTrue(activeFile.readBytes().contentEquals(backupBytes))
        assertFalse(backupFile.exists())

        // Case B: Active file is corrupted on disk and no backup exists -> delete corrupted file & load bundled
        activeFile.writeText("{corrupted-with-no-backup")
        val managerB = createManager(dispatcher)
        val fallbackPack = managerB.loadActivePack()
        assertEquals("1404-1406-v1.0.0", fallbackPack.packVersion)
        assertEquals(HolidayPackSource.BUNDLED_ASSET, fallbackPack.packSource)
        assertFalse("Corrupted active file with no valid backup must be deleted", activeFile.exists())
    }

    // -------------------------------------------------------------------------
    // 5. Startup Lifecycle, Non-Silent Pre-Load/Error & Concurrency
    // -------------------------------------------------------------------------

    @Test
    fun manager_hasNoSilentPreLoadOrErrorFailures_andApplicationLoadsAsynchronouslyOnStartup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val freshManager = createManager(dispatcher)

        // Before loadActivePack(): state is explicitly Loading; lookup is Unavailable; boolean helper throws
        assertEquals(HolidayPackLoadState.Loading, freshManager.loadStateFlow.value)
        val preLoadLookup = freshManager.queryHoliday(14040101)
        assertTrue(preLoadLookup is HolidayLookupResult.Unavailable)
        assertEquals(HolidayPackLoadState.Loading, (preLoadLookup as HolidayLookupResult.Unavailable).loadState)

        try {
            freshManager.isOfficialHoliday(14040101)
            fail("isOfficialHoliday must throw IllegalStateException before load completes")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("loading", ignoreCase = true))
        }

        try {
            freshManager.holidaysOn(14040101)
            fail("holidaysOn must throw IllegalStateException before load completes")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("loading", ignoreCase = true))
        }

        // Broken bundled asset -> explicit Error state, never silent false
        val failingManager = createManager(
            dispatcher = dispatcher,
            bundledPackOpener = { throw IOException("Simulated missing asset") }
        )
        assertValidationError(HolidayPackErrorReason.IO_FAILURE) {
            failingManager.loadActivePack()
        }
        val errorState = failingManager.loadStateFlow.value
        assertTrue("Load state must be HolidayPackLoadState.Error", errorState is HolidayPackLoadState.Error)
        assertEquals(HolidayPackErrorReason.IO_FAILURE, (errorState as HolidayPackLoadState.Error).reason)
        assertTrue(failingManager.queryHoliday(14040101) is HolidayLookupResult.Unavailable)

        try {
            failingManager.isOfficialHoliday(14040101)
            fail("isOfficialHoliday must throw IllegalStateException in Error state")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("unavailable", ignoreCase = true))
        }

        // Verify real HadafmandApplication startup launches background load on Dispatchers.IO
        val app = context as HadafmandApplication
        val initJob = app.container.holidayPackInitJob
        assertNotNull("HadafmandApplication.onCreate() must start background holiday pack init job", initJob)
        runBlocking { initJob!!.join() }

        val appManager = app.container.officialHolidayPackManager
        val finalState = appManager.loadStateFlow.value
        assertTrue("App startup must transition holiday manager to Ready", finalState is HolidayPackLoadState.Ready)
        val lookup = appManager.queryHoliday(14040101)
        assertTrue(lookup is HolidayLookupResult.Loaded)
        val loaded = lookup as HolidayLookupResult.Loaded
        assertTrue(loaded.isOfficialHoliday)
        assertEquals(HolidayPackAuthenticity.BUNDLED_APK_VERIFIED, loaded.packAuthenticity)
    }

    @Test
    fun concurrentReadersAndWriters_maintainConsistentSnapshotsWithoutRaceOrCorruption() = runBlocking {
        val manager = createManager(dispatcher = Dispatchers.IO)
        manager.loadActivePack()

        val packs = (1..8).map { idx ->
            val dateInt = 14050100 + idx
            val pack = buildValidImportedPack(
                packVersion = "1405-concurrent-v$idx",
                coveredYears = listOf(1405),
                solarDateInt = dateInt,
                lunarDateInt = 14050200 + idx
            )
            val bytes = HolidayPackParser.serializeToJson(pack, recomputePayloadHash = true)
                .toByteArray(StandardCharsets.UTF_8)
            Triple(pack.packVersion, dateInt, bytes)
        }

        val writerJobs = packs.map { (_, _, bytes) ->
            async(Dispatchers.IO) {
                manager.importFromStream(ByteArrayInputStream(bytes))
            }
        }

        val readerJobs = (1..16).map {
            async(Dispatchers.Default) {
                repeat(25) {
                    val state = manager.loadStateFlow.value
                    assertTrue("Concurrent state must stay Ready during valid updates", state is HolidayPackLoadState.Ready)
                    val snap = (state as HolidayPackLoadState.Ready).pack
                    assertNotNull(snap.packVersion)
                    if (snap.packVersion.startsWith("1405-concurrent-v")) {
                        val versionIdx = snap.packVersion.substringAfterLast('v').toInt()
                        val expectedSolarDate = 14050100 + versionIdx
                        assertTrue(
                            "Snapshot ${snap.packVersion} must match its own solar date $expectedSolarDate",
                            snap.isOfficialHoliday(expectedSolarDate)
                        )
                    }
                    val lookup = manager.queryHoliday(14050101)
                    assertTrue(lookup is HolidayLookupResult.Loaded)
                }
            }
        }

        writerJobs.awaitAll()
        readerJobs.awaitAll()

        // Final persisted file on disk must match the final active snapshot in memory
        val finalSnapshot = requireNotNull(manager.getActivePackSnapshot())
        val reloaded = createManager(dispatcher = Dispatchers.IO).loadActivePack()
        assertEquals(finalSnapshot.packVersion, reloaded.packVersion)
        assertEquals(finalSnapshot.packPayloadSha256, reloaded.packPayloadSha256)
    }

    // -------------------------------------------------------------------------
    // 6. Existing Strict Parser & Storage Validation Tests
    // -------------------------------------------------------------------------

    @Test
    fun parser_rejectsMalformedOrTruncatedJson() {
        val truncated = "{\"schemaVersion\": 1, \"packVersion\": \"broken\""
        assertValidationError(HolidayPackErrorReason.MALFORMED_JSON) {
            HolidayPackParser.parseAndValidate(truncated)
        }

        assertValidationError(HolidayPackErrorReason.MALFORMED_JSON) {
            HolidayPackParser.parseAndValidate(ByteArray(0))
        }

        assertValidationError(HolidayPackErrorReason.MALFORMED_JSON) {
            HolidayPackParser.parseAndValidate(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte()))
        }
    }

    @Test
    fun parser_rejectsUnsupportedSchemaVersion() {
        val validPack = buildValidImportedPack(schemaVersion = 99)
        val json = HolidayPackParser.serializeToJson(validPack, recomputePayloadHash = true)

        assertValidationError(HolidayPackErrorReason.UNSUPPORTED_SCHEMA_VERSION) {
            HolidayPackParser.parseAndValidate(json)
        }
    }

    @Test
    fun parser_rejectsInvalidJalaliDatesViaJalaliDateIntValidator() {
        // 1404 is non-leap -> 1404/12/30 is strictly invalid
        val invalidEsfand30Pack = buildValidImportedPack(
            coveredYears = listOf(1404),
            solarDateInt = 14041230,
            lunarDateInt = 14040111
        )
        val esfand30Json = HolidayPackParser.serializeToJson(invalidEsfand30Pack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.INVALID_JALALI_DATE) {
            HolidayPackParser.parseAndValidate(esfand30Json)
        }

        // Impossible day 32 in Ordibehesht -> 14040232
        val invalidDay32Pack = buildValidImportedPack(
            coveredYears = listOf(1404),
            solarDateInt = 14040101,
            lunarDateInt = 14040232
        )
        val day32Json = HolidayPackParser.serializeToJson(invalidDay32Pack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.INVALID_JALALI_DATE) {
            HolidayPackParser.parseAndValidate(day32Json)
        }
    }

    @Test
    fun parser_rejectsTamperedPayloadOrInvalidHash() {
        val pack = buildValidImportedPack(packVersion = "1405-tamper-test")
        val validJson = HolidayPackParser.serializeToJson(pack, recomputePayloadHash = true)

        val tamperedJson = validJson.replace("عید نوروز آزمایشی", "عید نوروز دستکاری‌شده")
        assertValidationError(HolidayPackErrorReason.HASH_MISMATCH) {
            HolidayPackParser.parseAndValidate(tamperedJson)
        }

        val badHashPack = pack.copy(packPayloadSha256 = "not-a-valid-sha256")
        val badHashJson = HolidayPackParser.serializeToJson(badHashPack, recomputePayloadHash = false)
        assertValidationError(HolidayPackErrorReason.INVALID_HASH_FORMAT) {
            HolidayPackParser.parseAndValidate(badHashJson)
        }
    }

    @Test
    fun importFromStream_rejectsPayloadLargerThanOneMegabyte() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        val oversizedBytes = ByteArray(HolidayPackParser.MAX_PACK_SIZE_BYTES + 1) { ' '.code.toByte() }
        assertValidationError(HolidayPackErrorReason.FILE_TOO_LARGE) {
            manager.importFromStream(ByteArrayInputStream(oversizedBytes))
        }
    }

    @Test
    fun failedImports_preservePreviousHealthyPackStorageAndCalendarEngineState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val manager = createManager(dispatcher)
        manager.loadActivePack()

        // First install a healthy custom imported pack (no overrides under DENY_IMPORTED_OVERRIDES)
        val healthyPack = buildValidImportedPack(
            packVersion = "1406-healthy-v1",
            coveredYears = listOf(1405, 1406),
            solarDateInt = 14050101,
            lunarDateInt = 14050125
        )
        val healthyBytes = HolidayPackParser.serializeToJson(healthyPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        manager.importFromStream(ByteArrayInputStream(healthyBytes))

        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val healthyFileBytesBefore = activeFile.readBytes()

        // Attempt 1: malformed JSON
        assertValidationError(HolidayPackErrorReason.MALFORMED_JSON) {
            manager.importFromStream(ByteArrayInputStream("{broken".toByteArray(StandardCharsets.UTF_8)))
        }

        // Attempt 2: tampered hash
        val tamperedPack = buildValidImportedPack(packVersion = "1405-evil-v2")
        val tamperedBytes = HolidayPackParser.serializeToJson(tamperedPack, recomputePayloadHash = true)
            .replace("1405-evil-v2", "1405-evil-tampered")
            .toByteArray(StandardCharsets.UTF_8)
        assertValidationError(HolidayPackErrorReason.HASH_MISMATCH) {
            manager.importFromStream(ByteArrayInputStream(tamperedBytes))
        }

        // Attempt 3: invalid date
        val invalidDatePack = buildValidImportedPack(
            coveredYears = listOf(1404),
            solarDateInt = 14041230,
            lunarDateInt = 14040111
        )
        val invalidDateBytes = HolidayPackParser.serializeToJson(invalidDatePack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        assertValidationError(HolidayPackErrorReason.INVALID_JALALI_DATE) {
            manager.importFromStream(ByteArrayInputStream(invalidDateBytes))
        }

        // Attempt 4: oversized file > 1 MiB
        val oversized = ByteArray(HolidayPackParser.MAX_PACK_SIZE_BYTES + 16) { 'a'.code.toByte() }
        assertValidationError(HolidayPackErrorReason.FILE_TOO_LARGE) {
            manager.importFromStream(ByteArrayInputStream(oversized))
        }

        // Attempt 5: unauthorized leapYearOverrides under DENY_IMPORTED_OVERRIDES
        val overrideAttackPack = buildValidImportedPack(
            packVersion = "1407-unauth-override",
            coveredYears = listOf(1407),
            solarDateInt = 14070101,
            lunarDateInt = 14070115,
            leapYearOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Unauthorized override attempt"
                )
            )
        )
        val overrideAttackBytes = HolidayPackParser.serializeToJson(overrideAttackPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        assertValidationError(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE) {
            manager.importFromStream(ByteArrayInputStream(overrideAttackBytes))
        }

        // Verify previous healthy pack, persisted file bytes, and engine state are 100% intact
        assertEquals("1406-healthy-v1", manager.getActivePackSnapshot()?.packVersion)
        assertEquals("1406-healthy-v1", manager.activePackFlow.value?.packVersion)
        assertTrue(activeFile.readBytes().contentEquals(healthyFileBytesBefore))
        assertFalse("Engine leap status on 1407 must remain unchanged", engine.isLeapYear(1407))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
    }

    @Test
    fun parser_rejectsDuplicateEntriesAndInvalidOfficialDocumentSha256() {
        val dupEntry = OfficialHolidayEntry(
            jalaliDateInt = 14050101,
            titleFa = "جشن نوروز",
            calendarOrigin = HolidayCalendarOrigin.SOLAR_HIJRI_FIXED,
            trustLevel = HolidayTrustLevel.IMPORTED_UNVERIFIED,
            isLunarTentative = false,
            uncertaintyDays = 0,
            noteFa = "تکرار آزمایشی",
            sourceAuthority = "مرکز تقویم"
        )
        val duplicatePack = buildValidImportedPack().copy(
            solarFixedHolidays = listOf(dupEntry, dupEntry)
        )
        val duplicateJson = HolidayPackParser.serializeToJson(duplicatePack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.DUPLICATE_HOLIDAY_ENTRY) {
            HolidayPackParser.parseAndValidate(duplicateJson)
        }

        val badDocHashPack = buildValidImportedPack().copy(
            officialSourceDocumentSha256 = "invalid-doc-sha256"
        )
        val badDocHashJson = HolidayPackParser.serializeToJson(badDocHashPack, recomputePayloadHash = true)
        assertValidationError(HolidayPackErrorReason.INVALID_HASH_FORMAT) {
            HolidayPackParser.parseAndValidate(badDocHashJson)
        }
    }

    @Test
    fun manager_rejectsPathTraversalAndNonContentSafUris() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        val traversalManager = createManager(dispatcher, activeFileName = "../escape.json")
        assertValidationError(HolidayPackErrorReason.INVALID_STORAGE_PATH) {
            traversalManager.loadActivePack()
        }

        val normalManager = createManager(dispatcher)
        assertValidationError(HolidayPackErrorReason.INVALID_STORAGE_PATH) {
            normalManager.importFromSafUri(
                contentResolver = context.contentResolver,
                uri = Uri.parse("file:///etc/passwd")
            )
        }
    }

    @Test
    fun appContainer_providesOfficialHolidayPackManagerSingleton() {
        val app = context as HadafmandApplication
        val first = app.container.officialHolidayPackManager
        val second = app.container.officialHolidayPackManager
        assertNotNull(first)
        assertSame(first, second)
    }

    private fun buildValidImportedPack(
        schemaVersion: Int = HolidayPackParser.SUPPORTED_SCHEMA_VERSION,
        packVersion: String = "1405-test-v1.0.0",
        coveredYears: List<Int> = listOf(1405),
        solarDateInt: Int = 14050101,
        lunarDateInt: Int = 14050125,
        solarTrustLevel: HolidayTrustLevel = HolidayTrustLevel.IMPORTED_UNVERIFIED,
        lunarEntry: OfficialHolidayEntry? = null,
        leapYearOverrides: List<LeapYearOverride> = emptyList()
    ): OfficialHolidayPack = OfficialHolidayPack(
        schemaVersion = schemaVersion,
        packVersion = packVersion,
        provenance = HolidayPackProvenance(
            summaryFa = "بسته آزمایشی وارداتی تعطیلات",
            verificationStatus = "USER_IMPORTED_TEST",
            payloadHashCanonicalRule = HolidayPackParser.CANONICAL_HASH_RULE_V1,
            sources = listOf(
                HolidaySourceReference(
                    titleFa = "منبع آزمایشی تقویم",
                    url = "https://calendar.ut.ac.ir",
                    year = coveredYears.first(),
                    publishedDate = null,
                    verificationStatus = "USER_IMPORTED_TEST"
                )
            )
        ),
        sourceAuthority = "بسته وارداتی کاربر (فاقد امضای رسمی)",
        officialSourceDocumentVersion = "TEST-DOC-V1",
        officialSourceDocumentSha256 = null,
        packPayloadSha256 = "0".repeat(64),
        coveredYears = coveredYears,
        solarFixedHolidays = listOf(
            OfficialHolidayEntry(
                jalaliDateInt = solarDateInt,
                titleFa = "عید نوروز آزمایشی",
                calendarOrigin = HolidayCalendarOrigin.SOLAR_HIJRI_FIXED,
                trustLevel = solarTrustLevel,
                isLunarTentative = false,
                uncertaintyDays = 0,
                noteFa = "تعطیل ثابت شمسی آزمایشی",
                sourceAuthority = "بسته وارداتی کاربر"
            )
        ),
        lunarHijriHolidays = listOf(
            lunarEntry ?: OfficialHolidayEntry(
                jalaliDateInt = lunarDateInt,
                titleFa = "مناسبت قمری آزمایشی",
                calendarOrigin = HolidayCalendarOrigin.LUNAR_HIJRI,
                trustLevel = HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE,
                isLunarTentative = true,
                uncertaintyDays = 1,
                noteFa = "مناسبت قمری تابع رؤیت هلال",
                sourceAuthority = "بسته وارداتی کاربر"
            )
        ),
        leapYearOverrides = leapYearOverrides,
        packSource = HolidayPackSource.IMPORTED_STORAGE,
        packAuthenticity = HolidayPackAuthenticity.IMPORTED_UNVERIFIED
    )

    private inline fun assertValidationError(
        expectedReason: HolidayPackErrorReason,
        block: () -> Unit
    ) {
        try {
            block()
            fail("Expected HolidayPackValidationException($expectedReason), but succeeded")
        } catch (e: HolidayPackValidationException) {
            assertEquals(
                "Unexpected HolidayPackErrorReason (message=${e.message})",
                expectedReason,
                e.reason
            )
        }
    }

    class NullStreamContentProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null
        override fun getType(uri: Uri): String? = "application/json"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = null
        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? = null
    }
}
