package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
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
class AttachmentRepositoryValidationTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var database: HadafmandDatabase
    private lateinit var academicRepository: AcademicRepository
    private lateinit var studyPlanRepository: StudyPlanRepository
    private lateinit var attachmentRepository: AttachmentRepository
    private var fakeNowMillis = 1_750_000_000_000L
    private val activeGenId = "9f12c4a8-generation-token"
    private val validSha = "0123456789abcdef".repeat(4)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calendarEngine = JalaliCalendarEngine()
        val schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fakeNowMillis }
        )
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { fakeNowMillis },
                    generationIdProvider = { activeGenId }
                )
            )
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
        attachmentRepository = AttachmentRepository(
            database = database,
            attachmentDao = database.attachmentDao(),
            systemMetadataDao = database.systemMetadataDao(),
            schoolClock = schoolClock
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun registerAttachment_rejectsTraversalNestedDirsAbsolutePathsAndGenerationIds() = runTest {
        val assignment = academicRepository.createAssignment(
            subjectId = null,
            subjectNameSnapshot = "فیزیک",
            title = "جزوه",
            dueDateJalali = 14040710
        )

        val forbiddenPaths = listOf(
            "",
            "   ",
            "note.pdf",
            "/attachments/note.pdf",
            "../note.pdf",
            "attachments/../secret.pdf",
            "attachments/..hidden.pdf",
            "attachments/.hidden.pdf",
            "attachments/subdir/note.pdf",
            "attachments/gen_1/note.pdf",
            "attachments/gen_initial_note.pdf",
            "attachments/generation_2_photo.jpg",
            "attachments/${activeGenId}_file.pdf",
            "attachments\\note.pdf",
            "attachments/note with spaces.pdf"
        )

        for (badPath in forbiddenPaths) {
            try {
                attachmentRepository.registerAttachment(
                    relativeFilePath = badPath,
                    mimeType = "application/pdf",
                    fileSizeBytes = 1024L,
                    sha256Hex = validSha,
                    assignmentId = assignment.id
                )
                fail("Expected IllegalArgumentException for forbidden attachment path '$badPath'")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }

        // Invalid SHA-256 and negative file size must also be rejected
        try {
            attachmentRepository.registerAttachment(
                relativeFilePath = "attachments/valid_doc.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 1024L,
                sha256Hex = "not-a-sha256",
                assignmentId = assignment.id
            )
            fail("Expected IllegalArgumentException for invalid sha256Hex")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun referenceCountingLifecycleTransitionsAndOrphanHandling_workAcrossAllFourOwners() = runTest {
        val subject = academicRepository.createSubject(title = "هندسه", colorHex = "#00ACC1")
        val classSession = academicRepository.createClassSession(
            subjectId = subject.id,
            weekdayIndex = 1,
            startMinuteOfDay = 480,
            endMinuteOfDay = 540
        )
        val assignment = academicRepository.createAssignment(
            subjectId = subject.id,
            title = "تمرین هندسه",
            dueDateJalali = 14040712
        )
        val exam = academicRepository.createExam(
            subjectId = subject.id,
            title = "آزمون هندسه",
            examDateJalali = 14040722
        )
        val plan = studyPlanRepository.createPlanVersion(
            planDateJalali = 14040711,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(PlanItemDraft("مطالعه هندسه", 900, 60, 0, subjectId = subject.id))
        )

        val sharedPath = "attachments/geometry_formula_sheet.pdf"
        val a1 = attachmentRepository.registerAttachment(
            relativeFilePath = sharedPath,
            mimeType = "application/pdf",
            fileSizeBytes = 12_345L,
            sha256Hex = validSha,
            assignmentId = assignment.id
        )
        val a2 = attachmentRepository.registerAttachment(
            relativeFilePath = sharedPath,
            mimeType = "application/pdf",
            fileSizeBytes = 12_345L,
            sha256Hex = validSha,
            examId = exam.id
        )
        val a3 = attachmentRepository.registerAttachment(
            relativeFilePath = "attachments/class_board_01.png",
            mimeType = "image/png",
            fileSizeBytes = 9_000L,
            sha256Hex = validSha,
            classSessionId = classSession.id
        )
        val a4 = attachmentRepository.registerAttachment(
            relativeFilePath = "attachments/plan_checklist.pdf",
            mimeType = "application/pdf",
            fileSizeBytes = 4_500L,
            sha256Hex = validSha,
            studyPlanId = plan.plan.id
        )

        assertEquals(1, attachmentRepository.observeAttachmentsForAssignment(assignment.id).first().size)
        assertEquals(1, attachmentRepository.observeAttachmentsForExam(exam.id).first().size)
        assertEquals(1, attachmentRepository.observeAttachmentsForClassSession(classSession.id).first().size)
        assertEquals(1, attachmentRepository.observeAttachmentsForStudyPlan(plan.plan.id).first().size)
        assertEquals(2, attachmentRepository.countAllReferencesForPath(sharedPath))
        assertEquals(2, attachmentRepository.countActiveReferencesForPath(sharedPath))

        // Transition a2 to MISSING_FILE -> active reference count drops to 1 while total stays 2
        fakeNowMillis += 2_000L
        assertTrue(attachmentRepository.updateLifecycleState(a2.id, AttachmentLifecycleState.MISSING_FILE))
        assertEquals(1, attachmentRepository.countActiveReferencesForPath(sharedPath))
        assertEquals(2, attachmentRepository.countAllReferencesForPath(sharedPath))
        assertEquals(
            1,
            attachmentRepository.observeAttachmentsByLifecycleState(AttachmentLifecycleState.MISSING_FILE).first().size
        )

        // Delete assignment -> a1 is atomically transitioned to 0 owners + PENDING_DELETE by SQLite trigger
        assertTrue(academicRepository.deleteAssignment(assignment.id))
        val reloadedA1 = attachmentRepository.getAttachmentById(a1.id)!!
        assertNull(reloadedA1.assignmentId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, reloadedA1.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath(sharedPath))

        val orphans = attachmentRepository.getOrphanedAttachments()
        assertEquals(listOf(a1.id), orphans.map { it.id })

        // Backfill helper is safely idempotent since trigger already transitioned a1 to PENDING_DELETE
        fakeNowMillis += 3_000L
        assertEquals(0, attachmentRepository.markOrphanedAttachmentsPendingDelete())
        assertEquals(
            AttachmentLifecycleState.PENDING_DELETE,
            attachmentRepository.getAttachmentById(a1.id)?.lifecycleState
        )
        assertEquals(0, attachmentRepository.countActiveReferencesForPath(sharedPath))
        assertEquals(a3.id, attachmentRepository.getAttachmentById(a3.id)?.id)
        assertEquals(a4.id, attachmentRepository.getAttachmentById(a4.id)?.id)
    }
}
