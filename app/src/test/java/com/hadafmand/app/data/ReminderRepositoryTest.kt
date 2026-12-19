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
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.ReminderRepository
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
class ReminderRepositoryTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var database: HadafmandDatabase
    private lateinit var academicRepository: AcademicRepository
    private lateinit var reminderRepository: ReminderRepository
    private var fakeNowMillis = 1_750_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calendarEngine = JalaliCalendarEngine()
        val schoolClock = SchoolClock(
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
        reminderRepository = ReminderRepository(
            database = database,
            reminderDao = database.reminderDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun parentDeletion_preservesReminderWorkRequestName_andSupportsOrphanCancellationLifecycle() = runTest {
        val assignment = academicRepository.createAssignment(
            subjectId = null,
            subjectNameSnapshot = "شیمی",
            title = "آزمایشگاه شیمی",
            dueDateJalali = 14040805
        )
        val exam = academicRepository.createExam(
            subjectId = null,
            subjectNameSnapshot = "فیزیک",
            title = "امتحان فصل ۳",
            examDateJalali = 14040806
        )

        val assignmentReminder = reminderRepository.createReminder(
            title = "یادآوری گزارش آزمایشگاه",
            triggerDateJalali = 14040805,
            triggerAtUtcMillis = fakeNowMillis + 3_600_000L,
            workRequestName = "hadafmand_reminder_a1",
            assignmentId = assignment.id
        )
        val examReminder = reminderRepository.createReminder(
            title = "یادآوری امتحان فیزیک",
            triggerDateJalali = 14040806,
            triggerAtUtcMillis = fakeNowMillis + 7_200_000L,
            workRequestName = "hadafmand_reminder_e1",
            examId = exam.id
        )

        assertEquals(2, reminderRepository.observeEnabledReminders().first().size)
        assertEquals(1, reminderRepository.observeRemindersByDate(14040805).first().size)

        // Delete assignment -> SQLite trigger immediately orphans, disables, and marks pendingWorkCancel
        assertTrue(academicRepository.deleteAssignment(assignment.id))
        val survived = reminderRepository.getReminderById(assignmentReminder.id)
        assertNotNull("Reminder must not cascade-delete when assignment is deleted", survived)
        assertNull(survived!!.assignmentId)
        assertEquals("hadafmand_reminder_a1", survived.workRequestName)
        assertFalse("Orphaned reminder must be automatically disabled", survived.isEnabled)
        assertTrue("Orphaned reminder must be automatically marked pendingWorkCancel", survived.pendingWorkCancel)

        val pendingCancel = reminderRepository.observePendingCancellationReminders().first()
        assertEquals(listOf(assignmentReminder.id), pendingCancel.map { it.id })
        assertFalse(pendingCancel.first().isEnabled)
        assertTrue(pendingCancel.first().pendingWorkCancel)

        // Idempotent backfill helper returns 0 because SQLite trigger already marked it
        fakeNowMillis += 2_000L
        assertEquals(0, reminderRepository.markOrphanedRemindersForCancellation())

        // Exam reminder remains enabled and unaffected
        val enabled = reminderRepository.observeEnabledReminders().first()
        assertEquals(listOf(examReminder.id), enabled.map { it.id })

        // Confirm cancellation once external scheduler cancels workRequestName
        fakeNowMillis += 2_000L
        assertTrue(reminderRepository.confirmWorkCancelled(assignmentReminder.id))
        val afterConfirm = reminderRepository.getReminderById(assignmentReminder.id)!!
        assertFalse(afterConfirm.pendingWorkCancel)
        assertFalse(afterConfirm.isEnabled)
        assertTrue(reminderRepository.getPendingCancellationReminders().isEmpty())

        // Mark exam reminder delivered
        fakeNowMillis += 2_000L
        assertTrue(reminderRepository.markDelivered(examReminder.id))
        assertTrue(reminderRepository.getReminderById(examReminder.id)!!.isDelivered)
    }

    @Test
    fun reminderRepository_rejectsInvalidJalaliDate_andEnforcesUniqueWorkRequestName() = runTest {
        val assignment = academicRepository.createAssignment(
            subjectId = null,
            subjectNameSnapshot = "ریاضی",
            title = "تمرین معادلات",
            dueDateJalali = 14040810
        )

        try {
            reminderRepository.createReminder(
                title = "یادآوری نامعتبر",
                triggerDateJalali = 14041230,
                triggerAtUtcMillis = fakeNowMillis + 1_000L,
                workRequestName = "hadafmand_reminder_invalid_date",
                assignmentId = assignment.id
            )
            fail("Expected IllegalArgumentException for invalid Jalali date 14041230")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        reminderRepository.createReminder(
            title = "یادآوری اول",
            triggerDateJalali = 14040810,
            triggerAtUtcMillis = fakeNowMillis + 1_000L,
            workRequestName = "hadafmand_unique_work_1",
            assignmentId = assignment.id
        )

        try {
            reminderRepository.createReminder(
                title = "یادآوری تکراری",
                triggerDateJalali = 14040810,
                triggerAtUtcMillis = fakeNowMillis + 2_000L,
                workRequestName = "hadafmand_unique_work_1",
                assignmentId = assignment.id
            )
            fail("Expected SQLiteConstraintException for duplicate workRequestName")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }
    }
}
