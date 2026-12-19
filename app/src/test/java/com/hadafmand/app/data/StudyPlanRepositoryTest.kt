package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StudyPlanRepositoryTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var database: HadafmandDatabase
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var schoolClock: SchoolClock
    private lateinit var academicRepository: AcademicRepository
    private lateinit var studyPlanRepository: StudyPlanRepository
    private var fakeNowMillis = 1_750_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        calendarEngine = JalaliCalendarEngine()
        schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fakeNowMillis }
        )
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fakeNowMillis }))
            .build()

        academicRepository = AcademicRepository(
            database = database,
            subjectDao = database.subjectDao(),
            classSessionDao = database.classSessionDao(),
            assignmentDao = database.assignmentDao(),
            examDao = database.examDao(),
            studySessionDao = database.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
        studyPlanRepository = StudyPlanRepository(
            database = database,
            studyPlanDao = database.studyPlanDao(),
            studySessionDao = database.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun multipleVersionsOnSameDate_preserveArchivedBaseline_andCompareBaselineWithActiveAccurately() = runTest {
        val planDate = 14040715
        val subject = academicRepository.createSubject(title = "حسابان", colorHex = "#1565C0")
        val assignment = academicRepository.createAssignment(
            subjectId = subject.id,
            title = "تمرین حد و پیوستگی",
            dueDateJalali = 14040716
        )

        // Version 1: INITIAL_BASELINE (120 planned minutes, 2 items)
        val baseline = studyPlanRepository.createPlanVersion(
            planDateJalali = planDate,
            planType = StudyPlanType.INITIAL_BASELINE,
            generationReason = "برنامه اولیه صبح",
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "حل تمرین حد و پیوستگی",
                    startMinuteOfDay = 960,
                    durationMinutes = 60,
                    itemOrder = 0,
                    subjectId = subject.id,
                    assignmentId = assignment.id
                ),
                PlanItemDraft(
                    titleSnapshot = "مرور فرمول‌های مثلثات",
                    startMinuteOfDay = 1040,
                    durationMinutes = 60,
                    itemOrder = 1,
                    subjectId = subject.id
                )
            )
        )
        assertEquals(1, baseline.plan.versionNumber)
        assertEquals(StudyPlanStatus.ACTIVE, baseline.plan.planStatus)
        assertEquals(120, baseline.plan.totalPlannedMinutes)

        // Before rescheduling: baseline == active
        val initialComparison = studyPlanRepository.compareBaselineWithActive(planDate)
        assertFalse(initialComparison.hasRescheduledSinceBaseline)
        assertEquals(120, initialComparison.baselinePlannedMinutes)
        assertEquals(120, initialComparison.activePlannedMinutes)
        assertEquals(0, initialComparison.plannedMinutesDelta)

        // Version 2: RESCHEDULED_ADAPTIVE (150 planned minutes, 3 items) -> v1 becomes ARCHIVED_BASELINE
        fakeNowMillis += 60_000L
        val v2 = studyPlanRepository.createPlanVersion(
            planDateJalali = planDate,
            planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
            generationReason = "تأخیر در بازگشت از مدرسه",
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "حل تمرین حد و پیوستگی",
                    startMinuteOfDay = 1020,
                    durationMinutes = 60,
                    itemOrder = 0,
                    subjectId = subject.id,
                    assignmentId = assignment.id
                ),
                PlanItemDraft(
                    titleSnapshot = "تست‌زنی مثلثات",
                    startMinuteOfDay = 1090,
                    durationMinutes = 45,
                    itemOrder = 1,
                    subjectId = subject.id
                ),
                PlanItemDraft(
                    titleSnapshot = "جمع‌بندی نکات",
                    startMinuteOfDay = 1150,
                    durationMinutes = 45,
                    itemOrder = 2,
                    subjectId = subject.id
                )
            )
        )
        assertEquals(2, v2.plan.versionNumber)
        assertEquals(StudyPlanStatus.ACTIVE, v2.plan.planStatus)

        // Version 3: EXAM_INTENSIVE (180 planned minutes) -> v2 becomes SUPERSEDED, v1 stays ARCHIVED_BASELINE
        fakeNowMillis += 60_000L
        val v3 = studyPlanRepository.createPlanVersion(
            planDateJalali = planDate,
            planType = StudyPlanType.EXAM_INTENSIVE,
            generationReason = "اعلام امتحان ناگهانی",
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "آمادگی امتحان حسابان",
                    startMinuteOfDay = 1000,
                    durationMinutes = 90,
                    itemOrder = 0,
                    subjectId = subject.id,
                    assignmentId = assignment.id
                ),
                PlanItemDraft(
                    titleSnapshot = "نمونه‌سؤال امتحانی",
                    startMinuteOfDay = 1100,
                    durationMinutes = 90,
                    itemOrder = 1,
                    subjectId = subject.id
                )
            )
        )
        assertEquals(3, v3.plan.versionNumber)
        assertEquals(StudyPlanStatus.ACTIVE, v3.plan.planStatus)

        // Mark first item in v3 as DONE and log 85 actual focused minutes
        val v3FirstItem = v3.orderedItems.first()
        assertTrue(studyPlanRepository.updatePlanItemStatus(v3FirstItem.id, PlanItemStatus.DONE, "انجام کامل"))
        academicRepository.logStudySession(
            sessionDateJalali = planDate,
            startedAtUtcMillis = fakeNowMillis,
            endedAtUtcMillis = fakeNowMillis + 85 * 60_000L,
            focusedMinutes = 85,
            subjectId = subject.id,
            planItemId = v3FirstItem.id,
            assignmentId = assignment.id
        )

        // Verify all 3 versions coexist and statuses are exact
        val allVersions = studyPlanRepository.observePlansForDate(planDate).first()
        assertEquals(3, allVersions.size)
        assertEquals(StudyPlanStatus.ARCHIVED_BASELINE, allVersions[0].plan.planStatus)
        assertEquals(StudyPlanStatus.SUPERSEDED, allVersions[1].plan.planStatus)
        assertEquals(StudyPlanStatus.ACTIVE, allVersions[2].plan.planStatus)

        val activeObserved = studyPlanRepository.observeActivePlanForDate(planDate).first()
        assertEquals(v3.plan.id, activeObserved?.plan?.id)

        // Compare baseline (v1: 120m) with active (v3: 180m) + actual study (85m)
        val comparison = studyPlanRepository.compareBaselineWithActive(planDate)
        assertTrue(comparison.hasRescheduledSinceBaseline)
        assertEquals(3, comparison.totalVersionsForDate)
        assertEquals(baseline.plan.id, comparison.baselinePlan?.plan?.id)
        assertEquals(v3.plan.id, comparison.activePlan?.plan?.id)
        assertEquals(120, comparison.baselinePlannedMinutes)
        assertEquals(180, comparison.activePlannedMinutes)
        assertEquals(60, comparison.plannedMinutesDelta)
        assertEquals(2, comparison.baselineItemCount)
        assertEquals(2, comparison.activeItemCount)
        assertEquals(1, comparison.completedActiveItemsCount)
        assertEquals(85, comparison.actualFocusedMinutes)

        // Delete assignment -> historical plan items across v1, v2, v3 keep their titleSnapshot!
        assertTrue(academicRepository.deleteAssignment(assignment.id))
        val reloadedBaseline = studyPlanRepository.getPlanWithItems(baseline.plan.id)!!
        assertEquals("حل تمرین حد و پیوستگی", reloadedBaseline.orderedItems.first().titleSnapshot)
        assertNull(reloadedBaseline.orderedItems.first().assignmentId)
    }

    @Test
    fun draftPlanActivation_andUniqueDateVersionConstraint_areStrictlyEnforced() = runTest {
        val planDate = 14040720
        val v1 = studyPlanRepository.createPlanVersion(
            planDateJalali = planDate,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(PlanItemDraft("مطالعه پایه", 900, 60, 0)),
            activateImmediately = true
        )
        val draftV2 = studyPlanRepository.createPlanVersion(
            planDateJalali = planDate,
            planType = StudyPlanType.MANUAL_CUSTOM,
            items = listOf(PlanItemDraft("برنامه دستی پیشنهادی", 930, 90, 0)),
            activateImmediately = false
        )

        assertEquals(StudyPlanStatus.ACTIVE, studyPlanRepository.getPlanWithItems(v1.plan.id)?.plan?.planStatus)
        assertEquals(StudyPlanStatus.DRAFT, draftV2.plan.planStatus)

        // Activate draft -> v1 archived as baseline, draft becomes ACTIVE
        fakeNowMillis += 10_000L
        val activated = studyPlanRepository.activatePlanVersion(draftV2.plan.id)
        assertEquals(StudyPlanStatus.ACTIVE, activated.plan.planStatus)
        assertEquals(
            StudyPlanStatus.ARCHIVED_BASELINE,
            studyPlanRepository.getPlanWithItems(v1.plan.id)?.plan?.planStatus
        )

        // Direct duplicate (planDateJalali, versionNumber) insert must fail SQLite UNIQUE constraint
        try {
            database.studyPlanDao().insertStudyPlan(
                StudyPlanEntity(
                    planDateJalali = planDate,
                    versionNumber = 1,
                    planType = StudyPlanType.MANUAL_CUSTOM,
                    planStatus = StudyPlanStatus.DRAFT,
                    totalPlannedMinutes = 30,
                    createdAtUtcMillis = fakeNowMillis,
                    updatedAtUtcMillis = fakeNowMillis
                )
            )
            fail("Expected SQLiteConstraintException for duplicate (planDateJalali, versionNumber)")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }

        // Invalid Jalali date rejected
        try {
            studyPlanRepository.createPlanVersion(
                planDateJalali = 14041230,
                planType = StudyPlanType.INITIAL_BASELINE,
                items = emptyList()
            )
            fail("Expected IllegalArgumentException for invalid non-leap date 14041230")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
