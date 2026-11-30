package com.hadafmand.app.core.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Pure JVM unit tests for [JalaliCalendarEngine], [JalaliDate], [GregorianDate],
 * [JalaliDateIntValidator], and [CalendarTrustLevel] compliant with Hadafmand Technical Plan v1.5.
 */
class JalaliCalendarEngineTest {

    private lateinit var engine: JalaliCalendarEngine

    private data class BoundaryVector(
        val jalali: JalaliDate,
        val gregorian: GregorianDate,
        val expectedWeekday: IranWeekday,
        val expectedLeapYear: Boolean,
        val expectedEsfandDays: Int,
        val expectedTrustLevel: CalendarTrustLevel
    )

    @Before
    fun setUp() {
        engine = JalaliCalendarEngine()
    }

    @Test
    fun anchorDate_1403Farvardin01_matches2024March20_andJdn2460390() {
        val anchorJalali = JalaliDate(1403, 1, 1)
        val anchorGregorian = GregorianDate(2024, 3, 20)

        assertEquals(
            "Anchor Jalali 1403/01/01 must map to JDN 2460390",
            2_460_390L,
            engine.jalaliToJdn(anchorJalali)
        )
        assertEquals(
            "Anchor Gregorian 2024-03-20 must map to JDN 2460390",
            2_460_390L,
            engine.gregorianToJdn(anchorGregorian)
        )
        assertEquals(anchorJalali, engine.jdnToJalali(2_460_390L))
        assertEquals(anchorGregorian, engine.jdnToGregorian(2_460_390L))
        assertEquals(anchorGregorian, engine.jalaliToGregorian(anchorJalali))
        assertEquals(anchorJalali, engine.gregorianToJalali(anchorGregorian))
        assertEquals(IranWeekday.WEDNESDAY, engine.weekdayOf(anchorJalali))
        assertEquals(IranWeekday.WEDNESDAY, engine.weekdayOfJdn(2_460_390L))
        assertTrue("1403 must be an official leap year", engine.isLeapYear(1403))
        assertEquals(366, engine.daysInYear(1403))
        assertEquals(30, engine.daysInMonth(1403, 12))
        assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, engine.getTrustLevel(1403))
    }

    @Test
    fun v15BoundaryVectors_all15Dates_matchBidirectionalConversionWeekdayEsfandAndTrustLevel() {
        val vectors = listOf(
            BoundaryVector(
                jalali = JalaliDate(1375, 12, 30),
                gregorian = GregorianDate(1997, 3, 20),
                expectedWeekday = IranWeekday.THURSDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1403, 12, 29),
                gregorian = GregorianDate(2025, 3, 19),
                expectedWeekday = IranWeekday.WEDNESDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1403, 12, 30),
                gregorian = GregorianDate(2025, 3, 20),
                expectedWeekday = IranWeekday.THURSDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1404, 1, 1),
                gregorian = GregorianDate(2025, 3, 21),
                expectedWeekday = IranWeekday.FRIDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1404, 12, 29),
                gregorian = GregorianDate(2026, 3, 20),
                expectedWeekday = IranWeekday.FRIDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1405, 1, 1),
                gregorian = GregorianDate(2026, 3, 21),
                expectedWeekday = IranWeekday.SATURDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1405, 12, 29),
                gregorian = GregorianDate(2027, 3, 20),
                expectedWeekday = IranWeekday.SATURDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.OFFICIAL_VERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1406, 1, 1),
                gregorian = GregorianDate(2027, 3, 21),
                expectedWeekday = IranWeekday.SUNDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1406, 12, 29),
                gregorian = GregorianDate(2028, 3, 19),
                expectedWeekday = IranWeekday.SUNDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1407, 1, 1),
                gregorian = GregorianDate(2028, 3, 20),
                expectedWeekday = IranWeekday.MONDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1407, 12, 29),
                gregorian = GregorianDate(2029, 3, 19),
                expectedWeekday = IranWeekday.MONDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1408, 1, 1),
                gregorian = GregorianDate(2029, 3, 20),
                expectedWeekday = IranWeekday.TUESDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1408, 12, 29),
                gregorian = GregorianDate(2030, 3, 19),
                expectedWeekday = IranWeekday.TUESDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1408, 12, 30),
                gregorian = GregorianDate(2030, 3, 20),
                expectedWeekday = IranWeekday.WEDNESDAY,
                expectedLeapYear = true,
                expectedEsfandDays = 30,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            ),
            BoundaryVector(
                jalali = JalaliDate(1409, 1, 1),
                gregorian = GregorianDate(2030, 3, 21),
                expectedWeekday = IranWeekday.THURSDAY,
                expectedLeapYear = false,
                expectedEsfandDays = 29,
                expectedTrustLevel = CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED
            )
        )

        assertEquals("Expected exact 15 v1.5 boundary vectors", 15, vectors.size)

        for (v in vectors) {
            val label = "${v.jalali.toSlashString()} <-> ${v.gregorian.toIsoString()}"
            val jdnFromJalali = engine.jalaliToJdn(v.jalali)
            val jdnFromGregorian = engine.gregorianToJdn(v.gregorian)

            assertEquals("JDN mismatch for $label", jdnFromGregorian, jdnFromJalali)
            assertEquals("jdnToJalali mismatch for $label", v.jalali, engine.jdnToJalali(jdnFromJalali))
            assertEquals("jdnToGregorian mismatch for $label", v.gregorian, engine.jdnToGregorian(jdnFromJalali))
            assertEquals("jalaliToGregorian mismatch for $label", v.gregorian, engine.jalaliToGregorian(v.jalali))
            assertEquals("gregorianToJalali mismatch for $label", v.jalali, engine.gregorianToJalali(v.gregorian))
            assertEquals("IranWeekday mismatch for $label", v.expectedWeekday, engine.weekdayOf(v.jalali))
            assertEquals("weekdayOfJdn mismatch for $label", v.expectedWeekday, engine.weekdayOfJdn(jdnFromJalali))
            assertEquals("isLeapYear mismatch for $label", v.expectedLeapYear, engine.isLeapYear(v.jalali.year))
            assertEquals("Esfand days mismatch for $label", v.expectedEsfandDays, engine.daysInMonth(v.jalali.year, 12))
            assertEquals("TrustLevel mismatch for $label", v.expectedTrustLevel, engine.getTrustLevel(v.jalali.year))

            val resolvedByDate = engine.resolveDate(v.jalali)
            val resolvedByJdn = engine.resolveJdn(jdnFromJalali)
            assertEquals("resolveDate and resolveJdn must match atomically for $label", resolvedByDate, resolvedByJdn)
            assertEquals("Resolved jalaliDateInt mismatch for $label", v.jalali.toInt(), resolvedByDate.jalaliDateInt)
            assertEquals("Resolved gregorian mismatch for $label", v.gregorian, resolvedByDate.gregorianDate)
            assertEquals("Resolved weekday mismatch for $label", v.expectedWeekday, resolvedByDate.weekday)
            assertEquals("Resolved isLeapYear mismatch for $label", v.expectedLeapYear, resolvedByDate.isLeapYear)
            assertEquals("Resolved trustLevel mismatch for $label", v.expectedTrustLevel, resolvedByDate.trustLevel)
        }
    }

    @Test
    fun fiveYearLeapGaps_1370To1375_and1403To1408_matchIranianAstronomicalCalendar() {
        assertTrue(engine.isLeapYear(1370))
        assertFalse(engine.isLeapYear(1371))
        assertFalse(engine.isLeapYear(1372))
        assertFalse(engine.isLeapYear(1373))
        assertFalse(engine.isLeapYear(1374))
        assertTrue(engine.isLeapYear(1375))

        assertTrue(engine.isLeapYear(1403))
        assertFalse(engine.isLeapYear(1404))
        assertFalse(engine.isLeapYear(1405))
        assertFalse(engine.isLeapYear(1406))
        assertFalse(engine.isLeapYear(1407))
        assertTrue(engine.isLeapYear(1408))
    }

    @Test
    fun continuousRoundTrip_1350To1450_verifiesBijectionContinuityWeekdaysAndDateIntOrdering() {
        var expectedJdn = engine.jalaliToJdn(JalaliDate(1350, 1, 1))
        var prevDate: JalaliDate? = null
        var prevDateInt = Int.MIN_VALUE
        var prevWeekdayIndex = -1
        var totalDaysVisited = 0

        for (year in 1350..1450) {
            val expectedDaysInYear = if (engine.isLeapYear(year)) 366 else 365
            assertEquals("daysInYear mismatch for $year", expectedDaysInYear, engine.daysInYear(year))
            var daysVisitedInYear = 0

            for (month in 1..12) {
                val monthDays = engine.daysInMonth(year, month)
                val expectedMonthDays = when (month) {
                    in 1..6 -> 31
                    in 7..11 -> 30
                    else -> if (engine.isLeapYear(year)) 30 else 29
                }
                assertEquals("daysInMonth mismatch for $year/$month", expectedMonthDays, monthDays)

                for (day in 1..monthDays) {
                    val date = engine.createValidatedDate(year, month, day)
                    val jdn = engine.jalaliToJdn(date)
                    assertEquals(
                        "JDN continuity broken at ${date.toSlashString()}",
                        expectedJdn,
                        jdn
                    )

                    val roundTripJalali = engine.jdnToJalali(jdn)
                    assertEquals(
                        "jdnToJalali round-trip failed for ${date.toSlashString()}",
                        date,
                        roundTripJalali
                    )
                    assertEquals(
                        "jalaliToJdn(jdnToJalali(jdn)) bijection failed at JDN $jdn",
                        jdn,
                        engine.jalaliToJdn(roundTripJalali)
                    )

                    val gregorian = engine.jdnToGregorian(jdn)
                    assertEquals(
                        "gregorianToJdn(jdnToGregorian(jdn)) bijection failed at JDN $jdn",
                        jdn,
                        engine.gregorianToJdn(gregorian)
                    )
                    assertEquals(
                        "gregorianToJalali(jalaliToGregorian(date)) failed at ${date.toSlashString()}",
                        date,
                        engine.gregorianToJalali(gregorian)
                    )

                    val weekday = engine.weekdayOfJdn(jdn)
                    if (prevWeekdayIndex >= 0) {
                        val expectedWeekdayIndex = (prevWeekdayIndex + 1) % 7
                        assertEquals(
                            "Weekday continuity broken at ${date.toSlashString()}",
                            expectedWeekdayIndex,
                            weekday.indexFromSaturday
                        )
                    }
                    prevWeekdayIndex = weekday.indexFromSaturday

                    val dateInt = date.toInt()
                    assertTrue(
                        "JalaliDateInt must be strictly ascending: prev=$prevDateInt, current=$dateInt",
                        dateInt > prevDateInt
                    )
                    assertEquals(
                        "parseJalaliDateInt round-trip failed for $dateInt",
                        date,
                        engine.parseJalaliDateInt(dateInt)
                    )
                    prevDateInt = dateInt

                    if (prevDate != null) {
                        assertEquals(
                            "plusDays(+1) continuity failed from ${prevDate.toSlashString()} to ${date.toSlashString()}",
                            date,
                            engine.plusDays(prevDate, 1)
                        )
                    }
                    prevDate = date
                    expectedJdn += 1L
                    daysVisitedInYear += 1
                    totalDaysVisited += 1
                }
            }

            assertEquals("Year $year total day count mismatch", expectedDaysInYear, daysVisitedInYear)
        }

        val expectedTotalDays = (1350..1450).sumOf { if (engine.isLeapYear(it)) 366 else 365 }
        assertTrue("Continuous traversal must cover more than 36,500 days", totalDaysVisited > 36_500)
        assertEquals(36_890, totalDaysVisited)
        assertEquals(expectedTotalDays, totalDaysVisited)
        assertEquals(JalaliDate(1450, 12, 29), prevDate)
        assertEquals(
            totalDaysVisited - 1,
            engine.daysBetween(JalaliDate(1350, 1, 1), JalaliDate(1450, 12, 29))
        )
    }

    @Test
    fun invalidDates_esfand30InNonLeapYears_andInvalidMonthsOrDays_areRejectedWithIllegalArgumentException() {
        // Non-leap Esfand 30 cases (structurally constructible as JalaliDate, rejected by engine)
        val nonLeapEsfand30Cases = listOf(
            Triple(1404, 12, 30),
            Triple(1407, 12, 30)
        )
        for ((year, month, day) in nonLeapEsfand30Cases) {
            val date = JalaliDate(year, month, day)
            assertFalse("$year/$month/$day must not be valid", engine.isValidDate(year, month, day))
            assertFalse(
                "dateInt ${date.toInt()} must fail JalaliDateIntValidator.isValid",
                JalaliDateIntValidator.isValid(date.toInt(), engine)
            )
            assertThrowsIllegalArgument("createValidatedDate($year,$month,$day)") {
                engine.createValidatedDate(year, month, day)
            }
            assertThrowsIllegalArgument("validateDate($year/$month/$day)") {
                engine.validateDate(date)
            }
            assertThrowsIllegalArgument("jalaliToJdn($year/$month/$day)") {
                engine.jalaliToJdn(date)
            }
            assertThrowsIllegalArgument("resolveDate($year/$month/$day)") {
                engine.resolveDate(date)
            }
            assertThrowsIllegalArgument("parseJalaliDateInt(${date.toInt()})") {
                engine.parseJalaliDateInt(date.toInt())
            }
        }

        // Structurally invalid Jalali dates (rejected by both JalaliDate constructor and engine)
        val structurallyInvalidCases = listOf(
            Triple(1404, 7, 31),  // Mehr has 30 days
            Triple(1404, 0, 1),   // Month 0 invalid
            Triple(1404, 13, 1)   // Month 13 invalid
        )
        for ((year, month, day) in structurallyInvalidCases) {
            assertFalse("$year/$month/$day must not be valid", engine.isValidDate(year, month, day))
            assertThrowsIllegalArgument("JalaliDate($year,$month,$day)") {
                JalaliDate(year, month, day)
            }
            assertThrowsIllegalArgument("createValidatedDate($year,$month,$day)") {
                engine.createValidatedDate(year, month, day)
            }
            val rawDateInt = year * 10_000 + month * 100 + day
            assertFalse("dateInt $rawDateInt must be invalid", JalaliDateIntValidator.isValid(rawDateInt, engine))
            assertThrowsIllegalArgument("parseJalaliDateInt($rawDateInt)") {
                engine.parseJalaliDateInt(rawDateInt)
            }
        }

        // Invalid canonical YYYYMMDD integer (day 32 in Ordibehesht)
        assertFalse("14040232 must fail isValid", JalaliDateIntValidator.isValid(14040232, engine))
        assertThrowsIllegalArgument("engine.parseJalaliDateInt(14040232)") {
            engine.parseJalaliDateInt(14040232)
        }
        assertThrowsIllegalArgument("JalaliDateIntValidator.parseOrThrow(14040232)") {
            JalaliDateIntValidator.parseOrThrow(14040232, engine)
        }
        assertThrowsIllegalArgument("JalaliDateIntValidator.requireValid(14040232)") {
            JalaliDateIntValidator.requireValid(14040232, engine)
        }

        // Out-of-range years
        assertThrowsIllegalArgument("isLeapYear(1199)") { engine.isLeapYear(1199) }
        assertThrowsIllegalArgument("isLeapYear(1601)") { engine.isLeapYear(1601) }
    }

    @Test
    fun trustLevels_respectExactBoundariesAcrossOfficialPredictedAndAlgorithmicRanges() {
        assertEquals(CalendarTrustLevel.ALGORITHMIC_UNVERIFIED, engine.getTrustLevel(1200))
        assertEquals(CalendarTrustLevel.ALGORITHMIC_UNVERIFIED, engine.getTrustLevel(1349))

        for (year in 1350..1405) {
            assertEquals(
                "Year $year must be OFFICIAL_VERIFIED",
                CalendarTrustLevel.OFFICIAL_VERIFIED,
                engine.getTrustLevel(year)
            )
        }

        for (year in 1406..1450) {
            assertEquals(
                "Year $year must be ASTRONOMICAL_PREDICTION_UNVERIFIED",
                CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED,
                engine.getTrustLevel(year)
            )
        }

        assertEquals(CalendarTrustLevel.ALGORITHMIC_UNVERIFIED, engine.getTrustLevel(1451))
        assertEquals(CalendarTrustLevel.ALGORITHMIC_UNVERIFIED, engine.getTrustLevel(1600))

        val provenance = engine.getProvenance()
        assertEquals(JalaliCalendarEngine.DEFAULT_TABLE_VERSION, provenance.tableVersion)
        assertEquals(JalaliCalendarEngine.SOURCE_AUTHORITY_IGUT, provenance.sourceAuthority)
        assertEquals(1350, provenance.verifiedStartYear)
        assertEquals(1405, provenance.verifiedEndYear)
        assertEquals(1406, provenance.predictedStartYear)
        assertEquals(1450, provenance.predictedEndYear)
        assertEquals(0, provenance.activeOverridesCount)
        assertNull(provenance.officialSourceDocumentVersion)
        assertNull(provenance.officialSourceDocumentSha256)
    }

    @Test
    fun leapYearOverrides_rebuildNowruzTableAtomically_validateSha256_andClearCleanly() {
        val validSha256 = "a".repeat(64)
        val override1407 = LeapYearOverride(
            year = 1407,
            isLeap = true,
            trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
            sourceNote = "Test official override for 1407"
        )

        // Baseline before override
        assertFalse(engine.isLeapYear(1407))
        assertEquals(GregorianDate(2029, 3, 20), engine.jalaliToGregorian(JalaliDate(1408, 1, 1)))
        assertFalse(engine.isValidDate(1407, 12, 30))

        // Invalid SHA-256 must be rejected without mutating active state
        assertThrowsIllegalArgument("invalid SHA-256 short") {
            engine.applyLeapYearOverrides(
                overrides = listOf(override1407),
                officialSourceDocumentSha256 = "not-a-valid-sha256"
            )
        }
        assertFalse("Failed override must not mutate leap state", engine.isLeapYear(1407))
        assertEquals(0, engine.getProvenance().activeOverridesCount)

        // Apply valid override
        engine.applyLeapYearOverrides(
            overrides = listOf(override1407),
            tableVersion = "1.5.1-override-test",
            officialSourceDocumentVersion = "IGUT-1407-TEST",
            officialSourceDocumentSha256 = validSha256
        )

        // Anchor 1403/01/01 stays pinned at JDN 2460390
        assertEquals(2_460_390L, engine.jalaliToJdn(JalaliDate(1403, 1, 1)))
        assertTrue("1407 must become leap after override", engine.isLeapYear(1407))
        assertEquals(30, engine.daysInMonth(1407, 12))
        assertEquals(CalendarTrustLevel.OVERRIDE_APPLIED, engine.getTrustLevel(1407))
        assertTrue("1407/12/30 must be valid after override", engine.isValidDate(1407, 12, 30))
        assertEquals(GregorianDate(2029, 3, 20), engine.jalaliToGregorian(JalaliDate(1407, 12, 30)))
        assertEquals(
            "1408/01/01 must shift forward by 1 day when 1407 becomes leap",
            GregorianDate(2029, 3, 21),
            engine.jalaliToGregorian(JalaliDate(1408, 1, 1))
        )

        // Atomic resolveDate / resolveJdn parity across overridden date
        val resolvedDate = engine.resolveDate(JalaliDate(1407, 12, 30))
        val resolvedJdn = engine.resolveJdn(resolvedDate.jdn)
        assertEquals(resolvedDate, resolvedJdn)
        assertTrue(resolvedDate.isLeapYear)
        assertEquals(CalendarTrustLevel.OVERRIDE_APPLIED, resolvedDate.trustLevel)

        // Provenance updated
        val updatedProvenance = engine.getProvenance()
        assertEquals("1.5.1-override-test", updatedProvenance.tableVersion)
        assertEquals("IGUT-1407-TEST", updatedProvenance.officialSourceDocumentVersion)
        assertEquals(validSha256, updatedProvenance.officialSourceDocumentSha256)
        assertEquals(1, updatedProvenance.activeOverridesCount)

        // Local continuity across 1406..1409 after override
        val startJdn = engine.jalaliToJdn(JalaliDate(1406, 1, 1))
        val endJdn = engine.jalaliToJdn(JalaliDate(1409, 12, 29))
        for (jdn in startJdn..endJdn) {
            val d = engine.jdnToJalali(jdn)
            assertEquals("Round-trip broken after override at JDN $jdn", jdn, engine.jalaliToJdn(d))
        }

        // Clear overrides and confirm full rollback to v1.5 defaults
        engine.clearLeapYearOverrides()
        assertFalse(engine.isLeapYear(1407))
        assertFalse(engine.isValidDate(1407, 12, 30))
        assertEquals(CalendarTrustLevel.ASTRONOMICAL_PREDICTION_UNVERIFIED, engine.getTrustLevel(1407))
        assertEquals(GregorianDate(2029, 3, 20), engine.jalaliToGregorian(JalaliDate(1408, 1, 1)))
        assertEquals(0, engine.getProvenance().activeOverridesCount)
        assertEquals(JalaliCalendarEngine.DEFAULT_TABLE_VERSION, engine.getProvenance().tableVersion)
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
