package com.hadafmand.app

import org.junit.Rule
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudyPlannerAndAnalyticsTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var dsScope: CoroutineScope
    private lateinit var db: HadafmandDatabase
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var schoolClock: SchoolClock
    private lateinit var academicRepo: AcademicRepository
    private lateinit var studyPlanRepo: StudyPlanRepository
    private lateinit var metadataRepo: MetadataRepository
    private lateinit var planUseCase: ManageStudyPlanUseCase
    private lateinit var analyticsEngine: StudyAnalyticsEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        sandboxDir = File(context.cacheDir, "planner_test_${UUID.randomUUID()}").apply { mkdirs() }
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        calendarEngine = JalaliCalendarEngine()
        // 2025-10-11 -> Saturday 1404/07/19 in Asia/Tehran
        val fixedInstant = Instant.parse("2025-10-11T09:00:00Z")
        schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fixedInstant.toEpochMilli() }
        )
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }))
            .build()
        metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), schoolClock)
        academicRepo = AcademicRepository(
            db, db.subjectDao(), db.classSessionDao(), db.assignmentDao(), db.examDao(), db.studySessionDao(),
            calendarEngine, schoolClock
        )
        studyPlanRepo = StudyPlanRepository(db, db.studyPlanDao(), db.studySessionDao(), calendarEngine, schoolClock)
        val studyPrefsDs = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(sandboxDir, "study_prefs.preferences_pb")
        }
        val studyPrefsRepo = StudyPreferencesRepository(studyPrefsDs)
        val holidayPackManager = OfficialHolidayPackManager(
            calendarEngine = calendarEngine,
            storageDir = File(sandboxDir, "holidays").apply { mkdirs() },
            bundledPackOpener = { context.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH) }
        )
        val overlayStore = CalendarOverlayStore(
            storageDir = File(sandboxDir, "overlays").apply { mkdirs() },
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
        planUseCase = ManageStudyPlanUseCase(
            studyPlanRepository = studyPlanRepo,
            academicRepository = academicRepo,
            metadataRepository = metadataRepo,
            studyPreferencesRepository = studyPrefsRepo,
            holidayPackManager = holidayPackManager,
            overlayStore = overlayStore,
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
        analyticsEngine = StudyAnalyticsEngine(
            academicRepository = academicRepo,
            studyPlanRepository = studyPlanRepo,
            metadataRepository = metadataRepo,
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
    }

    @After
    fun tearDown() {
        dsScope.cancel()
        db.close()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun planner_avoidsClassOverlap_andPreservesInitialBaselineOnAdaptiveReschedule() = runBlocking {
        metadataRepo.saveStudentProfile(
            displayName = "سارا",
            gradeLevel = 11,
            educationStage = "متوسطه دوم",
            studyField = "ریاضی",
            academicYearJalali = 1404,
            dailyStudyTargetMinutes = 180
        )
        val math = academicRepo.createSubject(title = "ریاضی", colorHex = "#1E88E5", difficultyLevel = 4, importanceWeight = 5)
        val physics = academicRepo.createSubject(title = "فیزیک", colorHex = "#E53935", difficultyLevel = 4, importanceWeight = 4)

        val todayDate = schoolClock.todayJalaliDate()
        val todayInt = todayDate.toInt()
        val weekdayIdx = calendarEngine.weekdayOf(todayDate).indexFromSaturday

        // Class right in the middle of study window: 17:00..18:30 (1020..1110)
        academicRepo.createClassSession(
            subjectId = math.id,
            weekdayIndex = weekdayIdx,
            startMinuteOfDay = 17 * 60,
            endMinuteOfDay = 18 * 60 + 30,
            isRecurringWeekly = true
        )
        academicRepo.createAssignment(
            subjectId = math.id,
            title = "تمرین انتگرال",
            dueDateJalali = calendarEngine.plusDays(todayDate, 1).toInt(),
            priority = AssignmentPriority.URGENT,
            estimatedMinutes = 50
        )
        academicRepo.createExam(
            subjectId = physics.id,
            title = "امتحان دینامیک",
            examDateJalali = calendarEngine.plusDays(todayDate, 2).toInt()
        )

        // 1. Initial generation -> INITIAL_BASELINE
        val baseline = planUseCase.generateOrRescheduleDailyPlan(todayInt)
        assertEquals(StudyPlanType.INITIAL_BASELINE, baseline.plan.planType)
        assertTrue(baseline.items.isNotEmpty())
        // Verify ZERO overlap with class [1020, 1110)
        for (item in baseline.items) {
            val s = item.startMinuteOfDay
            val e = item.startMinuteOfDay + item.durationMinutes
            val overlapsClass = s < 1110 && e > 1020
            assertFalse("Plan item [${s}..${e}] must not overlap class [1020..1110]", overlapsClass)
        }

        // 2. Adaptive lightening reschedule -> creates version 2 while PRESERVING INITIAL_BASELINE
        val lightened = planUseCase.generateOrRescheduleDailyPlan(todayInt, lightenFactor = 0.70)
        assertEquals(StudyPlanType.RESCHEDULED_ADAPTIVE, lightened.plan.planType)
        assertEquals(2, lightened.plan.versionNumber)
        assertTrue(lightened.plan.totalPlannedMinutes <= baseline.plan.totalPlannedMinutes)

        val comparison = planUseCase.compareBaselineWithActive(todayInt)
        assertNotNull(comparison.baselinePlan)
        assertEquals(baseline.plan.id, comparison.baselinePlan!!.plan.id)
        assertEquals(lightened.plan.id, comparison.activePlan!!.plan.id)
        assertTrue(comparison.hasRescheduledSinceBaseline)
    }

    @Test
    fun learningMemory_refusesInsufficientData_andEmitsRealInsightsOnceThresholdMet() = runBlocking {
        val math = academicRepo.createSubject(title = "ریاضی", colorHex = "#1E88E5")
        val today = schoolClock.todayJalaliDate()

        // Log only 2 sessions on 1 day -> MUST report insufficient data honestly
        analyticsEngine.logStudySession(math.id, math.title, 40, 4, "جلسه ۱", sessionDateJalali = today.toInt())
        analyticsEngine.logStudySession(math.id, math.title, 45, 5, "جلسه ۲", sessionDateJalali = today.toInt())

        val earlySnap = analyticsEngine.observeAnalyticsSnapshot().first()
        assertEquals(85, earlySnap.todayFocusedMinutes)
        assertFalse(earlySnap.learningMemory.hasSufficientData)
        assertNull(earlySnap.learningMemory.recommendedBlockMinutes)
        assertNull(earlySnap.learningMemory.bestTimeWindowFa)

        // Log 3 more sessions across 2 additional distinct days -> 5 sessions across 3 days
        val yesterday = calendarEngine.plusDays(today, -1).toInt()
        val twoDaysAgo = calendarEngine.plusDays(today, -2).toInt()
        analyticsEngine.logStudySession(math.id, math.title, 50, 5, "جلسه ۳", sessionDateJalali = yesterday)
        analyticsEngine.logStudySession(math.id, math.title, 45, 4, "جلسه ۴", sessionDateJalali = yesterday)
        analyticsEngine.logStudySession(math.id, math.title, 50, 5, "جلسه ۵", sessionDateJalali = twoDaysAgo)

        val matureSnap = analyticsEngine.observeAnalyticsSnapshot().first()
        assertTrue(matureSnap.learningMemory.hasSufficientData)
        assertNotNull(matureSnap.learningMemory.recommendedBlockMinutes)
        assertNotNull(matureSnap.learningMemory.bestTimeWindowFa)
        assertEquals(3, matureSnap.streakDays)
    }
}
