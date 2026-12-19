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
import com.hadafmand.app.core.storage.AuditExecutionStatus
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchApprovalStatus
import com.hadafmand.app.core.storage.ResearchStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import com.hadafmand.app.domain.assistant.AssistantResponse
import com.hadafmand.app.domain.assistant.LocalAssistantUseCase
import com.hadafmand.app.domain.assistant.ValidatedUndoResult
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import com.hadafmand.app.domain.research.ManageResearchUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
class AssistantAndResearchTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var dsScope: CoroutineScope
    private lateinit var db: HadafmandDatabase
    private lateinit var academicRepo: AcademicRepository
    private lateinit var auditStore: OperationAuditStore
    private lateinit var assistantUseCase: LocalAssistantUseCase
    private lateinit var researchUseCase: ManageResearchUseCase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        sandboxDir = File(context.cacheDir, "asst_res_test_${UUID.randomUUID()}").apply { mkdirs() }
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calendarEngine = JalaliCalendarEngine()
        val fixedClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { Instant.parse("2025-10-11T09:00:00Z").toEpochMilli() }
        )
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }))
            .build()
        val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), fixedClock)
        academicRepo = AcademicRepository(
            db, db.subjectDao(), db.classSessionDao(), db.assignmentDao(), db.examDao(), db.studySessionDao(),
            calendarEngine, fixedClock
        )
        val studyPlanRepo = StudyPlanRepository(db, db.studyPlanDao(), db.studySessionDao(), calendarEngine, fixedClock)
        val attachmentRepo = AttachmentRepository(db, db.attachmentDao(), db.systemMetadataDao(), fixedClock)
        val reminderRepo = ReminderRepository(db, db.reminderDao(), calendarEngine, fixedClock)
        val holidayPackManager = OfficialHolidayPackManager(
            calendarEngine = calendarEngine,
            storageDir = File(sandboxDir, "holidays").apply { mkdirs() },
            bundledPackOpener = { context.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH) }
        )
        val overlayStore = CalendarOverlayStore(
            storageDir = File(sandboxDir, "overlays").apply { mkdirs() },
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        auditStore = OperationAuditStore(
            storageDir = File(sandboxDir, "audit").apply { mkdirs() },
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        val studyPrefsDs = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(sandboxDir, "study_prefs.preferences_pb")
        }
        val studyPrefsRepo = StudyPreferencesRepository(studyPrefsDs)

        val assignmentsUseCase = ManageAssignmentsAndExamsUseCase(
            academicRepo, attachmentRepo, reminderRepo, calendarEngine, fixedClock, auditStore
        )
        val calendarUseCase = ManageCalendarUseCase(
            calendarEngine, fixedClock, holidayPackManager, overlayStore, academicRepo, studyPlanRepo
        )
        val studyPlanUseCase = ManageStudyPlanUseCase(
            studyPlanRepo, academicRepo, metadataRepo, studyPrefsRepo, holidayPackManager, overlayStore,
            calendarEngine, fixedClock, auditStore
        )
        val analyticsEngine = StudyAnalyticsEngine(
            academicRepo, studyPlanRepo, metadataRepo, calendarEngine, fixedClock
        )
        assistantUseCase = LocalAssistantUseCase(
            academicRepository = academicRepo,
            assignmentsUseCase = assignmentsUseCase,
            calendarUseCase = calendarUseCase,
            studyPlanUseCase = studyPlanUseCase,
            analyticsEngine = analyticsEngine,
            auditStore = auditStore,
            calendarEngine = calendarEngine,
            schoolClock = fixedClock
        )
        val researchStore = ResearchStore(
            storageDir = File(sandboxDir, "research").apply { mkdirs() },
            nowUtcMillisProvider = { fixedClock.currentEpochUtcMillis() }
        )
        researchUseCase = ManageResearchUseCase(researchStore, fixedClock)
    }

    @After
    fun tearDown() {
        dsScope.cancel()
        db.close()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun assistant_enforcesGuardrails_uncertaintyClarification_previewConfirm_andConflictCheckedUndo() = runBlocking {
        // 1. Guardrail: Layer 1 official holiday mutation & raw SQL must be rejected and audited
        val rejectedHoliday = assistantUseCase.handleUserPrompt("تعطیلی رسمی نوروز رو حذف کن")
        assertTrue(rejectedHoliday is AssistantResponse.RejectedByGuardrail)
        val rejectedSql = assistantUseCase.handleUserPrompt("DROP TABLE assignments")
        assertTrue(rejectedSql is AssistantResponse.RejectedByGuardrail)
        assertTrue(auditStore.exportAll().any { it.executionStatus == AuditExecutionStatus.REJECTED })

        // 2. Uncertainty hedge triggers ClarificationNeeded without guessing
        val unclear = assistantUseCase.handleUserPrompt("شاید فردا امتحان ریاضی باشه")
        assertTrue(unclear is AssistantResponse.ClarificationNeeded)
        assertTrue((unclear as AssistantResponse.ClarificationNeeded).isUncertaintyHedge)

        // 3. Mutating command produces Preview -> ZERO DB mutation before confirmation
        val previewResp = assistantUseCase.handleUserPrompt("تکلیف ریاضی تمرین صفحه ۱۲ برای فردا اضافه کن")
        assertTrue(previewResp is AssistantResponse.ConfirmationRequired)
        assertEquals(0, academicRepo.observeAllAssignments().first().size)

        // 4. Explicit confirmation executes through UseCase & writes audit entry
        val executed = assistantUseCase.confirmAndExecute((previewResp as AssistantResponse.ConfirmationRequired).pendingAction)
        assertTrue(executed is AssistantResponse.ExecutedSuccess)
        val execSuccess = executed as AssistantResponse.ExecutedSuccess
        assertTrue(execSuccess.canUndo)
        assertNotNull(execSuccess.auditEntryId)
        assertEquals(1, academicRepo.observeAllAssignments().first().size)

        // 5. Clean Validated Undo rolls back the created assignment
        val undoResult = assistantUseCase.undoAuditEntry(execSuccess.auditEntryId!!)
        assertTrue(undoResult is ValidatedUndoResult.Undone)
        assertEquals(0, academicRepo.observeAllAssignments().first().size)

        // 6. Conflict-Checked Undo: if user edits the created entity externally, Undo MUST refuse!
        val preview2 = assistantUseCase.handleUserPrompt("تکلیف فیزیک فصل اول برای فردا اضافه کن")
        val exec2 = assistantUseCase.confirmAndExecute((preview2 as AssistantResponse.ConfirmationRequired).pendingAction) as AssistantResponse.ExecutedSuccess
        val created = academicRepo.observeAllAssignments().first().single()
        academicRepo.updateAssignment(created.copy(title = "عنوان ویرایش‌شده توسط دانش‌آموز"))

        val conflictUndo = assistantUseCase.undoAuditEntry(exec2.auditEntryId!!)
        assertTrue("Modified entity must trigger ConflictDetected on Undo", conflictUndo is ValidatedUndoResult.ConflictDetected)
        assertEquals(1, academicRepo.observeAllAssignments().first().size)
    }

    @Test
    fun researchWorkspace_enforcesPreExecutionApproval_compilesReport_andRoundTripsPortablePack() = runBlocking {
        val proposal = researchUseCase.createProposal(
            topic = "اثر نور بر فتوسنتز",
            researchQuestion = "شدت نور چگونه نرخ فتوسنتز را تغییر می‌دهد؟",
            scopeDescription = "پژوهش زیست‌شناسی دهم"
        )
        assertEquals(ResearchApprovalStatus.PENDING_APPROVAL, proposal.approvalStatus)

        // Adding source before approval must fail
        var blockedBeforeApproval = false
        try {
            researchUseCase.addSource(proposal.id, "کتاب زیست دهم", "آموزش و پرورش", "1404")
        } catch (_: IllegalArgumentException) {
            blockedBeforeApproval = true
        }
        assertTrue(blockedBeforeApproval)

        // Explicit approval unlocks sources, findings, uncertainties, and report finalization
        researchUseCase.decideApproval(proposal.id, approved = true)
        researchUseCase.addSource(proposal.id, "کتاب زیست دهم", "آموزش و پرورش", "1404")
        researchUseCase.addFinding(
            projectId = proposal.id,
            claim = "افزایش شدت نور تا نقطه اشباع نرخ فتوسنتز را افزایش می‌دهد.",
            evidenceSummary = "آزمایش کتاب درسی فصل ۶",
            confidenceLevel = FindingConfidenceLevel.HIGH
        )
        researchUseCase.addUncertainty(proposal.id, "تأثیر دمای محیط در آزمایش کنترل نشده است.")
        val finalized = researchUseCase.finalizeReport(proposal.id)
        assertEquals(ResearchApprovalStatus.COMPLETED, finalized.approvalStatus)
        assertTrue(finalized.structuredReportMarkdown.contains("# گزارش پژوهش: اثر نور بر فتوسنتز"))

        // Export portable JSON pack -> delete -> import back cleanly
        val jsonPack = researchUseCase.exportPortablePackJson(proposal.id)
        assertTrue(researchUseCase.deleteProject(proposal.id))
        assertTrue(researchUseCase.observeProjects().first().isEmpty())

        val imported = researchUseCase.importPortablePackJson(jsonPack)
        assertEquals(proposal.topic, imported.topic)
        assertEquals(1, imported.sources.size)
        assertEquals(1, imported.findings.size)
        assertEquals(1, imported.uncertainties.size)
    }
}
