package com.hadafmand.app

import org.junit.Rule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemindersAndAttachmentsTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var db: HadafmandDatabase
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var schoolClock: SchoolClock
    private lateinit var metadataRepo: MetadataRepository
    private lateinit var academicRepo: AcademicRepository
    private lateinit var studyPlanRepo: StudyPlanRepository
    private lateinit var reminderRepo: ReminderRepository
    private lateinit var attachmentRepo: AttachmentRepository
    private lateinit var reminderScheduler: ReminderScheduler
    private lateinit var attachmentStorage: AttachmentStorageManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        sandboxDir = File(context.cacheDir, "rem_att_test_${UUID.randomUUID()}").apply { mkdirs() }
        calendarEngine = JalaliCalendarEngine()
        val fixedInstant = Instant.parse("2025-10-09T09:00:00Z")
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
        reminderRepo = ReminderRepository(db, db.reminderDao(), calendarEngine, schoolClock)
        attachmentRepo = AttachmentRepository(db, db.attachmentDao(), db.systemMetadataDao(), schoolClock)
        reminderScheduler = ReminderScheduler(
            context = context,
            reminderRepository = reminderRepo,
            academicRepository = academicRepo,
            studyPlanRepository = studyPlanRepo,
            schoolClock = schoolClock
        )
        attachmentStorage = AttachmentStorageManager(
            filesRootDir = sandboxDir,
            metadataRepository = metadataRepo,
            attachmentRepository = attachmentRepo,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    @After
    fun tearDown() {
        db.close()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun reminderLifecycle_fourStepCancelAndStartupReconciliationPreventGhostWork() = runBlocking {
        val math = academicRepo.createSubject(title = "ریاضی", colorHex = "#1E88E5")
        val dueDate = schoolClock.todayJalaliDateInt()
        val assignment = academicRepo.createAssignment(
            subjectId = math.id,
            title = "حل تمرین",
            dueDateJalali = dueDate
        )

        val triggerUtc = schoolClock.currentEpochUtcMillis() + 3_600_000L
        val scheduled = reminderScheduler.scheduleReminder(
            title = "یادآور تمرین",
            triggerDateJalali = dueDate,
            triggerAtUtcMillis = triggerUtc,
            assignmentId = assignment.id
        )

        val wm = WorkManager.getInstance(context)
        val enqueuedInfos = wm.getWorkInfosForUniqueWork(scheduled.workRequestName).get()
        assertTrue(enqueuedInfos.any { it.state == WorkInfo.State.ENQUEUED })

        // Simulate completing the assignment WITHOUT cancelling WorkManager directly (crash window)
        academicRepo.updateAssignmentStatus(assignment.id, AssignmentStatus.COMPLETED)

        // Step 4 startup reconciliation must cancel the obsolete WorkManager job
        val report = reminderScheduler.reconcileRemindersOnStartup()
        assertTrue(report.cancelledWorkCount >= 1)

        val infosAfterReconcile = wm.getWorkInfosForUniqueWork(scheduled.workRequestName).get()
        assertTrue(infosAfterReconcile.all { it.state == WorkInfo.State.CANCELLED })

        // Deleting an assignment triggers BEFORE DELETE -> pendingWorkCancel=1 & owner=NULL; reconcile deletes stale row
        val assignment2 = academicRepo.createAssignment(subjectId = math.id, title = "تکلیف ۲", dueDateJalali = dueDate)
        val rem2 = reminderScheduler.scheduleReminder("یادآور ۲", dueDate, triggerUtc + 60_000L, assignmentId = assignment2.id)
        academicRepo.deleteAssignment(assignment2.id)
        val report2 = reminderScheduler.reconcileRemindersOnStartup()
        assertTrue(report2.deletedStaleRemindersCount >= 1)
        assertTrue(reminderRepo.getReminderById(rem2.id) == null)
    }

    @Test
    fun attachmentStorage_validatesMagicBytes_usesGenerationNeutralPath_andProtectsSharedFilesInGc() = runBlocking {
        val math = academicRepo.createSubject(title = "ریاضی", colorHex = "#1E88E5")
        val today = schoolClock.todayJalaliDateInt()
        val asg1 = academicRepo.createAssignment(subjectId = math.id, title = "تکلیف ۱", dueDateJalali = today)
        val asg2 = academicRepo.createAssignment(subjectId = math.id, title = "تکلیف ۲", dueDateJalali = today)

        // Reject spoofed plain-text claiming image/jpeg
        var rejectedSpoof = false
        try {
            attachmentStorage.importFromStream(
                inputStream = ByteArrayInputStream("NOT_A_REAL_JPEG".toByteArray()),
                declaredMimeType = "image/jpeg",
                assignmentId = asg1.id
            )
        } catch (_: IllegalArgumentException) {
            rejectedSpoof = true
        }
        assertTrue("Spoofed file must be rejected by magic bytes check", rejectedSpoof)

        // Valid minimal PDF magic bytes
        val pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n".toByteArray()
        val saved = attachmentStorage.importFromStream(
            inputStream = ByteArrayInputStream(pdfBytes),
            declaredMimeType = "application/pdf",
            assignmentId = asg1.id
        )
        assertTrue(saved.relativeFilePath.startsWith(AttachmentEntity.REQUIRED_RELATIVE_PREFIX))
        val physicalFile = attachmentStorage.resolveAttachmentFile(saved.relativeFilePath)
        assertTrue(physicalFile.exists())

        // Register a second ACTIVE record sharing the exact same relativeFilePath on asg2
        val sharedRecord = attachmentRepo.registerAttachment(
            relativeFilePath = saved.relativeFilePath,
            mimeType = saved.mimeType,
            fileSizeBytes = saved.fileSizeBytes,
            sha256Hex = saved.sha256Hex,
            assignmentId = asg2.id
        )

        // Deleting asg1 triggers BEFORE DELETE marking saved -> PENDING_DELETE (owner=NULL)
        academicRepo.deleteAssignment(asg1.id)

        // GC must delete the PENDING_DELETE row but MUST NOT delete the shared physical file!
        val gcReport = attachmentStorage.runIdempotentGarbageCollection()
        assertEquals(1, gcReport.deletedPendingRecords)
        assertEquals(1, gcReport.preservedSharedFiles)
        assertEquals(0, gcReport.deletedPhysicalFiles)
        assertTrue("Shared physical file MUST remain on disk while another ACTIVE row references it", physicalFile.exists())

        // If physical file is externally lost while ACTIVE, GC marks record MISSING_FILE
        assertTrue(physicalFile.delete())
        val gcMissing = attachmentStorage.runIdempotentGarbageCollection()
        assertEquals(1, gcMissing.markedMissingFiles)
        val updatedShared = attachmentRepo.getAttachmentById(sharedRecord.id)!!
        assertEquals(AttachmentLifecycleState.MISSING_FILE, updatedShared.lifecycleState)
        assertFalse(attachmentRepo.observeAllAttachments().first().isEmpty())
    }
}
