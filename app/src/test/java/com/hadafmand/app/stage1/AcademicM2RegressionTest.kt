package com.hadafmand.app.stage1

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.storage.AuditActorSource
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.assignments.AssignmentDetailsInput
import com.hadafmand.app.domain.assignments.AssignmentInput
import com.hadafmand.app.domain.assignments.ExamDetailsInput
import com.hadafmand.app.domain.assignments.ExamInput
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import com.hadafmand.app.domain.assistant.AcademicUndoSnapshots
import com.hadafmand.app.domain.assistant.AssistantIntent
import com.hadafmand.app.domain.assistant.AssistantResponse
import com.hadafmand.app.domain.assistant.LocalAssistantUseCase
import com.hadafmand.app.domain.assistant.PendingAssistantAction
import com.hadafmand.app.domain.assistant.ValidatedUndoResult
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.ui.assignments.AssignmentsViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AcademicM2RegressionTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var database: HadafmandDatabase
    private lateinit var repository: AcademicRepository
    private lateinit var useCase: ManageAssignmentsAndExamsUseCase
    private lateinit var assistant: LocalAssistantUseCase
    private lateinit var overlays: CalendarOverlayStore
    private lateinit var audit: OperationAuditStore
    private lateinit var scope: CoroutineScope
    private val engine = JalaliCalendarEngine()
    private val clock = SchoolClock(engine, nowUtcMillisProvider = { 1_764_580_000_000L })
    private val date = 14040911

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback())
            .build()
        repository = AcademicRepository(database, database.subjectDao(), database.classSessionDao(),
            database.assignmentDao(), database.examDao(), database.studySessionDao(), engine, clock)
        val plans = StudyPlanRepository(database, database.studyPlanDao(), database.studySessionDao(), engine, clock)
        val metadata = MetadataRepository(database, database.systemMetadataDao(), database.studentProfileDao(), clock)
        val attachments = AttachmentRepository(database, database.attachmentDao(), database.systemMetadataDao(), clock)
        val reminders = ReminderRepository(database, database.reminderDao(), engine, clock)
        audit = OperationAuditStore(folder.newFolder("audit"))
        overlays = CalendarOverlayStore(folder.newFolder("overlays"), engine)
        val holidays = OfficialHolidayPackManager(context, engine)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = StudyPreferencesRepository(PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "study.preferences_pb")
        })
        useCase = ManageAssignmentsAndExamsUseCase(repository, attachments, reminders, engine, clock, audit)
        val calendar = ManageCalendarUseCase(engine, clock, holidays, overlays, repository, plans)
        val planner = ManageStudyPlanUseCase(plans, repository, metadata, prefs, holidays, overlays, engine, clock, audit)
        val analytics = StudyAnalyticsEngine(repository, plans, metadata, engine, clock)
        assistant = LocalAssistantUseCase(repository, useCase, calendar, planner, analytics, audit, engine, clock)
    }

    @After fun tearDown() {
        scope.cancel()
        database.close()
    }

    @Test fun generalAssignmentEditPreservesCompletionActualMinutesAndDueTime() = runBlocking {
        withContext(Dispatchers.IO) {
            val created = repository.createAssignment(null, "تکلیف", date, "ریاضی", dueMinuteOfDay = 900)
            repository.updateAssignmentStatus(created.id, AssignmentStatus.COMPLETED, 45)
            val before = repository.getAssignmentById(created.id)!!
            val edited = useCase.updateAssignmentDetails(created.id, AssignmentDetailsInput(
                null, "ریاضی", "عنوان جدید", "توضیح جدید", date + 1, AssignmentPriority.HIGH, 60
            ))
            assertEquals(AssignmentStatus.COMPLETED, edited.status)
            assertEquals(before.completedAtUtcMillis, edited.completedAtUtcMillis)
            assertEquals(45, edited.actualMinutes)
            assertEquals(900, edited.dueMinuteOfDay)
            assertEquals("عنوان جدید", edited.title)
            assertEquals(60, edited.estimatedMinutes)
        }
    }

    @Test fun generalExamEditPreservesGradeAndStartTimeIncludingConcurrentGradeUpdate() = runBlocking {
        withContext(Dispatchers.IO) {
            val created = repository.createExam(null, "امتحان", date, "فیزیک", startMinuteOfDay = 480,
                scoreObtained = 18.0, maxScore = 20.0)
            val edit = async { useCase.updateExamDetails(created.id,
                ExamDetailsInput(null, "فیزیک", "امتحان ویرایش‌شده", "فصل دوم", date + 1, 90, ExamType.MIDTERM)) }
            val grade = async { repository.recordExamScore(created.id, 19.0, 20.0) }
            edit.await(); grade.await()
            val after = repository.getExamById(created.id)!!
            assertEquals(19.0, after.scoreObtained!!, 0.0)
            assertEquals(20.0, after.maxScore!!, 0.0)
            assertEquals(480, after.startMinuteOfDay)
            assertEquals(90, after.durationMinutes)
            assertEquals("امتحان ویرایش‌شده", after.title)
        }
    }

    @Test fun undoRejectsStatusGradeDescriptionTimeAndStudySessionChangesAndLegacySnapshots() = runBlocking {
        withContext(Dispatchers.IO) {
            val assignment = useCase.createAssignment(AssignmentInput(null, "ریاضی", "تمرین", dueDateJalali = date),
                AuditActorSource.LOCAL_ASSISTANT)
            val entry = audit.exportAll().first {
                it.operationType == "CREATE_ASSIGNMENT" && it.entityType == "ASSIGNMENT" &&
                    it.entityId == assignment.id
            }
            repository.updateAssignment(assignment.copy(description = "یادداشت دانش‌آموز"))
            assertTrue(assistant.undoAuditEntry(entry.id) is ValidatedUndoResult.ConflictDetected)
            assertNotNull(repository.getAssignmentById(assignment.id))
            val legacy = audit.record("CREATE_ASSIGNMENT", "ASSIGNMENT", assignment.id, "قدیمی", null,
                """{"id":${assignment.id},"title":"تمرین"}""", AuditActorSource.LOCAL_ASSISTANT)
            assertTrue(assistant.undoAuditEntry(legacy.id) is ValidatedUndoResult.ConflictDetected)
            val missing = audit.record("CREATE_ASSIGNMENT", "ASSIGNMENT", assignment.id, "ناقص", null,
                null, AuditActorSource.LOCAL_ASSISTANT)
            assertTrue(assistant.undoAuditEntry(missing.id) is ValidatedUndoResult.ConflictDetected)

            val statusAssignment = useCase.createAssignment(
                AssignmentInput(null, "ریاضی", "وضعیت", dueDateJalali = date),
                AuditActorSource.LOCAL_ASSISTANT
            )
            val statusEntry = audit.exportAll().first {
                it.operationType == "CREATE_ASSIGNMENT" && it.entityType == "ASSIGNMENT" &&
                    it.entityId == statusAssignment.id
            }
            repository.updateAssignmentStatus(statusAssignment.id, AssignmentStatus.COMPLETED, 35)
            assertTrue(assistant.undoAuditEntry(statusEntry.id) is ValidatedUndoResult.ConflictDetected)
            assertEquals(AssignmentStatus.COMPLETED, repository.getAssignmentById(statusAssignment.id)?.status)

            val exam = useCase.createExam(ExamInput(null, "فیزیک", "آزمون", examDateJalali = date),
                AuditActorSource.LOCAL_ASSISTANT)
            val examEntry = audit.exportAll().first {
                it.operationType == "CREATE_EXAM" && it.entityType == "EXAM" &&
                    it.entityId == exam.id
            }
            repository.updateExam(exam.copy(startMinuteOfDay = 600))
            assertTrue(assistant.undoAuditEntry(examEntry.id) is ValidatedUndoResult.ConflictDetected)
            assertNotNull(repository.getExamById(exam.id))

            val gradedExam = useCase.createExam(
                ExamInput(null, "فیزیک", "نمره‌دار", examDateJalali = date, scoreObtained = 18.0, maxScore = 20.0),
                AuditActorSource.LOCAL_ASSISTANT
            )
            val gradeEntry = audit.exportAll().first {
                it.operationType == "CREATE_EXAM" && it.entityType == "EXAM" &&
                    it.entityId == gradedExam.id
            }
            repository.recordExamScore(gradedExam.id, 19.0, 20.0)
            assertTrue(assistant.undoAuditEntry(gradeEntry.id) is ValidatedUndoResult.ConflictDetected)
            assertEquals(19.0, repository.getExamById(gradedExam.id)?.scoreObtained!!, 0.0)

            val session = repository.logStudySession(date, 1000, 61000, 1, subjectNameSnapshot = "عمومی")
            val sessionAudit = audit.record("LOG_STUDY_SESSION", "STUDY_SESSION", session.id, "مطالعه", null,
                AcademicUndoSnapshots.studySession(session), AuditActorSource.LOCAL_ASSISTANT)
            repository.updateStudySession(session.copy(notes = "تغییر بعدی"))
            assertTrue(assistant.undoAuditEntry(sessionAudit.id) is ValidatedUndoResult.ConflictDetected)
        }
    }

    @Test fun completeSnapshotsAllowOneUndoAndHandleControlCharacters() = runBlocking {
        withContext(Dispatchers.IO) {
            val created = useCase.createAssignment(AssignmentInput(null, "ریاضی", "تمرین\n\"الف\"",
                description = "سطر اول\nسطر دوم\t", dueDateJalali = date), AuditActorSource.LOCAL_ASSISTANT)
            val entry = audit.exportAll().first()
            assertTrue(AcademicUndoSnapshots.matches(entry.afterStateJson, AcademicUndoSnapshots.assignment(created)))
            assertTrue(assistant.undoAuditEntry(entry.id) is ValidatedUndoResult.Undone)
            assertNull(repository.getAssignmentById(created.id))
            assertTrue(assistant.undoAuditEntry(entry.id) is ValidatedUndoResult.NotUndoable)
        }
    }

    @Test fun atomicCompareDeleteCannotDeleteAnAlreadyEditedRow() = runBlocking {
        withContext(Dispatchers.IO) {
            val row = repository.createAssignment(null, "تمرین", date, "ریاضی")
            val snapshot = AcademicUndoSnapshots.assignment(row)
            val edit = async { repository.editAssignmentDetails(row.id, null, "ریاضی", "ویرایش", "حفظ شود",
                date, AssignmentPriority.HIGH, null) }
            edit.await()
            val deleted = repository.deleteAssignmentIfUnchanged(row.id) {
                AcademicUndoSnapshots.matches(snapshot, AcademicUndoSnapshots.assignment(it))
            }
            assertFalse(deleted)
            assertEquals("حفظ شود", repository.getAssignmentById(row.id)!!.description)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun viewModelGeneralEditorsPreserveFieldsOutsideTheForms() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val assignment = withContext(Dispatchers.IO) {
            repository.createAssignment(null, "تمرین اولیه", date, "ریاضی", dueMinuteOfDay = 900).also {
                repository.updateAssignmentStatus(it.id, AssignmentStatus.COMPLETED, 45)
            }
        }
        val completedBefore = repository.getAssignmentById(assignment.id)!!
        val exam = withContext(Dispatchers.IO) {
            repository.createExam(null, "آزمون اولیه", date, "فیزیک", startMinuteOfDay = 480,
                scoreObtained = 18.5, maxScore = 20.0)
        }
        val metadata = MetadataRepository(database, database.systemMetadataDao(), database.studentProfileDao(), clock)
        val attachments = AttachmentRepository(database, database.attachmentDao(), database.systemMetadataDao(), clock)
        val reminders = ReminderRepository(database, database.reminderDao(), engine, clock)
        val plans = StudyPlanRepository(database, database.studyPlanDao(), database.studySessionDao(), engine, clock)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val viewModel = AssignmentsViewModel(useCase,
            AttachmentStorageManager(folder.newFolder("vm_attachments"), metadata, attachments),
            ReminderScheduler(context, reminders, repository, plans, clock), engine, clock)
        try {
            viewModel.saveAssignment(assignment.id, null, "ریاضی", "ویرایش فرم تکلیف", "توضیح جدید",
                "1404/09/12", AssignmentPriority.URGENT, 70)
            val assignmentFeedback = withTimeout(10_000L) {
                viewModel.uiState.first { state ->
                    state.errorMessageFa != null || (!state.isBusy && state.statusMessageFa != null &&
                        state.filteredAssignments.any { it.entity.id == assignment.id && it.entity.title == "ویرایش فرم تکلیف" })
                }
            }
            assertNull(assignmentFeedback.errorMessageFa)
            val savedAssignment = repository.getAssignmentById(assignment.id)!!
            assertEquals(AssignmentStatus.COMPLETED, savedAssignment.status)
            assertEquals(completedBefore.completedAtUtcMillis, savedAssignment.completedAtUtcMillis)
            assertEquals(45, savedAssignment.actualMinutes)
            assertEquals(900, savedAssignment.dueMinuteOfDay)
            assertEquals(70, savedAssignment.estimatedMinutes)
            assertEquals(14040912, savedAssignment.dueDateJalali)

            viewModel.dismissMessages()
            viewModel.saveExam(exam.id, null, "فیزیک", "ویرایش فرم امتحان", "فصل تازه",
                "1404/09/13", ExamType.MIDTERM, 90)
            val examFeedback = withTimeout(10_000L) {
                viewModel.uiState.first { state ->
                    state.errorMessageFa != null || (!state.isBusy && state.statusMessageFa != null &&
                        state.filteredExams.any { it.entity.id == exam.id && it.entity.title == "ویرایش فرم امتحان" })
                }
            }
            assertNull(examFeedback.errorMessageFa)
            val savedExam = repository.getExamById(exam.id)!!
            assertEquals(18.5, savedExam.scoreObtained!!, 0.0)
            assertEquals(20.0, savedExam.maxScore!!, 0.0)
            assertEquals(480, savedExam.startMinuteOfDay)
            assertEquals(90, savedExam.durationMinutes)
            assertEquals(14040913, savedExam.examDateJalali)
        } finally {
            viewModel.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun snapshotIntegerNumbersSurviveJsonIntLongRoundTripWithoutPrecisionLoss() {
        val largeTimestamp = 9_007_199_254_740_993L
        val row = com.hadafmand.app.data.local.entity.AssignmentEntity(
            id = 2_147_483_648L, subjectNameSnapshot = "ریاضی", title = "تمرین", dueDateJalali = date,
            estimatedMinutes = 45, createdAtUtcMillis = largeTimestamp, updatedAtUtcMillis = largeTimestamp
        )
        val snapshot = AcademicUndoSnapshots.assignment(row)
        val equivalent = JSONObject(snapshot).apply {
            put("snapshotVersion", 2L)
            put("dueDateJalali", date.toLong())
            put("estimatedMinutes", 45L)
        }.toString()
        assertTrue(AcademicUndoSnapshots.matches(equivalent, snapshot))
        assertEquals(largeTimestamp, JSONObject(equivalent).getLong("createdAtUtcMillis"))
        val changed = JSONObject(equivalent).put("updatedAtUtcMillis", largeTimestamp + 1L).toString()
        assertFalse("Adjacent Long timestamps above 2^53 must remain distinguishable",
            AcademicUndoSnapshots.matches(changed, snapshot))
        assertFalse("Numeric strings must not be accepted as recorded numbers",
            AcademicUndoSnapshots.matches(JSONObject(equivalent).put("id", row.id.toString()).toString(), snapshot))
    }

    @Test fun overlayUndoPreservesFeatureButRejectsChangedOrLegacyOverlays() = runBlocking {
        withContext(Dispatchers.IO) {
            val result = assistant.confirmAndExecute(PendingAssistantAction(
                intent = AssistantIntent.AddSchoolClosure(date, "تعطیلی"), titleFa = "تست", previewDetailsFa = "تست"
            )) as AssistantResponse.ExecutedSuccess
            assertTrue(result.canUndo)
            val added = overlays.getAllOverlays().single()
            overlays.replaceAllOverlaysForRestore(listOf(added.copy(notes = "تغییر بعدی")))
            assertTrue(assistant.undoAuditEntry(result.auditEntryId!!) is ValidatedUndoResult.ConflictDetected)
            assertEquals(1, overlays.getAllOverlays().size)
            val next = assistant.confirmAndExecute(PendingAssistantAction(
                intent = AssistantIntent.AddPersonalFreeDay(date, "استراحت"), titleFa = "تست", previewDetailsFa = "تست"
            )) as AssistantResponse.ExecutedSuccess
            assertTrue(assistant.undoAuditEntry(next.auditEntryId!!) is ValidatedUndoResult.Undone)
            val legacy = audit.record("ADD_SCHOOL_CLOSURE", "CALENDAR_OVERLAY", null, "قدیمی", null,
                added.id, AuditActorSource.LOCAL_ASSISTANT)
            assertTrue(assistant.undoAuditEntry(legacy.id) is ValidatedUndoResult.NotUndoable)
            assertEquals(1, overlays.getAllOverlays().size)
        }
    }
}
