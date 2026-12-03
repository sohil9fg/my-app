package com.hadafmand.app.schedule

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.domain.schedule.ClassSessionConflictCandidate
import com.hadafmand.app.domain.schedule.ClassSessionConflictCheckResult
import com.hadafmand.app.domain.schedule.ClassSessionConflictChecker
import com.hadafmand.app.domain.schedule.ClassSessionConflictException
import com.hadafmand.app.domain.schedule.ClassSessionConflictKind
import com.hadafmand.app.domain.schedule.ClassSessionScheduleMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3 Sub-phase E — Step 1 verification suite covering:
 * - Strict two-mode [ClassSessionEntity] invariants without changing Schema v1.
 * - Jalali date validation and canonical `weekdayIndex` derivation (including leap 1403/12/30 = Thursday = 5).
 * - Pure-Kotlin [ClassSessionConflictChecker] across all four pairwise modes, half-open boundaries,
 *   past vs today/future specific-date filtering, archived-subject exclusion, and `findAllActiveConflicts`.
 * - Transactional CRUD, `locationOrRoom` normalization, `createdAtUtcMillis` preservation, rollback safety,
 *   real SQLite WAL concurrency under `scheduleWriteMutex` + `withTransaction`, and closed-DB fail-fast behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ClassSessionDataAndConflictTest {

    private lateinit var context: Context
    private lateinit var calendarEngine: JalaliCalendarEngine
    private val dbFilesToCleanup = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        calendarEngine = JalaliCalendarEngine()
    }

    @After
    fun tearDown() {
        for (dbName in dbFilesToCleanup) {
            context.deleteDatabase(dbName)
        }
        dbFilesToCleanup.clear()
    }

    private fun openPersistentWalDb(
        dbName: String = "hadafmand_p3e_s1_${UUID.randomUUID()}.db",
        nowProvider: () -> Long = { 1_760_000_000_000L }
    ): HadafmandDatabase {
        if (dbName !in dbFilesToCleanup) {
            dbFilesToCleanup += dbName
        }
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = nowProvider,
                    generationIdProvider = { "gen-p3e-step1-test" }
                )
            )
            .build()
    }

    private fun createAcademicRepository(
        db: HadafmandDatabase,
        schoolClock: SchoolClock
    ): AcademicRepository = AcademicRepository(
        database = db,
        subjectDao = db.subjectDao(),
        classSessionDao = db.classSessionDao(),
        assignmentDao = db.assignmentDao(),
        examDao = db.examDao(),
        studySessionDao = db.studySessionDao(),
        calendarEngine = calendarEngine,
        schoolClock = schoolClock
    )

    private fun fixedClockAtJalali(
        date: JalaliDate,
        minuteOfDay: Int = 9 * 60,
        timeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID
    ): SchoolClock {
        val tempClock = SchoolClock(calendarEngine = calendarEngine, initialTimeZoneId = timeZoneId)
        val fixedEpoch = tempClock.toEpochUtcMillis(date, minuteOfDay = minuteOfDay, timeZoneId = timeZoneId)
        return SchoolClock(
            calendarEngine = calendarEngine,
            initialTimeZoneId = timeZoneId,
            nowUtcMillisProvider = { fixedEpoch }
        )
    }

    private suspend fun releaseWhenAllReady(
        readyCounter: AtomicInteger,
        participantCount: Int,
        startGate: CompletableDeferred<Unit>
    ) {
        while (readyCounter.get() < participantCount) {
            yield()
        }
        startGate.complete(Unit)
    }

    // region A: Entity Invariants

    @Test
    fun entityInvariants_enforceTwoModesTimeBoundsLocationLength_andAllowAdjacentMinimumOneMinute() = runBlocking {
        // Hybrid recurring + specificDateJalali MUST be rejected
        assertThrowsIllegalArgument {
            ClassSessionEntity(
                subjectId = 1L,
                weekdayIndex = 0,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = true,
                specificDateJalali = 14040810,
                createdAtUtcMillis = 1_000L
            )
        }

        // Non-recurring without specificDateJalali MUST be rejected
        assertThrowsIllegalArgument {
            ClassSessionEntity(
                subjectId = 1L,
                weekdayIndex = 0,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = false,
                specificDateJalali = null,
                createdAtUtcMillis = 1_000L
            )
        }

        // Invalid weekdayIndex and time bounds MUST be rejected
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, -1, 480, 570, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 7, 480, 570, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 0, -1, 570, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 0, 1440, 1440, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 0, 540, 540, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 0, 540, 539, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(1L, 1L, 0, 540, 1441, null, true, null, 1_000L)
        }
        assertThrowsIllegalArgument {
            ClassSessionEntity(
                subjectId = 1L,
                weekdayIndex = 0,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "ک".repeat(ClassSessionEntity.MAX_LOCATION_LENGTH + 1),
                isRecurringWeekly = true,
                specificDateJalali = null,
                createdAtUtcMillis = 1_000L
            )
        }

        // Minimum 1-minute duration and adjacent boundary [480, 481) + [481, 1440) MUST succeed
        val first = ClassSessionEntity(
            subjectId = 1L,
            weekdayIndex = 0,
            startMinuteOfDay = 480,
            endMinuteOfDay = 481,
            locationOrRoom = "ک".repeat(ClassSessionEntity.MAX_LOCATION_LENGTH),
            isRecurringWeekly = true,
            specificDateJalali = null,
            createdAtUtcMillis = 1_000L
        )
        val second = ClassSessionEntity(
            subjectId = 1L,
            weekdayIndex = 0,
            startMinuteOfDay = 481,
            endMinuteOfDay = 1440,
            locationOrRoom = null,
            isRecurringWeekly = true,
            specificDateJalali = null,
            createdAtUtcMillis = 1_000L
        )
        assertEquals(481, first.endMinuteOfDay)
        assertEquals(1440, second.endMinuteOfDay)
        assertFalse(
            ClassSessionConflictChecker.hasTimeOverlap(
                first.startMinuteOfDay,
                first.endMinuteOfDay,
                second.startMinuteOfDay,
                second.endMinuteOfDay
            )
        )
    }

    // endregion

    // region B: Jalali Calendar & Canonical weekdayIndex

    @Test
    fun jalaliCalendarCanonicalization_acceptsLeap14031230AsThursday5_overridesWrongInputWeekday_andRejects14041230() = runBlocking {
        // Verify engine ground truth directly: 1403/12/30 = 2025-03-20 = Thursday (indexFromSaturday = 5)
        val leapDate = calendarEngine.createValidatedDate(1403, 12, 30)
        assertEquals(IranWeekday.THURSDAY, calendarEngine.weekdayOf(leapDate))
        assertEquals(5, calendarEngine.weekdayOf(leapDate).indexFromSaturday)

        val clock = fixedClockAtJalali(JalaliDate(1403, 12, 1))
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        try {
            val repo = createAcademicRepository(db, clock)
            val subject = repo.createSubject(title = "حسابان", colorHex = "#1E88E5")

            // Pass deliberately wrong weekdayIndex = 0 (Saturday) for 1403/12/30 -> MUST canonicalize to 5 (Thursday)
            val created = repo.createClassSession(
                subjectId = subject.id,
                weekdayIndex = 0,
                startMinuteOfDay = 8 * 60,
                endMinuteOfDay = 9 * 60 + 30,
                locationOrRoom = "  کلاس\t ۳۰۱ \u00A0 ",
                isRecurringWeekly = false,
                specificDateJalali = 14031230
            )
            assertEquals(14031230, created.specificDateJalali)
            assertEquals(5, created.weekdayIndex)
            assertEquals("کلاس ۳۰۱", created.locationOrRoom)
            assertEquals(5, repo.getClassSessionById(created.id)?.weekdayIndex)

            // Update with another wrong weekdayIndex = 2 -> MUST still canonicalize to 5 (Thursday)
            val updated = repo.updateClassSession(
                created.copy(
                    weekdayIndex = 2,
                    startMinuteOfDay = 10 * 60,
                    endMinuteOfDay = 11 * 60 + 30
                )
            )
            assertEquals(5, updated.weekdayIndex)
            assertEquals(5, repo.getClassSessionById(created.id)?.weekdayIndex)

            // Non-leap Esfand 30 (1404/12/30) and invalid dates MUST be rejected on create AND update
            for (invalidDate in listOf(14041230, 14040232, 14041301, 14040010)) {
                assertThrowsIllegalArgument {
                    repo.createClassSession(
                        subjectId = subject.id,
                        weekdayIndex = 0,
                        startMinuteOfDay = 12 * 60,
                        endMinuteOfDay = 13 * 60,
                        isRecurringWeekly = false,
                        specificDateJalali = invalidDate
                    )
                }
                assertThrowsIllegalArgument {
                    repo.updateClassSession(
                        updated.copy(
                            isRecurringWeekly = false,
                            specificDateJalali = invalidDate
                        )
                    )
                }
            }
        } finally {
            db.close()
        }
    }

    // endregion

    // region C & D: All Four Conflict Modes & Time Boundaries

    @Test
    fun conflictCheckerAndRepository_enforceAllFourConflictModes_andExactHalfOpenTimeBoundaries() = runBlocking {
        // Choose a fixed reference "today": 1404/08/10
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val todayWeekday = calendarEngine.weekdayOf(today)
        val futureSameWeekday = calendarEngine.plusDays(today, 7)
        val futureSecondSameWeekday = calendarEngine.plusDays(today, 14)
        val futureDifferentWeekday = calendarEngine.plusDays(today, 2)
        val differentWeekday = calendarEngine.weekdayOf(futureDifferentWeekday)
        assertEquals(todayWeekday, calendarEngine.weekdayOf(futureSameWeekday))
        assertFalse(todayWeekday == differentWeekday)

        val clock = fixedClockAtJalali(today)
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        try {
            val repo = createAcademicRepository(db, clock)
            val math = repo.createSubject(title = "ریاضی", colorHex = "#1E88E5")
            val physics = repo.createSubject(title = "فیزیک", colorHex = "#E53935")
            val chemistry = repo.createSubject(title = "شیمی", colorHex = "#43A047")

            // Baseline recurring class: todayWeekday 08:00-09:30 [480, 570)
            val baseRecurring = repo.createClassSession(
                subjectId = math.id,
                weekdayIndex = todayWeekday.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = true
            )

            // Time Boundary 1: Back-to-back [570, 660) (09:30-11:00) MUST BE ALLOWED
            val adjacentRecurring = repo.createClassSession(
                subjectId = physics.id,
                weekdayIndex = todayWeekday.indexFromSaturday,
                startMinuteOfDay = 570,
                endMinuteOfDay = 660,
                isRecurringWeekly = true
            )
            assertEquals(570, adjacentRecurring.startMinuteOfDay)

            // Mode 1 (Recurring vs Recurring):
            // - 1-minute overlap [569, 630) -> BLOCKED
            val oneMinConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 569,
                    endMinuteOfDay = 630,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_RECURRING, oneMinConflict.conflict.conflictKind)
            assertEquals(baseRecurring.id, oneMinConflict.conflict.conflictingSessionId)
            assertEquals(569, oneMinConflict.conflict.overlapStartMinuteOfDay)
            assertEquals(570, oneMinConflict.conflict.overlapEndMinuteOfDay)
            assertEquals(1, oneMinConflict.conflict.overlapDurationMinutes)

            // - Identical interval [480, 570) -> BLOCKED
            val identicalConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_RECURRING, identicalConflict.conflict.conflictKind)
            assertEquals(90, identicalConflict.conflict.overlapDurationMinutes)

            // - Enclosing interval [450, 600) -> BLOCKED
            val enclosingConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 450,
                    endMinuteOfDay = 600,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_RECURRING, enclosingConflict.conflict.conflictKind)

            // - Enclosed interval [500, 540) -> BLOCKED
            val enclosedConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 500,
                    endMinuteOfDay = 540,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_RECURRING, enclosedConflict.conflict.conflictKind)

            // - Same time on a different weekday -> ALLOWED
            val otherDayRecurring = repo.createClassSession(
                subjectId = chemistry.id,
                weekdayIndex = differentWeekday.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = true
            )
            assertEquals(differentWeekday.indexFromSaturday, otherDayRecurring.weekdayIndex)

            // Mode 4 (SpecificDate vs Recurring):
            // - Specific date on same weekday overlapping baseRecurring [480, 570) -> BLOCKED
            val specVsRecConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = 0, // intentionally wrong; canonicalized to todayWeekday
                    startMinuteOfDay = 510,
                    endMinuteOfDay = 600,
                    isRecurringWeekly = false,
                    specificDateJalali = futureSameWeekday.toInt()
                )
            }
            assertEquals(ClassSessionConflictKind.SPECIFIC_DATE_VS_RECURRING, specVsRecConflict.conflict.conflictKind)
            assertEquals(baseRecurring.id, specVsRecConflict.conflict.conflictingSessionId)

            // Mode 2 (SpecificDate vs SpecificDate):
            // - Create future specific-date class at 14:00-15:30 [840, 930)
            val firstSpecific = repo.createClassSession(
                subjectId = math.id,
                weekdayIndex = todayWeekday.indexFromSaturday,
                startMinuteOfDay = 840,
                endMinuteOfDay = 930,
                isRecurringWeekly = false,
                specificDateJalali = futureSameWeekday.toInt()
            )

            // - Overlapping specific-date on the EXACT same date -> BLOCKED
            val specVsSpecConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = physics.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 900,
                    endMinuteOfDay = 990,
                    isRecurringWeekly = false,
                    specificDateJalali = futureSameWeekday.toInt()
                )
            }
            assertEquals(ClassSessionConflictKind.SPECIFIC_DATE_VS_SPECIFIC_DATE, specVsSpecConflict.conflict.conflictKind)
            assertEquals(firstSpecific.id, specVsSpecConflict.conflict.conflictingSessionId)

            // - Same weekday & same time on a DIFFERENT specific date (next week) -> ALLOWED
            val secondSpecificDifferentDate = repo.createClassSession(
                subjectId = physics.id,
                weekdayIndex = todayWeekday.indexFromSaturday,
                startMinuteOfDay = 840,
                endMinuteOfDay = 930,
                isRecurringWeekly = false,
                specificDateJalali = futureSecondSameWeekday.toInt()
            )
            assertEquals(futureSecondSameWeekday.toInt(), secondSpecificDifferentDate.specificDateJalali)

            // Mode 3 (Recurring vs SpecificDate — today/future):
            // - Adding recurring class on todayWeekday overlapping futureSpecific [840, 930) -> BLOCKED
            val recVsSpecConflict = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = chemistry.id,
                    weekdayIndex = todayWeekday.indexFromSaturday,
                    startMinuteOfDay = 870,
                    endMinuteOfDay = 960,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_SPECIFIC_DATE, recVsSpecConflict.conflict.conflictKind)
            assertEquals(firstSpecific.id, recVsSpecConflict.conflict.conflictingSessionId)
        } finally {
            db.close()
        }
    }

    // endregion

    // region E: Past vs Today/Future Specific Dates

    @Test
    fun pastSpecificDateSessions_doNotBlockNewRecurringWeeklyClasses_whileTodayAndFutureDo() = runBlocking {
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val weekday = calendarEngine.weekdayOf(today)
        val pastSameWeekday = calendarEngine.plusDays(today, -7)
        val futureSameWeekday = calendarEngine.plusDays(today, 7)

        val clock = fixedClockAtJalali(today)
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        try {
            val repo = createAcademicRepository(db, clock)
            val math = repo.createSubject(title = "ریاضی", colorHex = "#1E88E5")
            val biology = repo.createSubject(title = "زیست‌شناسی", colorHex = "#2E7D32")

            // 1. Past specific-date makeup session at 08:00-09:30 on (today - 7 days)
            val pastSession = repo.createClassSession(
                subjectId = math.id,
                weekdayIndex = weekday.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = false,
                specificDateJalali = pastSameWeekday.toInt()
            )
            assertEquals(pastSameWeekday.toInt(), pastSession.specificDateJalali)

            // 2. Registering a NEW recurring weekly class on the same weekday & time MUST SUCCEED
            val recurringDespitePast = repo.createClassSession(
                subjectId = biology.id,
                weekdayIndex = weekday.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                isRecurringWeekly = true
            )
            assertTrue(recurringDespitePast.isRecurringWeekly)

            // 3. Specific-date session scheduled for TODAY at 10:00-11:30 MUST block a new recurring class
            val todaySession = repo.createClassSession(
                subjectId = math.id,
                weekdayIndex = weekday.indexFromSaturday,
                startMinuteOfDay = 600,
                endMinuteOfDay = 690,
                isRecurringWeekly = false,
                specificDateJalali = today.toInt()
            )
            val conflictWithToday = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = biology.id,
                    weekdayIndex = weekday.indexFromSaturday,
                    startMinuteOfDay = 630,
                    endMinuteOfDay = 720,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_SPECIFIC_DATE, conflictWithToday.conflict.conflictKind)
            assertEquals(todaySession.id, conflictWithToday.conflict.conflictingSessionId)

            // 4. Specific-date session scheduled for FUTURE at 13:00-14:30 MUST block a new recurring class
            val futureSession = repo.createClassSession(
                subjectId = math.id,
                weekdayIndex = weekday.indexFromSaturday,
                startMinuteOfDay = 780,
                endMinuteOfDay = 870,
                isRecurringWeekly = false,
                specificDateJalali = futureSameWeekday.toInt()
            )
            val conflictWithFuture = assertThrowsConflict {
                repo.createClassSession(
                    subjectId = biology.id,
                    weekdayIndex = weekday.indexFromSaturday,
                    startMinuteOfDay = 780,
                    endMinuteOfDay = 870,
                    isRecurringWeekly = true
                )
            }
            assertEquals(ClassSessionConflictKind.RECURRING_VS_SPECIFIC_DATE, conflictWithFuture.conflict.conflictKind)
            assertEquals(futureSession.id, conflictWithFuture.conflict.conflictingSessionId)

            // 5. Pure findAllActiveConflicts MUST NOT flag (pastSession, recurringDespitePast) as an active conflict
            val candidates = listOf(
                ClassSessionConflictCandidate(
                    sessionId = pastSession.id,
                    subjectId = math.id,
                    subjectTitle = math.title,
                    mode = ClassSessionScheduleMode.SpecificDate(pastSameWeekday, weekday),
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570
                ),
                ClassSessionConflictCandidate(
                    sessionId = recurringDespitePast.id,
                    subjectId = biology.id,
                    subjectTitle = biology.title,
                    mode = ClassSessionScheduleMode.RecurringWeekly(weekday),
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570
                )
            )
            assertTrue(
                ClassSessionConflictChecker.findAllActiveConflicts(
                    sessions = candidates,
                    referenceTodayJalaliInt = today.toInt()
                ).isEmpty()
            )
        } finally {
            db.close()
        }
    }

    // endregion

    // region F: Archived Subjects & findAllActiveConflicts

    @Test
    fun archivedSubjects_blockNewWrites_doNotBlockActiveSchedule_preserveHistory_andSurfaceUnarchiveConflicts() = runBlocking {
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val clock = fixedClockAtJalali(today)
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        try {
            val repo = createAcademicRepository(db, clock)
            val oldMath = repo.createSubject(title = "ریاضی قدیم", colorHex = "#1E88E5")
            val newPhysics = repo.createSubject(title = "فیزیک جدید", colorHex = "#E53935")

            // Create a session for oldMath, then archive oldMath
            val archivedSubjectSession = repo.createClassSession(
                subjectId = oldMath.id,
                weekdayIndex = IranWeekday.SATURDAY.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "کلاس ۱۰۱"
            )
            assertTrue(repo.archiveSubject(oldMath.id))

            // 1. Historical class session of archived subject MUST stay persisted
            val persistedArchivedSession = repo.getClassSessionById(archivedSubjectSession.id)
            assertNotNull(persistedArchivedSession)
            assertEquals("کلاس ۱۰۱", persistedArchivedSession?.locationOrRoom)

            // 2. Creating a new class for an archived subject MUST be rejected
            assertThrowsIllegalArgument {
                repo.createClassSession(
                    subjectId = oldMath.id,
                    weekdayIndex = IranWeekday.SUNDAY.indexFromSaturday,
                    startMinuteOfDay = 600,
                    endMinuteOfDay = 690
                )
            }

            // 3. Registering an active subject in the SAME Saturday 08:00-09:30 slot MUST SUCCEED
            val activeReplacementSession = repo.createClassSession(
                subjectId = newPhysics.id,
                weekdayIndex = IranWeekday.SATURDAY.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "کلاس ۲۰۲"
            )
            assertEquals(newPhysics.id, activeReplacementSession.subjectId)

            // 4. Updating an active session to point to an archived subject MUST be rejected
            assertThrowsIllegalArgument {
                repo.updateClassSession(
                    activeReplacementSession.copy(
                        subjectId = oldMath.id,
                        weekdayIndex = IranWeekday.MONDAY.indexFromSaturday
                    )
                )
            }

            // 5. While oldMath is archived, findAllActiveConflicts reports ZERO active conflicts
            val beforeUnarchiveCandidates = listOf(
                ClassSessionConflictCandidate(
                    sessionId = archivedSubjectSession.id,
                    subjectId = oldMath.id,
                    subjectTitle = oldMath.title,
                    subjectIsArchived = true,
                    mode = ClassSessionScheduleMode.RecurringWeekly(IranWeekday.SATURDAY),
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570
                ),
                ClassSessionConflictCandidate(
                    sessionId = activeReplacementSession.id,
                    subjectId = newPhysics.id,
                    subjectTitle = newPhysics.title,
                    subjectIsArchived = false,
                    mode = ClassSessionScheduleMode.RecurringWeekly(IranWeekday.SATURDAY),
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570
                )
            )
            assertTrue(
                ClassSessionConflictChecker.findAllActiveConflicts(
                    sessions = beforeUnarchiveCandidates,
                    referenceTodayJalaliInt = today.toInt()
                ).isEmpty()
            )

            // 6. After unarchiving oldMath, both sessions are active -> findAllActiveConflicts detects exact 1 pair
            assertTrue(repo.unarchiveSubject(oldMath.id))
            val afterUnarchiveCandidates = beforeUnarchiveCandidates.map { it.copy(subjectIsArchived = false) }
            val pairs = ClassSessionConflictChecker.findAllActiveConflicts(
                sessions = afterUnarchiveCandidates,
                referenceTodayJalaliInt = today.toInt()
            )
            assertEquals(1, pairs.size)
            val pair = pairs.single()
            assertEquals(ClassSessionConflictKind.RECURRING_VS_RECURRING, pair.conflictKind)
            assertEquals(480, pair.overlapStartMinuteOfDay)
            assertEquals(570, pair.overlapEndMinuteOfDay)
            assertEquals(setOf(archivedSubjectSession.id, activeReplacementSession.id), setOf(pair.first.sessionId, pair.second.sessionId))
        } finally {
            db.close()
        }
    }

    // endregion

    // region G: Full CRUD, Location Normalization, createdAt Preservation, Rollback & Persistence

    @Test
    fun crudUpdateSelfExclusionLocationNormalizationAndRollback_preserveDataIntegrity() = runBlocking {
        val dbName = "hadafmand_p3e_crud_${UUID.randomUUID()}.db"
        var fakeNow = 1_760_000_000_000L
        val clock = SchoolClock(calendarEngine = calendarEngine, nowUtcMillisProvider = { fakeNow })

        val db1 = openPersistentWalDb(dbName = dbName, nowProvider = { fakeNow })
        val createdId: Long
        val originalCreatedAt: Long
        try {
            val repo = createAcademicRepository(db1, clock)
            val literature = repo.createSubject(title = "ادبیات فارسی", colorHex = "#8E24AA")
            val history = repo.createSubject(title = "تاریخ", colorHex = "#6D4C41")

            // Blank/whitespace-only locationOrRoom -> normalized to null
            val sessionA = repo.createClassSession(
                subjectId = literature.id,
                weekdayIndex = IranWeekday.MONDAY.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "   \t\u00A0  "
            )
            createdId = sessionA.id
            originalCreatedAt = sessionA.createdAtUtcMillis
            assertNull(sessionA.locationOrRoom)

            // Over-length locationOrRoom (> 80 chars) -> rejected
            assertThrowsIllegalArgument {
                repo.createClassSession(
                    subjectId = literature.id,
                    weekdayIndex = IranWeekday.TUESDAY.indexFromSaturday,
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 570,
                    locationOrRoom = "ا".repeat(ClassSessionEntity.MAX_LOCATION_LENGTH + 1)
                )
            }

            // Second non-overlapping session on Monday 10:00-11:30
            val sessionB = repo.createClassSession(
                subjectId = history.id,
                weekdayIndex = IranWeekday.MONDAY.indexFromSaturday,
                startMinuteOfDay = 600,
                endMinuteOfDay = 690,
                locationOrRoom = "اتاق ۱۲"
            )

            // Self-overlapping update of sessionA ([480, 570) -> [500, 590)) MUST SUCCEED and preserve createdAtUtcMillis
            fakeNow += 60_000L
            val updatedA = repo.updateClassSession(
                sessionA.copy(
                    startMinuteOfDay = 500,
                    endMinuteOfDay = 590,
                    locationOrRoom = "  سالن   مطالعه ۲ ",
                    createdAtUtcMillis = fakeNow // Repository MUST ignore tampered createdAt and preserve original
                )
            )
            assertEquals(createdId, updatedA.id)
            assertEquals(originalCreatedAt, updatedA.createdAtUtcMillis)
            assertEquals("سالن مطالعه ۲", updatedA.locationOrRoom)
            assertEquals(500, repo.getClassSessionById(createdId)?.startMinuteOfDay)

            // Conflicting update of sessionA into sessionB's slot [600, 690) MUST fail & leave DB untouched
            assertThrowsConflict {
                repo.updateClassSession(
                    updatedA.copy(
                        startMinuteOfDay = 580,
                        endMinuteOfDay = 620,
                        locationOrRoom = "نباید ذخیره شود"
                    )
                )
            }
            val afterConflictUpdate = repo.getClassSessionById(createdId)!!
            assertEquals(500, afterConflictUpdate.startMinuteOfDay)
            assertEquals(590, afterConflictUpdate.endMinuteOfDay)
            assertEquals("سالن مطالعه ۲", afterConflictUpdate.locationOrRoom)

            // Update non-existent session MUST fail
            assertThrowsIllegalArgument {
                repo.updateClassSession(updatedA.copy(id = 999_999L))
            }

            // Simulate SQLite mid-transaction failure via trigger -> rollback leaves persisted row intact
            db1.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER trg_test_abort_class_session_update
                BEFORE UPDATE ON class_sessions
                FOR EACH ROW
                WHEN NEW.locationOrRoom = 'FORCE_ABORT'
                BEGIN
                    SELECT RAISE(ABORT, 'Simulated SQLite failure during class_sessions update');
                END
                """.trimIndent()
            )
            try {
                repo.updateClassSession(updatedA.copy(locationOrRoom = "FORCE_ABORT"))
                fail("Expected simulated SQLite trigger failure")
            } catch (_: Throwable) {
                // Expected
            }
            db1.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS trg_test_abort_class_session_update")
            assertEquals("سالن مطالعه ۲", repo.getClassSessionById(createdId)?.locationOrRoom)

            // Delete existing sessionB -> true; deleting non-existent id -> false
            assertTrue(repo.deleteClassSession(sessionB.id))
            assertNull(repo.getClassSessionById(sessionB.id))
            assertFalse(repo.deleteClassSession(sessionB.id))
            assertFalse(repo.deleteClassSession(888_888L))

            // Verify DAO suspend getAllClassSessions and Flow observeAllClassSessions match
            val allViaDao = db1.classSessionDao().getAllClassSessions()
            val allViaFlow = repo.observeAllClassSessions().first()
            assertEquals(1, allViaDao.size)
            assertEquals(allViaDao, allViaFlow)
        } finally {
            db1.close()
        }

        // Reopen persistent DB to verify durability across restart
        val db2 = openPersistentWalDb(dbName = dbName, nowProvider = { fakeNow })
        try {
            val reloaded = db2.classSessionDao().getClassSessionById(createdId)
            assertNotNull(reloaded)
            assertEquals(originalCreatedAt, reloaded!!.createdAtUtcMillis)
            assertEquals(500, reloaded.startMinuteOfDay)
            assertEquals(590, reloaded.endMinuteOfDay)
            assertEquals("سالن مطالعه ۲", reloaded.locationOrRoom)
        } finally {
            db2.close()
        }
    }

    // endregion

    // region H: Real SQLite WAL Concurrency & Race Condition Protection

    @Test
    fun concurrentOverlappingCreatesAndUpdates_onRealWalSqlite_commitExactlyOneAndRejectAllConflicts() = runBlocking {
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val clock = fixedClockAtJalali(today)
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        try {
            // Confirm real WAL mode is active
            db.openHelper.writableDatabase.query("PRAGMA journal_mode").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("wal", cursor.getString(0).lowercase())
            }

            val repo = createAcademicRepository(db, clock)
            val subjects = (1..8).map { idx ->
                repo.createSubject(title = "درس هم‌زمان $idx", colorHex = "#1E88E5")
            }

            // 1. Concurrent overlapping creates (8 coroutines racing for Saturday 08:00-09:30)
            val createReady = AtomicInteger(0)
            val createStartGate = CompletableDeferred<Unit>()
            val createTasks = subjects.mapIndexed { idx, subject ->
                async(Dispatchers.IO) {
                    createReady.incrementAndGet()
                    createStartGate.await()
                    runCatching {
                        repo.createClassSession(
                            subjectId = subject.id,
                            weekdayIndex = IranWeekday.SATURDAY.indexFromSaturday,
                            startMinuteOfDay = 480 + (idx % 3) * 15, // all overlap within [480, 600)
                            endMinuteOfDay = 570 + (idx % 3) * 15,
                            locationOrRoom = "کلاس $idx"
                        )
                    }
                }
            }
            releaseWhenAllReady(createReady, subjects.size, createStartGate)
            val createResults = createTasks.awaitAll()

            val createSuccesses = createResults.filter { it.isSuccess }
            val createConflicts = createResults.mapNotNull { it.exceptionOrNull() as? ClassSessionConflictException }
            val createUnexpected = createResults.mapNotNull { it.exceptionOrNull() }
                .filterNot { it is ClassSessionConflictException }

            assertEquals("Unexpected non-conflict exceptions: $createUnexpected", 0, createUnexpected.size)
            assertEquals("Exactly ONE concurrent overlapping create must succeed", 1, createSuccesses.size)
            assertEquals("All other 7 concurrent creates must fail with ClassSessionConflictException", 7, createConflicts.size)

            val persistedAfterCreates = db.classSessionDao().getAllClassSessions()
            assertEquals(1, persistedAfterCreates.size)

            // 2. Concurrent overlapping updates (2 existing non-overlapping sessions racing to move into Sunday 10:00-11:30)
            val s1 = repo.createClassSession(
                subjectId = subjects[0].id,
                weekdayIndex = IranWeekday.SUNDAY.indexFromSaturday,
                startMinuteOfDay = 480,
                endMinuteOfDay = 540
            )
            val s2 = repo.createClassSession(
                subjectId = subjects[1].id,
                weekdayIndex = IranWeekday.SUNDAY.indexFromSaturday,
                startMinuteOfDay = 540,
                endMinuteOfDay = 600
            )
            val updateReady = AtomicInteger(0)
            val updateStartGate = CompletableDeferred<Unit>()
            val updateTasks = listOf(s1, s2).map { session ->
                async(Dispatchers.IO) {
                    updateReady.incrementAndGet()
                    updateStartGate.await()
                    runCatching {
                        repo.updateClassSession(
                            session.copy(
                                startMinuteOfDay = 600,
                                endMinuteOfDay = 690
                            )
                        )
                    }
                }
            }
            releaseWhenAllReady(updateReady, 2, updateStartGate)
            val updateResults = updateTasks.awaitAll()

            assertEquals(1, updateResults.count { it.isSuccess })
            assertEquals(1, updateResults.count { it.exceptionOrNull() is ClassSessionConflictException })

            // Verify zero active conflicts remain in SQLite
            val activeSubjectsById = db.subjectDao().getActiveSubjects().associateBy { it.id }
            val finalCandidates = db.classSessionDao().getAllClassSessions().map { entity ->
                ClassSessionConflictCandidate(
                    sessionId = entity.id,
                    subjectId = entity.subjectId,
                    subjectTitle = activeSubjectsById[entity.subjectId]?.title,
                    subjectIsArchived = !activeSubjectsById.containsKey(entity.subjectId),
                    mode = ClassSessionScheduleMode.RecurringWeekly(
                        IranWeekday.fromIndexFromSaturday(entity.weekdayIndex)
                    ),
                    startMinuteOfDay = entity.startMinuteOfDay,
                    endMinuteOfDay = entity.endMinuteOfDay
                )
            }
            assertTrue(
                ClassSessionConflictChecker.findAllActiveConflicts(
                    sessions = finalCandidates,
                    referenceTodayJalaliInt = today.toInt()
                ).isEmpty()
            )
        } finally {
            db.close()
        }
    }

    // endregion

    // region I: Closed Database Fail-Fast

    @Test
    fun closedDatabase_createUpdateAndDeleteClassSession_failFastWithoutFakeSuccess() = runBlocking {
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val clock = fixedClockAtJalali(today)
        val db = openPersistentWalDb(nowProvider = { clock.currentEpochUtcMillis() })
        val repo = createAcademicRepository(db, clock)

        val subject = repo.createSubject(title = "عربی", colorHex = "#00897B")
        val existing = repo.createClassSession(
            subjectId = subject.id,
            weekdayIndex = IranWeekday.WEDNESDAY.indexFromSaturday,
            startMinuteOfDay = 480,
            endMinuteOfDay = 570
        )

        // Close Room database completely
        db.close()

        // Create MUST fail fast
        assertThrowsAnyFailure("createClassSession on closed DB") {
            repo.createClassSession(
                subjectId = subject.id,
                weekdayIndex = IranWeekday.THURSDAY.indexFromSaturday,
                startMinuteOfDay = 600,
                endMinuteOfDay = 690
            )
        }

        // Update MUST fail fast
        assertThrowsAnyFailure("updateClassSession on closed DB") {
            repo.updateClassSession(
                existing.copy(
                    startMinuteOfDay = 600,
                    endMinuteOfDay = 690
                )
            )
        }

        // Delete MUST fail fast (never falsely return false or true)
        assertThrowsAnyFailure("deleteClassSession on closed DB") {
            repo.deleteClassSession(existing.id)
        }
    }

    // endregion

    // region J: Pure ConflictChecker Contract

    @Test
    fun pureConflictChecker_verifiesSelfExclusionSymmetricPairDiscoveryAndOrderIndependence() {
        val today = calendarEngine.createValidatedDate(1404, 8, 10)
        val weekday = calendarEngine.weekdayOf(today)
        val futureSameWeekday = calendarEngine.plusDays(today, 7)

        val recurring = ClassSessionConflictCandidate(
            sessionId = 10L,
            subjectId = 1L,
            subjectTitle = "حسابان",
            mode = ClassSessionScheduleMode.RecurringWeekly(weekday),
            startMinuteOfDay = 480,
            endMinuteOfDay = 570
        )
        val futureSpecific = ClassSessionConflictCandidate(
            sessionId = 20L,
            subjectId = 2L,
            subjectTitle = "فیزیک",
            mode = ClassSessionScheduleMode.SpecificDate(futureSameWeekday, weekday),
            startMinuteOfDay = 540,
            endMinuteOfDay = 630
        )
        val adjacentRecurring = ClassSessionConflictCandidate(
            sessionId = 30L,
            subjectId = 3L,
            subjectTitle = "شیمی",
            mode = ClassSessionScheduleMode.RecurringWeekly(weekday),
            startMinuteOfDay = 570,
            endMinuteOfDay = 660
        )

        // Self-exclusion on edit: recurring against itself -> Valid
        val selfEditResult = ClassSessionConflictChecker.checkForConflict(
            candidate = recurring.copy(startMinuteOfDay = 490, endMinuteOfDay = 570),
            existingSessions = listOf(recurring, adjacentRecurring),
            referenceTodayJalaliInt = today.toInt(),
            excludeSessionId = recurring.sessionId
        )
        assertTrue(selfEditResult is ClassSessionConflictCheckResult.Valid)

        // Symmetric order-independent pair discovery in findAllActiveConflicts
        val pairsForward = ClassSessionConflictChecker.findAllActiveConflicts(
            sessions = listOf(recurring, futureSpecific, adjacentRecurring),
            referenceTodayJalaliInt = today.toInt()
        )
        val pairsReversed = ClassSessionConflictChecker.findAllActiveConflicts(
            sessions = listOf(adjacentRecurring, futureSpecific, recurring),
            referenceTodayJalaliInt = today.toInt()
        )
        assertEquals(2, pairsForward.size) // (recurring, futureSpecific) AND (futureSpecific, adjacentRecurring)
        assertEquals(pairsForward, pairsReversed)
        assertTrue(pairsForward.any { it.overlapStartMinuteOfDay == 540 && it.overlapEndMinuteOfDay == 570 })
        assertTrue(pairsForward.any { it.overlapStartMinuteOfDay == 570 && it.overlapEndMinuteOfDay == 630 })
    }

    // endregion

    // region Helpers

    private suspend fun assertThrowsIllegalArgument(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException, but operation succeeded")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    private suspend fun assertThrowsConflict(block: suspend () -> Unit): ClassSessionConflictException {
        try {
            block()
            fail("Expected ClassSessionConflictException, but operation succeeded")
        } catch (ex: ClassSessionConflictException) {
            return ex
        }
        throw AssertionError("Unreachable")
    }

    private suspend fun assertThrowsAnyFailure(label: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected failure for $label, but operation succeeded")
        } catch (_: Throwable) {
            // Expected fail-fast exception on closed Room database
        }
    }

    // endregion
}
