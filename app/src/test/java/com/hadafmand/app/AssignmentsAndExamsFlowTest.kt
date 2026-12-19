package com.hadafmand.app

import org.junit.Rule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.domain.assignments.AssignmentInput
import com.hadafmand.app.domain.assignments.ExamInput
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AssignmentsAndExamsFlowTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var db: HadafmandDatabase
    private lateinit var academicRepository: AcademicRepository
    private lateinit var useCase: ManageAssignmentsAndExamsUseCase
    private lateinit var auditDir: File
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var fixedClock: SchoolClock

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        calendarEngine = JalaliCalendarEngine()
        // Fixed date: 2025-10-09 -> 1404/07/17 in Asia/Tehran
        val fixedInstant = Instant.parse("2025-10-09T09:00:00Z")
        fixedClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fixedInstant.toEpochMilli() }
        )
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }))
            .build()
        academicRepository = AcademicRepository(
            database = db,
            subjectDao = db.subjectDao(),
            classSessionDao = db.classSessionDao(),
            assignmentDao = db.assignmentDao(),
            examDao = db.examDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = fixedClock
        )
        val attachmentRepo = AttachmentRepository(db, db.attachmentDao(), db.systemMetadataDao(), fixedClock)
        val reminderRepo = ReminderRepository(db, db.reminderDao(), calendarEngine, fixedClock)
        auditDir = File(context.cacheDir, "audit_test_${UUID.randomUUID()}").apply { mkdirs() }
        useCase = ManageAssignmentsAndExamsUseCase(
            academicRepository = academicRepository,
            attachmentRepository = attachmentRepo,
            reminderRepository = reminderRepo,
            calendarEngine = calendarEngine,
            schoolClock = fixedClock,
            auditStore = OperationAuditStore(auditDir, nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() })
        )
    }

    @After
    fun tearDown() {
        db.close()
        auditDir.deleteRecursively()
    }

    @Test
    fun assignmentsCrud_overdueCountdownAndCompletionToggle_workAccurately() = runBlocking {
        val math = academicRepository.createSubject(title = "ریاضی", colorHex = "#1E88E5")
        val today = fixedClock.todayJalaliDate()
        val twoDaysAgo = calendarEngine.plusDays(today, -2).toInt()
        val tomorrow = calendarEngine.plusDays(today, 1).toInt()

        val overdue = useCase.createAssignment(
            AssignmentInput(
                subjectId = math.id,
                title = "تمرین فصل ۱",
                dueDateJalali = twoDaysAgo,
                priority = AssignmentPriority.URGENT,
                estimatedMinutes = 45
            )
        )
        val upcoming = useCase.createAssignment(
            AssignmentInput(
                subjectId = math.id,
                title = "تمرین فصل ۲",
                dueDateJalali = tomorrow,
                priority = AssignmentPriority.MEDIUM
            )
        )

        val overviewBefore = useCase.observeOverview().first()
        assertEquals(2, overviewBefore.assignments.size)
        assertEquals(1, overviewBefore.overdueCount)
        val overdueItem = overviewBefore.assignments.first { it.entity.id == overdue.id }
        assertTrue(overdueItem.isOverdue)
        assertEquals(-2, overdueItem.daysRemaining)
        assertEquals("ریاضی", overdueItem.displaySubjectTitle)

        // Complete overdue assignment -> overdue count drops to 0
        assertTrue(useCase.updateAssignmentStatus(overdue.id, AssignmentStatus.COMPLETED, actualMinutes = 40))
        val overviewAfter = useCase.observeOverview().first()
        assertEquals(0, overviewAfter.overdueCount)
        assertFalse(overviewAfter.assignments.first { it.entity.id == overdue.id }.isOverdue)

        // Delete upcoming assignment
        assertTrue(useCase.deleteAssignment(upcoming.id))
        assertEquals(1, useCase.observeOverview().first().assignments.size)
    }

    @Test
    fun examsCrud_scoreRecordingClearingAndSubjectDeletionSnapshotPreservation() = runBlocking {
        val physics = academicRepository.createSubject(title = "فیزیک یازدهم", colorHex = "#E53935")
        val examDate = calendarEngine.plusDays(fixedClock.todayJalaliDate(), 5).toInt()

        val exam = useCase.createExam(
            ExamInput(
                subjectId = physics.id,
                title = "آزمون حرکت‌شناسی",
                examDateJalali = examDate,
                examType = ExamType.MIDTERM,
                durationMinutes = 90
            )
        )

        assertTrue(useCase.recordExamScore(exam.id, scoreObtained = 18.5, maxScore = 20.0))
        val overviewWithScore = useCase.observeOverview().first()
        val itemWithScore = overviewWithScore.exams.single()
        assertEquals(5, itemWithScore.daysRemaining)
        assertEquals(92.5, itemWithScore.scorePercentage!!, 0.01)

        // Deleting parent subject preserves historical exam & subjectNameSnapshot via ON DELETE SET NULL
        academicRepository.deleteSubjectPermanently(physics.id)
        val overviewAfterSubjectDelete = useCase.observeOverview().first()
        val preserved = overviewAfterSubjectDelete.exams.single()
        assertNull(preserved.entity.subjectId)
        assertEquals("فیزیک یازدهم", preserved.displaySubjectTitle)

        // Clear score cleanly
        assertTrue(useCase.clearExamScore(exam.id))
        assertNull(useCase.observeOverview().first().exams.single().entity.scoreObtained)
    }
}
