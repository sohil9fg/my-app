package com.hadafmand.app.core.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Direct security tests for [JalaliCalendarEngine] proving that bypassing HolidayPackParser
 * cannot alter official verified years (1350..1405), forge [CalendarTrustLevel.OFFICIAL_VERIFIED],
 * override out-of-range years, or corrupt the previous calendar snapshot on failure.
 */
class CalendarOverrideSecurityTest {

    private lateinit var engine: JalaliCalendarEngine

    @Before
    fun setUp() {
        engine = JalaliCalendarEngine()
    }

    @Test
    fun directOverride_ofOfficialYear1403_isRejectedByEngine() {
        val baselineJdn1403 = engine.jalaliToJdn(JalaliDate(1403, 1, 1))
        val baselineLeap1403 = engine.isLeapYear(1403)
        assertTrue(baselineLeap1403)

        val attack1403 = LeapYearOverride(
            year = 1403,
            isLeap = false,
            trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
            sourceNote = "Direct engine bypass attempt on 1403"
        )

        assertThrowsIllegalArgument("direct applyLeapYearOverrides(1403)") {
            engine.applyLeapYearOverrides(listOf(attack1403))
        }

        assertEquals(baselineJdn1403, engine.jalaliToJdn(JalaliDate(1403, 1, 1)))
        assertEquals(baselineLeap1403, engine.isLeapYear(1403))
        assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, engine.getTrustLevel(1403))
        assertEquals(30, engine.daysInMonth(1403, 12))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
    }

    @Test
    fun directOverride_ofOfficialYears1404And1405_andEntire1350To1405Range_isRejectedByEngine() {
        val officialTargets = listOf(1350, 1370, 1375, 1403, 1404, 1405)
        for (year in officialTargets) {
            val beforeLeap = engine.isLeapYear(year)
            val attack = LeapYearOverride(
                year = year,
                isLeap = !beforeLeap,
                trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                sourceNote = "Direct attack on official year $year"
            )
            assertThrowsIllegalArgument("direct applyLeapYearOverrides($year)") {
                engine.applyLeapYearOverrides(listOf(attack))
            }
            assertEquals("Official year $year leap status must never change", beforeLeap, engine.isLeapYear(year))
            assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, engine.getTrustLevel(year))
        }

        // Exhaustive verification across every single official verified year 1350..1405
        for (year in JalaliCalendarEngine.VERIFIED_START_YEAR..JalaliCalendarEngine.VERIFIED_END_YEAR) {
            assertFalse(
                "Official year $year must never be reported eligible for override",
                JalaliCalendarEngine.isYearEligibleForOverride(year)
            )
            val attack = LeapYearOverride(
                year = year,
                isLeap = !engine.isLeapYear(year),
                trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                sourceNote = "Exhaustive official check $year"
            )
            assertThrowsIllegalArgument("exhaustive applyLeapYearOverrides($year)") {
                engine.applyLeapYearOverrides(listOf(attack))
            }
        }
    }

    @Test
    fun directOverride_withSpoofedOfficialVerifiedOrNonOverrideTrustLevel_isRejectedByEngine() {
        val forbiddenTrustLevels = listOf(
            CalendarTrustLevel.OFFICIAL_VERIFIED,
            CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED,
            CalendarTrustLevel.ALGORITHMIC_UNVERIFIED
        )

        for (forbiddenTrust in forbiddenTrustLevels) {
            val spoof = LeapYearOverride(
                year = 1407,
                isLeap = true,
                trustLevel = forbiddenTrust,
                sourceNote = "Spoofed trust level $forbiddenTrust"
            )
            assertThrowsIllegalArgument("applyLeapYearOverrides with trustLevel=$forbiddenTrust") {
                engine.applyLeapYearOverrides(listOf(spoof))
            }
            assertThrowsIllegalArgument("constructor with trustLevel=$forbiddenTrust") {
                JalaliCalendarEngine(initialOverrides = listOf(spoof))
            }
        }

        assertFalse(engine.isLeapYear(1407))
        assertEquals(CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED, engine.getTrustLevel(1407))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
    }

    @Test
    fun directOverride_outsidePredictedAndSupportedRange_isRejectedByEngine() {
        // Outside LeapYearOverride supported bounds (1200..1600)
        for (outOfSupportedBounds in listOf(1199, 1601, 0, -100, 9999)) {
            assertThrowsIllegalArgument("LeapYearOverride($outOfSupportedBounds)") {
                LeapYearOverride(year = outOfSupportedBounds, isLeap = true)
            }
        }

        // Structurally within 1200..1600, but outside permitted predicted override range (1406..1450)
        for (ineligibleYear in listOf(1200, 1349, 1350, 1405, 1451, 1500, 1600)) {
            assertFalse(JalaliCalendarEngine.isYearEligibleForOverride(ineligibleYear))
            val override = LeapYearOverride(
                year = ineligibleYear,
                isLeap = true,
                trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                sourceNote = "Out-of-predicted-range override for $ineligibleYear"
            )
            assertThrowsIllegalArgument("applyLeapYearOverrides($ineligibleYear)") {
                engine.applyLeapYearOverrides(listOf(override))
            }
            assertThrowsIllegalArgument("constructor($ineligibleYear)") {
                JalaliCalendarEngine(initialOverrides = listOf(override))
            }
        }
    }

    @Test
    fun constructor_rejectsUnauthorizedOrSpoofedInitialOverrides_andAcceptsValidPredictedOverride() {
        // Official verified year in constructor
        assertThrowsIllegalArgument("constructor(1403)") {
            JalaliCalendarEngine(
                initialOverrides = listOf(
                    LeapYearOverride(year = 1403, isLeap = false, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                )
            )
        }
        assertThrowsIllegalArgument("constructor(1404)") {
            JalaliCalendarEngine(
                initialOverrides = listOf(
                    LeapYearOverride(year = 1404, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                )
            )
        }
        assertThrowsIllegalArgument("constructor(1405)") {
            JalaliCalendarEngine(
                initialOverrides = listOf(
                    LeapYearOverride(year = 1405, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                )
            )
        }
        // Spoofed trust level in constructor
        assertThrowsIllegalArgument("constructor(OFFICIAL_VERIFIED)") {
            JalaliCalendarEngine(
                initialOverrides = listOf(
                    LeapYearOverride(year = 1407, isLeap = true, trustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED)
                )
            )
        }
        // Duplicate year in constructor
        assertThrowsIllegalArgument("constructor(duplicate 1407)") {
            JalaliCalendarEngine(
                initialOverrides = listOf(
                    LeapYearOverride(year = 1407, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED),
                    LeapYearOverride(year = 1407, isLeap = false, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                )
            )
        }

        // Legitimate predicted-year override in constructor succeeds cleanly
        val validEngine = JalaliCalendarEngine(
            initialOverrides = listOf(
                LeapYearOverride(
                    year = 1406,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Boundary predicted start year 1406"
                ),
                LeapYearOverride(
                    year = 1450,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Boundary predicted end year 1450"
                )
            )
        )
        assertTrue(validEngine.isLeapYear(1406))
        assertEquals(CalendarTrustLevel.OVERRIDE_APPLIED, validEngine.getTrustLevel(1406))
        assertTrue(validEngine.isLeapYear(1450))
        assertEquals(CalendarTrustLevel.OVERRIDE_APPLIED, validEngine.getTrustLevel(1450))
        assertEquals(2_460_390L, validEngine.jalaliToJdn(JalaliDate(1403, 1, 1)))
    }

    @Test
    fun failedOverrideUpdate_preservesPreviousCalendarTableAndProvenanceIntact() {
        val validSha = "b".repeat(64)
        val valid1407 = LeapYearOverride(
            year = 1407,
            isLeap = true,
            trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
            sourceNote = "Valid active override on 1407"
        )
        engine.applyLeapYearOverrides(
            overrides = listOf(valid1407),
            tableVersion = "1.5.1-active",
            officialSourceDocumentVersion = "DOC-1407",
            officialSourceDocumentSha256 = validSha
        )

        val snapshot1408Before = engine.jalaliToGregorian(JalaliDate(1408, 1, 1))
        val provenanceBefore = engine.getProvenance()
        assertTrue(engine.isLeapYear(1407))
        assertEquals(GregorianDate(2029, 3, 21), snapshot1408Before)

        // Attempt mixed batch containing one valid predicted override and one illegal official year 1404
        assertThrowsIllegalArgument("mixed batch with 1404") {
            engine.applyLeapYearOverrides(
                overrides = listOf(
                    LeapYearOverride(year = 1409, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED),
                    LeapYearOverride(year = 1404, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                ),
                tableVersion = "1.5.2-malicious"
            )
        }

        // Attempt spoofed trust level
        assertThrowsIllegalArgument("spoofed trust level") {
            engine.applyLeapYearOverrides(
                overrides = listOf(
                    LeapYearOverride(year = 1409, isLeap = true, trustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED)
                ),
                tableVersion = "1.5.3-spoof"
            )
        }

        // Attempt duplicate years
        assertThrowsIllegalArgument("duplicate override year") {
            engine.applyLeapYearOverrides(
                overrides = listOf(
                    LeapYearOverride(year = 1409, isLeap = true, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED),
                    LeapYearOverride(year = 1409, isLeap = false, trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED)
                )
            )
        }

        // Verify previous valid state, Nowruz table, and provenance are completely untouched
        assertTrue(engine.isLeapYear(1407))
        assertFalse(engine.isLeapYear(1409))
        assertEquals(CalendarTrustLevel.OVERRIDE_APPLIED, engine.getTrustLevel(1407))
        assertEquals(snapshot1408Before, engine.jalaliToGregorian(JalaliDate(1408, 1, 1)))
        assertEquals(provenanceBefore, engine.getProvenance())
    }

    @Test
    fun clearLeapYearOverrides_neverCorruptsBaseOfficialTableOrAnchor() {
        val officialBaselineLeap = (1350..1405).associateWith { engine.isLeapYear(it) }
        val officialBaselineNowruz = (1350..1405).associateWith { engine.jalaliToJdn(JalaliDate(it, 1, 1)) }

        engine.applyLeapYearOverrides(
            overrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Temporary predicted override"
                )
            ),
            tableVersion = "1.5.1-temp"
        )
        assertTrue(engine.isLeapYear(1407))

        engine.clearLeapYearOverrides()

        assertFalse(engine.isLeapYear(1407))
        assertEquals(CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED, engine.getTrustLevel(1407))
        assertEquals(2_460_390L, engine.jalaliToJdn(JalaliDate(1403, 1, 1)))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
        assertEquals(JalaliCalendarEngine.DEFAULT_TABLE_VERSION, engine.getProvenance().tableVersion)

        for (year in 1350..1405) {
            assertEquals("Official leap status for $year must be preserved", officialBaselineLeap[year], engine.isLeapYear(year))
            assertEquals("Official Nowruz JDN for $year must be preserved", officialBaselineNowruz[year], engine.jalaliToJdn(JalaliDate(year, 1, 1)))
            assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, engine.getTrustLevel(year))
        }
    }

    private fun assertThrowsIllegalArgument(context: String, block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException for $context, but succeeded")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
