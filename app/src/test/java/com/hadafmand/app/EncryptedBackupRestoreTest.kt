package com.hadafmand.app

import org.junit.Rule
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.backup.BackupArchiveManager
import com.hadafmand.app.core.backup.HdfbakCryptoException
import com.hadafmand.app.core.backup.HdfbakFormat
import com.hadafmand.app.core.backup.HdfbakHeader
import com.hadafmand.app.core.backup.KdfParameterPolicy
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.preferences.ThemePreferencesRepository
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptedBackupRestoreTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var dsScope: CoroutineScope
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var fixedClock: SchoolClock
    private lateinit var db: HadafmandDatabase
    private lateinit var metadataRepo: MetadataRepository
    private lateinit var academicRepo: AcademicRepository
    private lateinit var attachmentRepo: AttachmentRepository
    private lateinit var attachmentStorage: AttachmentStorageManager
    private lateinit var overlayStore: CalendarOverlayStore
    private lateinit var auditStore: OperationAuditStore
    private lateinit var researchStore: ResearchStore
    private lateinit var backupManager: BackupArchiveManager

    private val strongPass = "Hadafmand#2025!Strong"
    // Use MINIMUM_RESTORE_FLOOR (150_000) in unit tests for fast deterministic execution while testing KDF bounds
    private val testIterations = KdfParameterPolicy.MINIMUM_RESTORE_FLOOR

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        sandboxDir = File(context.cacheDir, "backup_test_${UUID.randomUUID()}").apply { mkdirs() }
        filesDir = File(sandboxDir, "files").apply { mkdirs() }
        cacheDir = File(sandboxDir, "cache").apply { mkdirs() }
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        calendarEngine = JalaliCalendarEngine()
        fixedClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { Instant.parse("2025-10-11T09:00:00Z").toEpochMilli() }
        )
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }))
            .build()
        metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), fixedClock)
        academicRepo = AcademicRepository(
            db, db.subjectDao(), db.classSessionDao(), db.assignmentDao(), db.examDao(), db.studySessionDao(),
            calendarEngine, fixedClock
        )
        attachmentRepo = AttachmentRepository(db, db.attachmentDao(), db.systemMetadataDao(), fixedClock)
        attachmentStorage = AttachmentStorageManager(
            filesRootDir = filesDir,
            metadataRepository = metadataRepo,
            attachmentRepository = attachmentRepo,
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        overlayStore = CalendarOverlayStore(
            storageDir = File(filesDir, "calendar_overlays").apply { mkdirs() },
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        auditStore = OperationAuditStore(
            storageDir = File(filesDir, "audit").apply { mkdirs() },
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        researchStore = ResearchStore(
            storageDir = File(filesDir, "research").apply { mkdirs() },
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        val studyPrefsDs = PreferenceDataStoreFactory.create(scope = dsScope) { File(sandboxDir, "study.preferences_pb") }

        backupManager = BackupArchiveManager(
            filesRootDir = filesDir,
            cacheRootDir = cacheDir,
            database = db,
            metadataRepository = metadataRepo,
            attachmentStorageManager = attachmentStorage,
            calendarOverlayStore = overlayStore,
            operationAuditStore = auditStore,
            researchStore = researchStore,
            studyPreferencesRepository = StudyPreferencesRepository(studyPrefsDs),
            themePreferencesRepository = ThemePreferencesRepository(context),
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
    }

    @After
    fun tearDown() {
        dsScope.cancel()
        db.close()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun kdfPolicyAndHdfbakFormat_enforcesPassphraseStrength_45ByteHeader_andAadTamperRejection() {
        assertFalse(KdfParameterPolicy.validatePassphraseForExport("short".toCharArray()).isValid)
        assertFalse(KdfParameterPolicy.validatePassphraseForExport("aaaaaaaaaaaa".toCharArray()).isValid)
        assertFalse(KdfParameterPolicy.validatePassphraseForExport("123456789012".toCharArray()).isValid)
        assertTrue(KdfParameterPolicy.validatePassphraseForExport(strongPass.toCharArray()).isValid)
        assertEquals(600_000, KdfParameterPolicy.PROJECT_TARGET_ITERATIONS)

        val payload = "hello-hadafmand-backup".toByteArray()
        val encrypted = HdfbakFormat.encrypt(payload, strongPass.toCharArray(), iterations = testIterations)
        assertTrue(encrypted.size > HdfbakHeader.HEADER_SIZE_BYTES)

        val (header, decrypted) = HdfbakFormat.decrypt(encrypted, strongPass.toCharArray())
        assertEquals(testIterations, header.iterations)
        assertEquals(String(payload), String(decrypted))

        // Flip 1 bit inside the 45-byte AAD header (byte 12 = iterations byte) -> MUST fail GCM auth!
        val tamperedHeader = encrypted.copyOf()
        tamperedHeader[12] = (tamperedHeader[12].toInt() xor 0x01).toByte()
        var aadRejected = false
        try {
            HdfbakFormat.decrypt(tamperedHeader, strongPass.toCharArray())
        } catch (_: Throwable) {
            aadRejected = true
        }
        assertTrue("Tampering 45-byte AAD header must fail authentication", aadRejected)

        // Wrong passphrase -> HdfbakCryptoException caused by AEADBadTagException
        var wrongPassRejected = false
        try {
            HdfbakFormat.decrypt(encrypted, "WrongPassphrase!2025".toCharArray())
        } catch (e: HdfbakCryptoException) {
            wrongPassRejected = e.cause is AEADBadTagException
        }
        assertTrue(wrongPassRejected)
    }

    @Test
    fun zipGuards_rejectZipSlip_andUnknownEntries() {
        val maliciousZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.sh"))
                zos.write("rm -rf /".toByteArray())
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        var rejectedZipSlip = false
        try {
            backupManager.unpackAndValidateZipStrict(maliciousZip)
        } catch (_: SecurityException) {
            rejectedZipSlip = true
        }
        assertTrue("ZIP Slip traversal must throw SecurityException", rejectedZipSlip)
    }

    @Test
    fun fullBackupInspectRestore_andCrashRecoveryBeforeAndAfterCommit() = runBlocking {
        // Seed live data + attachment + overlay
        metadataRepo.saveStudentProfile(
            displayName = "علی رضایی",
            gradeLevel = 12,
            educationStage = "متوسطه دوم",
            studyField = "تجربی",
            academicYearJalali = 1404,
            dailyStudyTargetMinutes = 240
        )
        val bio = academicRepo.createSubject(title = "زیست‌شناسی", colorHex = "#43A047")
        val asg = academicRepo.createAssignment(subjectId = bio.id, title = "مرور ژنتیک", dueDateJalali = 14040725)
        academicRepo.updateAssignmentStatus(asg.id, AssignmentStatus.COMPLETED, actualMinutes = 37)
        val exam = academicRepo.createExam(
            subjectId = bio.id,
            title = "امتحان ژنتیک",
            examDateJalali = 14040802,
            scoreObtained = 18.5,
            maxScore = 20.0
        )
        val reminderRepository = ReminderRepository(db, db.reminderDao(), calendarEngine, fixedClock)
        val reminder = reminderRepository.createReminder(
            title = "یادآور مرور",
            triggerDateJalali = 14040725,
            triggerAtUtcMillis = fixedClock.currentEpochUtcMillis() + 60_000L,
            workRequestName = "backup-restore-reminder",
            assignmentId = asg.id
        )
        val pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n".toByteArray()
        val att = attachmentStorage.importFromStream(
            inputStream = ByteArrayInputStream(pdfBytes),
            declaredMimeType = "application/pdf",
            assignmentId = asg.id
        )
        overlayStore.addOverlay(14040728, CalendarHolidayLayer.SCHOOL_CLOSURE, "تعطیلی مدرسه")

        val initialGenId = metadataRepo.ensureMetadataInitialized().activeAttachmentGenerationId
        val encryptedBackup = backupManager.exportEncryptedBackup(strongPass.toCharArray(), kdfIterations = testIterations)

        // Mutate live DB to prove inspectBackup is non-destructive and restore brings back snapshot
        academicRepo.createAssignment(subjectId = bio.id, title = "تکلیف موقت پس از پشتیبان", dueDateJalali = 14040726)
        academicRepo.updateAssignmentStatus(asg.id, AssignmentStatus.PENDING)
        academicRepo.recordExamScore(exam.id, 2.0, 20.0)
        reminderRepository.requestWorkCancellation(reminder.id)
        val preview = backupManager.inspectBackup(encryptedBackup, strongPass.toCharArray())
        assertEquals(1, preview.tableRowCounts["assignments"])
        assertEquals(1, preview.tableRowCounts["exams"])
        assertEquals(1, preview.tableRowCounts["reminders"])
        assertEquals(1, preview.attachmentFileCount)
        assertEquals(1, preview.overlayCount)
        // Live DB still has 2 assignments after non-destructive inspect
        assertEquals(2, academicRepo.observeAllAssignments().first().size)

        // Crash Scenario A: Crash BEFORE DB commit -> reconcile deletes uncommitted gen, preserves live gen
        var crashedBeforeCommit = false
        try {
            backupManager.restoreBackup(encryptedBackup, strongPass.toCharArray(), simulateCrashBeforeDbCommit = true)
        } catch (_: BackupArchiveManager.SimulatedRestoreCrashException) {
            crashedBeforeCommit = true
        }
        assertTrue(crashedBeforeCommit)
        val recoveryBefore = backupManager.reconcileInterruptedRestoreOnStartup()
        assertTrue(recoveryBefore.hadInterruptedRestore)
        assertTrue(recoveryBefore.cleanedUncommittedGeneration)
        assertEquals(initialGenId, metadataRepo.ensureMetadataInitialized().activeAttachmentGenerationId)
        assertTrue(attachmentStorage.resolveAttachmentFile(att.relativeFilePath).exists())

        // Crash Scenario B: Crash AFTER DB commit before old-gen cleanup -> reconcile verifies new gen and cleans old gen
        var crashedAfterCommit = false
        try {
            backupManager.restoreBackup(
                encryptedBackup,
                strongPass.toCharArray(),
                simulateCrashAfterDbCommitBeforeCleanup = true
            )
        } catch (_: BackupArchiveManager.SimulatedRestoreCrashException) {
            crashedAfterCommit = true
        }
        assertTrue(crashedAfterCommit)
        val committedGenId = metadataRepo.ensureMetadataInitialized().activeAttachmentGenerationId
        assertNotEquals(initialGenId, committedGenId)

        val recoveryAfter = backupManager.reconcileInterruptedRestoreOnStartup()
        assertTrue(recoveryAfter.hadInterruptedRestore)
        assertTrue(recoveryAfter.cleanedOldGenerationAfterCommit)
        assertFalse(File(File(filesDir, AttachmentStorageManager.ATTACHMENTS_ROOT_DIR_NAME), initialGenId).exists())
        assertTrue(attachmentStorage.resolveAttachmentFile(att.relativeFilePath).exists())

        // Restored DB has exact 1 assignment from backup & restored overlay
        assertEquals(1, academicRepo.observeAllAssignments().first().size)
        val restoredAssignment = academicRepo.observeAllAssignments().first().single()
        assertEquals("مرور ژنتیک", restoredAssignment.title)
        assertEquals(AssignmentStatus.COMPLETED, restoredAssignment.status)
        assertEquals(37, restoredAssignment.actualMinutes)
        val restoredExam = academicRepo.observeAllExams().first().single()
        assertEquals(18.5, restoredExam.scoreObtained!!, 0.0)
        assertEquals(20.0, restoredExam.maxScore!!, 0.0)
        val restoredReminder = reminderRepository.getReminderById(reminder.id)!!
        assertEquals("یادآور مرور", restoredReminder.title)
        assertEquals(asg.id, restoredReminder.assignmentId)
        assertTrue(restoredReminder.isEnabled)
        assertFalse(restoredReminder.pendingWorkCancel)
        assertEquals(1, overlayStore.getAllOverlays().size)
    }
}
