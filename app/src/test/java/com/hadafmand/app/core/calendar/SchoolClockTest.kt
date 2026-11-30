package com.hadafmand.app.core.calendar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure JVM unit tests for [SchoolClock], verifying Asia/Tehran default behavior,
 * complete independence from JVM default [TimeZone], exact Tehran midnight crossings,
 * reverse conversions, day ranges, academic year boundaries, and strict timezone validation.
 */
class SchoolClockTest {

    private lateinit var originalDefaultTimeZone: TimeZone
    private lateinit var engine: JalaliCalendarEngine
    private lateinit var clock: SchoolClock

    @Before
    fun setUp() {
        originalDefaultTimeZone = TimeZone.getDefault()
        engine = JalaliCalendarEngine()
        clock = SchoolClock(calendarEngine = engine)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalDefaultTimeZone)
    }

    @Test
    fun defaultTimeZone_isAsiaTehran_andClockStateMatchesInjectedClock() {
        val fixedNowUtc = utcMillis(2025, 3, 20, 20, 15, 0)
        val deterministicClock = SchoolClock(
            calendarEngine = engine,
            nowUtcMillisProvider = { fixedNowUtc }
        )

        assertEquals("Asia/Tehran", SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID)
        assertEquals("Asia/Tehran", deterministicClock.currentTimeZoneId())
        assertEquals(fixedNowUtc, deterministicClock.currentEpochUtcMillis())

        val state = deterministicClock.getClockState()
        assertEquals("Asia/Tehran", state.schoolTimeZoneId)
        assertEquals("Asia/Tehran", state.defaultTimeZoneId)
        assertEquals(fixedNowUtc, state.currentEpochUtcMillis)
        assertEquals(210, state.currentUtcOffsetMinutes)
        assertEquals(engine.getProvenance(), state.calendarProvenance)
    }

    @Test
    fun tehranMidnightCrossing_beforeMidnight_2025_03_20_2015Z_resolvesTo1403Esfand30_2345_Thursday() {
        val beforeMidnightUtc = utcMillis(2025, 3, 20, 20, 15, 0)

        val resolved = clock.toSchoolDateTime(beforeMidnightUtc)

        assertEquals(beforeMidnightUtc, resolved.epochUtcMillis)
        assertEquals("Asia/Tehran", resolved.schoolTimeZoneId)
        assertEquals(JalaliDate(1403, 12, 30), resolved.jalaliDate)
        assertEquals(14031230, resolved.jalaliDateInt)
        assertEquals(GregorianDate(2025, 3, 20), resolved.gregorianDate)
        assertEquals(IranWeekday.THURSDAY, resolved.weekday)
        assertEquals(23, resolved.hour)
        assertEquals(45, resolved.minute)
        assertEquals(0, resolved.second)
        assertEquals(1_425, resolved.minuteOfDay)
        assertEquals(210, resolved.utcOffsetMinutes)
        assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, resolved.dateTrustLevel)
    }

    @Test
    fun tehranMidnightCrossing_afterMidnight_2025_03_20_2100Z_resolvesTo1404Farvardin01_0030_Friday() {
        val afterMidnightUtc = utcMillis(2025, 3, 20, 21, 0, 0)

        val resolved = clock.toSchoolDateTime(afterMidnightUtc)

        assertEquals(afterMidnightUtc, resolved.epochUtcMillis)
        assertEquals("Asia/Tehran", resolved.schoolTimeZoneId)
        assertEquals(JalaliDate(1404, 1, 1), resolved.jalaliDate)
        assertEquals(14040101, resolved.jalaliDateInt)
        assertEquals(GregorianDate(2025, 3, 21), resolved.gregorianDate)
        assertEquals(IranWeekday.FRIDAY, resolved.weekday)
        assertEquals(0, resolved.hour)
        assertEquals(30, resolved.minute)
        assertEquals(0, resolved.second)
        assertEquals(30, resolved.minuteOfDay)
        assertEquals(210, resolved.utcOffsetMinutes)
        assertEquals(CalendarTrustLevel.OFFICIAL_VERIFIED, resolved.dateTrustLevel)
    }

    @Test
    fun schoolClock_isIndependentOfJvmDefaultTimeZone_acrossTehranUtcAndLosAngeles() {
        val beforeMidnightUtc = utcMillis(2025, 3, 20, 20, 15, 0)
        val afterMidnightUtc = utcMillis(2025, 3, 20, 21, 0, 0)
        val fixedClock = SchoolClock(
            calendarEngine = engine,
            nowUtcMillisProvider = { afterMidnightUtc }
        )

        // Baseline captured under Asia/Tehran JVM default
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tehran"))
        val baselineBefore = fixedClock.toSchoolDateTime(beforeMidnightUtc)
        val baselineAfter = fixedClock.toSchoolDateTime(afterMidnightUtc)
        val baselineNow = fixedClock.now()
        val baselineTodayDate = fixedClock.todayJalaliDate()
        val baselineTodayInt = fixedClock.todayJalaliDateInt()
        val baselineReverse = fixedClock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 30, second = 0)
        val baselineDayRange = fixedClock.schoolDayRangeUtcMillis(JalaliDate(1404, 1, 1))

        val testJvmTimeZones = listOf("UTC", "America/Los_Angeles")
        for (jvmZoneId in testJvmTimeZones) {
            TimeZone.setDefault(TimeZone.getTimeZone(jvmZoneId))
            assertEquals("JVM default must be switched to $jvmZoneId", jvmZoneId, TimeZone.getDefault().id)

            assertEquals(
                "toSchoolDateTime(beforeMidnight) drifted under JVM TZ $jvmZoneId",
                baselineBefore,
                fixedClock.toSchoolDateTime(beforeMidnightUtc)
            )
            assertEquals(
                "toSchoolDateTime(afterMidnight) drifted under JVM TZ $jvmZoneId",
                baselineAfter,
                fixedClock.toSchoolDateTime(afterMidnightUtc)
            )
            assertEquals(
                "now() drifted under JVM TZ $jvmZoneId",
                baselineNow,
                fixedClock.now()
            )
            assertEquals(
                "todayJalaliDate() drifted under JVM TZ $jvmZoneId",
                baselineTodayDate,
                fixedClock.todayJalaliDate()
            )
            assertEquals(
                "todayJalaliDateInt() drifted under JVM TZ $jvmZoneId",
                baselineTodayInt,
                fixedClock.todayJalaliDateInt()
            )
            assertEquals(
                "toEpochUtcMillis() drifted under JVM TZ $jvmZoneId",
                baselineReverse,
                fixedClock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 30, second = 0)
            )
            assertEquals(
                "schoolDayRangeUtcMillis() drifted under JVM TZ $jvmZoneId",
                baselineDayRange,
                fixedClock.schoolDayRangeUtcMillis(JalaliDate(1404, 1, 1))
            )
        }
    }

    @Test
    fun reverseConversion_toEpochUtcMillis_matchesExactUtcAndValidatesArguments() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))

        val expectedBefore = utcMillis(2025, 3, 20, 20, 15, 0)
        val expectedAfter = utcMillis(2025, 3, 20, 21, 0, 0)

        assertEquals(
            expectedBefore,
            clock.toEpochUtcMillis(JalaliDate(1403, 12, 30), minuteOfDay = 23 * 60 + 45, second = 0)
        )
        assertEquals(
            expectedAfter,
            clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 30, second = 0)
        )

        // Boundary validation
        assertThrowsIllegalArgument("minuteOfDay = -1") {
            clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = -1)
        }
        assertThrowsIllegalArgument("minuteOfDay = 1440") {
            clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 1_440)
        }
        assertThrowsIllegalArgument("second = -1") {
            clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 0, second = -1)
        }
        assertThrowsIllegalArgument("second = 60") {
            clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), minuteOfDay = 0, second = 60)
        }
        assertThrowsIllegalArgument("invalid JalaliDate 1404/12/30") {
            clock.toEpochUtcMillis(JalaliDate(1404, 12, 30), minuteOfDay = 0)
        }
    }

    @Test
    fun schoolDayRange_acrossNowruzTransition_isExactAndContiguous() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

        val esfand30 = JalaliDate(1403, 12, 30)
        val farvardin1 = JalaliDate(1404, 1, 1)

        val expectedEsfand30Start = utcMillis(2025, 3, 19, 20, 30, 0)
        val expectedFarvardin1Start = utcMillis(2025, 3, 20, 20, 30, 0)

        val esfand30Range = clock.schoolDayRangeUtcMillis(esfand30)
        val farvardin1Start = clock.startOfSchoolDayUtcMillis(farvardin1)

        assertEquals(expectedEsfand30Start, esfand30Range.first)
        assertEquals(expectedFarvardin1Start - 1L, esfand30Range.last)
        assertEquals(expectedFarvardin1Start, farvardin1Start)
        assertEquals(
            "Tehran non-DST school day duration must be exactly 24 hours",
            86_400_000L,
            esfand30Range.last - esfand30Range.first + 1L
        )
        assertEquals(esfand30, clock.toSchoolDateTime(esfand30Range.first).jalaliDate)
        assertEquals(esfand30, clock.toSchoolDateTime(esfand30Range.last).jalaliDate)
        assertEquals(farvardin1, clock.toSchoolDateTime(farvardin1Start).jalaliDate)
    }

    @Test
    fun invalidTimeZoneIds_areStrictlyRejectedWithoutSilentGmtFallback() {
        val invalidIds = listOf("Invalid/Zone", "", "   ", "Mars/Olympus")

        for (invalidId in invalidIds) {
            assertFalse("isValidTimeZoneId must be false for '$invalidId'", SchoolClock.isValidTimeZoneId(invalidId))
            assertThrowsIllegalArgument("validateTimeZoneId('$invalidId')") {
                SchoolClock.validateTimeZoneId(invalidId)
            }
            assertThrowsIllegalArgument("SchoolClock constructor('$invalidId')") {
                SchoolClock(calendarEngine = engine, initialTimeZoneId = invalidId)
            }
            assertThrowsIllegalArgument("setSchoolTimeZoneId('$invalidId')") {
                clock.setSchoolTimeZoneId(invalidId)
            }
            assertThrowsIllegalArgument("toSchoolDateTime(timeZoneId='$invalidId')") {
                clock.toSchoolDateTime(utcMillis(2025, 3, 20, 20, 15, 0), timeZoneId = invalidId)
            }
            assertThrowsIllegalArgument("toEpochUtcMillis(timeZoneId='$invalidId')") {
                clock.toEpochUtcMillis(JalaliDate(1404, 1, 1), timeZoneId = invalidId)
            }
        }

        // Active timezone must remain untouched after failed updates
        assertEquals("Asia/Tehran", clock.currentTimeZoneId())
    }

    @Test
    fun setSchoolTimeZoneId_andResetToDefaultTimeZone_updateResolutionDeterministically() {
        val timestampUtc = utcMillis(2025, 3, 20, 21, 0, 0)

        clock.setSchoolTimeZoneId("UTC")
        assertEquals("UTC", clock.currentTimeZoneId())
        val inUtc = clock.toSchoolDateTime(timestampUtc)
        assertEquals(JalaliDate(1403, 12, 30), inUtc.jalaliDate)
        assertEquals(21, inUtc.hour)
        assertEquals(0, inUtc.minute)
        assertEquals(0, inUtc.utcOffsetMinutes)

        clock.resetToDefaultTimeZone()
        assertEquals("Asia/Tehran", clock.currentTimeZoneId())
        val inTehran = clock.toSchoolDateTime(timestampUtc)
        assertEquals(JalaliDate(1404, 1, 1), inTehran.jalaliDate)
        assertEquals(0, inTehran.hour)
        assertEquals(30, inTehran.minute)
        assertEquals(210, inTehran.utcOffsetMinutes)
    }

    @Test
    fun resolveAcademicYearStart_followsMehrFirstRule_andValidatesDate() {
        assertEquals(1403, clock.resolveAcademicYearStart(JalaliDate(1404, 1, 1)))
        assertEquals(1403, clock.resolveAcademicYearStart(JalaliDate(1404, 6, 31)))
        assertEquals(1404, clock.resolveAcademicYearStart(JalaliDate(1404, 7, 1)))
        assertEquals(1404, clock.resolveAcademicYearStart(JalaliDate(1404, 12, 29)))
        assertEquals(1404, clock.resolveAcademicYearStart(JalaliDate(1405, 1, 1)))

        assertThrowsIllegalArgument("resolveAcademicYearStart(1404/12/30)") {
            clock.resolveAcademicYearStart(JalaliDate(1404, 12, 30))
        }
    }

    private fun utcMillis(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): Long {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            clear()
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }
        return calendar.timeInMillis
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
