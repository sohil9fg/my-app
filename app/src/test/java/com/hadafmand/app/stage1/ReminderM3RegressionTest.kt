package com.hadafmand.app.stage1

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import kotlinx.coroutines.awaitCancellation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.work.ReminderDeliveryEvaluation
import com.hadafmand.app.core.work.ReminderNotificationWorker
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderM3RegressionTest {
    private lateinit var context: Context
    private lateinit var database: HadafmandDatabase
    private lateinit var academic: AcademicRepository
    private lateinit var reminders: ReminderRepository
    private lateinit var plans: StudyPlanRepository
    private lateinit var scheduler: ReminderScheduler
    private val engine = JalaliCalendarEngine()
    private val now = 1_764_580_000_000L
    private val clock = SchoolClock(engine, nowUtcMillisProvider = { now })
    private val workExecutor = Executors.newSingleThreadExecutor()

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(workExecutor).setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String,
                    workerParameters: WorkerParameters): ListenableWorker = object : CoroutineWorker(appContext, workerParameters) {
                    override suspend fun doWork(): Result = awaitCancellation()
                }
            }).build())
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback()).build()
        academic = AcademicRepository(database, database.subjectDao(), database.classSessionDao(),
            database.assignmentDao(), database.examDao(), database.studySessionDao(), engine, clock)
        reminders = ReminderRepository(database, database.reminderDao(), engine, clock)
        plans = StudyPlanRepository(database, database.studyPlanDao(), database.studySessionDao(), engine, clock)
        scheduler = ReminderScheduler(context, reminders, academic, plans, clock)
    }

    @After fun tearDown() {
        runBlocking { withContext(Dispatchers.IO) { WorkManager.getInstance(context).cancelAllWork().result.get() } }
        database.close()
        workExecutor.shutdownNow()
    }

    @Test fun blockedNotificationIsNotDeliveredAndSuccessfulRetryMarksDelivered() = runBlocking {
        withContext(Dispatchers.IO) {
            val owner = academic.createAssignment(null, "تمرین", 14040911, "ریاضی")
            val row = reminders.createReminder("یادآور", 14040911, now - 60_000, "permission-test", assignmentId = owner.id)
            val evaluation = ReminderNotificationWorker.evaluateReminderForDelivery(row.id, reminders, academic, plans)
                as ReminderDeliveryEvaluation.Deliver
            assertFalse(ReminderNotificationWorker.postAndMarkDelivered(evaluation, reminders) { false })
            assertFalse(reminders.getReminderById(row.id)!!.isDelivered)
            assertTrue(reminders.getReminderById(row.id)!!.isEnabled)
            assertTrue(ReminderNotificationWorker.postAndMarkDelivered(evaluation, reminders) { true })
            assertTrue(reminders.getReminderById(row.id)!!.isDelivered)
            assertTrue(ReminderNotificationWorker.evaluateReminderForDelivery(row.id, reminders, academic, plans)
                is ReminderDeliveryEvaluation.Suppress)
        }
    }

    @Test fun overdueCrashWindowReconciliationEnqueuesImmediateWorkAndKeepsExistingIdentity() = runBlocking {
        withContext(Dispatchers.IO) {
            val owner = academic.createAssignment(null, "تمرین", 14040911, "ریاضی")
            val row = reminders.createReminder("عقب‌افتاده", 14040911, now - 3_600_000, "overdue-crash-test",
                assignmentId = owner.id)
            val first = scheduler.reconcileRemindersOnStartup()
            assertEquals(1, first.overdueCatchUpCount)
            assertEquals(1, first.ensuredActiveWorkCount)
            val workManager = WorkManager.getInstance(context)
            val before = workManager.getWorkInfosForUniqueWork(row.workRequestName).get()
                .first { !it.state.isFinished }
            scheduler.reconcileRemindersOnStartup()
            val after = workManager.getWorkInfosForUniqueWork(row.workRequestName).get()
                .first { !it.state.isFinished }
            assertEquals("Repeated reconciliation must KEEP the same pending work", before.id, after.id)
            assertFalse(reminders.getReminderById(row.id)!!.isDelivered)
        }
    }

    @Test fun overdueReminderForCompletedOwnerRemainsSuppressed() = runBlocking {
        withContext(Dispatchers.IO) {
            val owner = academic.createAssignment(null, "انجام شد", 14040911, "ریاضی")
            val row = reminders.createReminder("قدیمی", 14040911, now - 60_000, "completed-catchup", assignmentId = owner.id)
            academic.updateAssignmentStatus(owner.id, AssignmentStatus.COMPLETED)
            val result = scheduler.reconcileRemindersOnStartup()
            assertEquals(0, result.overdueCatchUpCount)
            assertEquals(0, result.ensuredActiveWorkCount)
            assertTrue(ReminderNotificationWorker.evaluateReminderForDelivery(row.id, reminders, academic, plans)
                is ReminderDeliveryEvaluation.Suppress)
        }
    }
}
