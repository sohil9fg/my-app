package com.hadafmand.app.subjects

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.profile.StudentProfileSnapshot
import com.hadafmand.app.domain.subject.ManageSubjectsUseCase
import com.hadafmand.app.domain.subject.SubjectOperationResult
import com.hadafmand.app.ui.navigation.HadafmandAppShell
import com.hadafmand.app.ui.navigation.HadafmandDestination
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.profile.ProfileLoadStatus
import com.hadafmand.app.ui.profile.ProfileUiState
import com.hadafmand.app.ui.screens.ProfileCallbacks
import com.hadafmand.app.ui.screens.SubjectsCallbacks
import com.hadafmand.app.ui.screens.SubjectsScreen
import com.hadafmand.app.ui.subjects.SubjectEditorMode
import com.hadafmand.app.ui.subjects.SubjectFilterTab
import com.hadafmand.app.ui.subjects.SubjectFormInput
import com.hadafmand.app.ui.subjects.SubjectSortOption
import com.hadafmand.app.ui.subjects.SubjectValidation
import com.hadafmand.app.ui.subjects.SubjectViewModel
import com.hadafmand.app.ui.subjects.SubjectsLoadStatus
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3 Sub-phase D comprehensive test suite for Student Subject Management using real SQLite
 * via Robolectric, [AcademicRepository], [ManageSubjectsUseCase], [SubjectViewModel], and
 * Jetpack Compose UI ([SubjectsScreen] & [HadafmandAppShell]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubjectManagementTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private val calendarEngine = JalaliCalendarEngine()
    private val dbNamesToCleanup = mutableListOf<String>()
    private var fakeNowUtcMillis = 1_762_000_000_000L // Aban 1404

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        dbNamesToCleanup.forEach { name -> context.deleteDatabase(name) }
        dbNamesToCleanup.clear()
    }

    private fun openPersistentTestDb(
        dbName: String = "hadafmand_subjects_${UUID.randomUUID()}.db",
        clockProvider: () -> Long = { fakeNowUtcMillis }
    ): HadafmandDatabase {
        dbNamesToCleanup += dbName
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = clockProvider
                )
            )
            .build()
    }

    private fun createAcademicRepository(
        db: HadafmandDatabase,
        clockProvider: () -> Long = { fakeNowUtcMillis }
    ): AcademicRepository {
        val clock = SchoolClock(calendarEngine = calendarEngine, nowUtcMillisProvider = clockProvider)
        return AcademicRepository(
            database = db,
            subjectDao = db.subjectDao(),
            classSessionDao = db.classSessionDao(),
            assignmentDao = db.assignmentDao(),
            examDao = db.examDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = clock
        )
    }

    private fun createStudyPlanRepository(
        db: HadafmandDatabase,
        clockProvider: () -> Long = { fakeNowUtcMillis }
    ): StudyPlanRepository {
        val clock = SchoolClock(calendarEngine = calendarEngine, nowUtcMillisProvider = clockProvider)
        return StudyPlanRepository(
            database = db,
            studyPlanDao = db.studyPlanDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = clock
        )
    }

    private fun buildSubjectsCallbacks(vm: SubjectViewModel): SubjectsCallbacks = SubjectsCallbacks(
        onFilterSelected = vm::onFilterSelected,
        onSearchQueryChanged = vm::onSearchQueryChanged,
        onClearSearch = vm::onClearSearch,
        onSortOptionSelected = vm::onSortOptionSelected,
        onOpenSubjectDetail = vm::onOpenSubjectDetail,
        onCloseSubjectDetail = vm::onCloseSubjectDetail,
        onStartCreateSubject = vm::onStartCreateSubject,
        onStartEditSubject = vm::onStartEditSubject,
        onCancelEditor = vm::onCancelEditor,
        onTitleChanged = vm::onTitleChanged,
        onColorSelected = vm::onColorSelected,
        onTeacherNameChanged = vm::onTeacherNameChanged,
        onImportanceWeightSelected = vm::onImportanceWeightSelected,
        onDifficultyLevelSelected = vm::onDifficultyLevelSelected,
        onSaveSubject = vm::onSaveSubject,
        onArchiveSubject = vm::onArchiveSubject,
        onUnarchiveSubject = vm::onUnarchiveSubject,
        onDismissFeedback = vm::onDismissFeedback,
        onRetryLoad = vm::onRetryLoad
    )

    private fun waitForCondition(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(15L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Condition was not satisfied within ${timeoutMillis}ms", predicate())
    }

    // Tests 1, 2, 3: Valid creation, blank/whitespace/NBSP title rejection, >256 char rejection, exact 256 allowed
    @Test
    fun createSubject_validatesTitleBoundsAndBlankInputs_andPersistsValidSubject() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)

            // Reject empty, spaces, tabs, NBSP
            val blankInputs = listOf("", "   ", "\t\n\r", "\u00A0\u00A0", " \u00A0\t ")
            blankInputs.forEach { badTitle ->
                val result = useCase.createSubject(SubjectFormInput(title = badTitle))
                assertTrue("Expected ValidationFailure for '$badTitle'", result is SubjectOperationResult.ValidationFailure)
                assertNotNull((result as SubjectOperationResult.ValidationFailure).fieldErrors.titleError)
            }

            // Reject title > SubjectEntity.MAX_TITLE_LENGTH (256)
            val tooLongTitle = "ر".repeat(SubjectEntity.MAX_TITLE_LENGTH + 1)
            val overMaxResult = useCase.createSubject(SubjectFormInput(title = tooLongTitle))
            assertTrue(overMaxResult is SubjectOperationResult.ValidationFailure)
            assertNotNull((overMaxResult as SubjectOperationResult.ValidationFailure).fieldErrors.titleError)

            // Reject invalid hex color & out-of-range weight/difficulty
            val badColorResult = useCase.createSubject(
                SubjectFormInput(title = "فیزیک", colorHex = "NOT-A-COLOR")
            )
            assertTrue(badColorResult is SubjectOperationResult.ValidationFailure)
            assertNotNull((badColorResult as SubjectOperationResult.ValidationFailure).fieldErrors.colorError)

            val badWeightResult = useCase.createSubject(
                SubjectFormInput(title = "فیزیک", importanceWeight = 6, difficultyLevel = 0)
            )
            assertTrue(badWeightResult is SubjectOperationResult.ValidationFailure)
            val ratingErrors = (badWeightResult as SubjectOperationResult.ValidationFailure).fieldErrors
            assertNotNull(ratingErrors.importanceWeightError)
            assertNotNull(ratingErrors.difficultyLevelError)

            // Valid subject with all fields persists accurately
            val validResult = useCase.createSubject(
                SubjectFormInput(
                    title = "  حسابان دوازدهم  ",
                    colorHex = "#d81b60",
                    teacherName = "  استاد رحیمی  ",
                    importanceWeight = 5,
                    difficultyLevel = 4
                )
            )
            assertTrue("Expected Success, got $validResult", validResult is SubjectOperationResult.Success)
            val saved = (validResult as SubjectOperationResult.Success).data
            assertTrue(saved.id > 0L)
            assertEquals("حسابان دوازدهم", saved.title)
            assertEquals("#D81B60", saved.colorHex)
            assertEquals("استاد رحیمی", saved.teacherName)
            assertEquals(5, saved.importanceWeight)
            assertEquals(4, saved.difficultyLevel)
            assertFalse(saved.isArchived)

            // Boundary check: exact 256-character title succeeds
            val exactMaxTitle = "آ".repeat(SubjectEntity.MAX_TITLE_LENGTH)
            val maxResult = useCase.createSubject(SubjectFormInput(title = exactMaxTitle))
            assertTrue("Expected Success for exact 256-char title", maxResult is SubjectOperationResult.Success)
        } finally {
            db.close()
        }
    }

    // Tests 4, 5, 6, 7: Duplicate active prevention (exact, Arabic/Persian Yeh/Kaf, whitespace/Tab/NBSP) + Archived coexistence
    @Test
    fun duplicatePrevention_blocksExactArabicPersianAndWhitespaceVariants_andAllowsArchivedCoexistence() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)

            val initial = (useCase.createSubject(
                SubjectFormInput(title = "ریاضی گسسته", colorHex = "#1D5FD6")
            ) as SubjectOperationResult.Success).data

            // 4. Exact duplicate
            val exactDup = useCase.createSubject(SubjectFormInput(title = "ریاضی گسسته", colorHex = "#00796B"))
            assertTrue(exactDup is SubjectOperationResult.DuplicateActiveTitle)
            assertEquals(ManageSubjectsUseCase.MSG_DUPLICATE_ACTIVE_TITLE, (exactDup as SubjectOperationResult.DuplicateActiveTitle).message)

            // 5. Arabic Yeh & Kaf equivalence (ي -> ی, ك -> ک)
            val arabicDup = useCase.createSubject(SubjectFormInput(title = "رياضي گسسته"))
            assertTrue("Arabic Yeh variant must be rejected", arabicDup is SubjectOperationResult.DuplicateActiveTitle)

            val physics = (useCase.createSubject(SubjectFormInput(title = "فیزیک کوانتوم")) as SubjectOperationResult.Success).data
            assertTrue(physics.id > 0L)
            val arabicKafDup = useCase.createSubject(SubjectFormInput(title = "فيزيك كوانتوم"))
            assertTrue("Arabic Kaf+Yeh variant must be rejected", arabicKafDup is SubjectOperationResult.DuplicateActiveTitle)

            // 6. Different whitespace (multiple spaces, Tab, NBSP)
            val spaceDup = useCase.createSubject(SubjectFormInput(title = "  ریاضی    گسسته  "))
            val tabDup = useCase.createSubject(SubjectFormInput(title = "ریاضی\tگسسته"))
            val nbspDup = useCase.createSubject(SubjectFormInput(title = "\u00A0رياضي\u00A0گسسته\u00A0"))
            assertTrue(spaceDup is SubjectOperationResult.DuplicateActiveTitle)
            assertTrue(tabDup is SubjectOperationResult.DuplicateActiveTitle)
            assertTrue(nbspDup is SubjectOperationResult.DuplicateActiveTitle)

            // 7. Soft-archiving allows creating a new active subject with the same title
            val archived = useCase.archiveSubject(initial.id)
            assertTrue(archived is SubjectOperationResult.Success)
            val recreated = useCase.createSubject(
                SubjectFormInput(title = "ریاضی گسسته", colorHex = "#2E7D32", importanceWeight = 4)
            )
            assertTrue("Active subject with same title as archived subject must be allowed", recreated is SubjectOperationResult.Success)
            val all = useCase.observeAllSubjects().first()
            assertEquals(3, all.size) // archived math + active physics + new active math
            assertEquals(2, all.count { !it.isArchived })
            assertEquals(1, all.count { it.isArchived })
        } finally {
            db.close()
        }
    }

    // Tests 8, 9, 10, 11, 12: Edit title, color, teacher (set/change/clear), weight, difficulty + reject duplicate rename + cancel edit
    @Test
    fun editSubject_updatesAllFieldsAccurately_rejectsDuplicateRename_andCancelDiscardsDraft() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)
            val vm = SubjectViewModel(useCase)

            val chemistry = (useCase.createSubject(
                SubjectFormInput(
                    title = "شیمی دهم",
                    colorHex = "#1D5FD6",
                    teacherName = "استاد احمدی",
                    importanceWeight = 2,
                    difficultyLevel = 2
                )
            ) as SubjectOperationResult.Success).data
            useCase.createSubject(SubjectFormInput(title = "زیست‌شناسی"))

            waitForCondition { vm.uiState.value.activeCount == 2 }

            // Start editing -> verify exact pre-populated values without unwanted changes
            vm.onStartEditSubject(chemistry.id)
            assertEquals(SubjectEditorMode.EDIT, vm.uiState.value.editorMode)
            assertEquals("شیمی دهم", vm.uiState.value.form.title)
            assertEquals("#1D5FD6", vm.uiState.value.form.colorHex)
            assertEquals("استاد احمدی", vm.uiState.value.form.teacherName)
            assertEquals(2, vm.uiState.value.form.importanceWeight)
            assertEquals(2, vm.uiState.value.form.difficultyLevel)

            // Modify draft then Cancel -> MUST NOT write to DB
            vm.onTitleChanged("تغییر لغوشده")
            vm.onColorSelected("#C62828")
            vm.onCancelEditor()
            assertEquals(SubjectEditorMode.CLOSED, vm.uiState.value.editorMode)
            assertEquals("شیمی دهم", repo.getSubjectById(chemistry.id)?.title)
            assertEquals("#1D5FD6", repo.getSubjectById(chemistry.id)?.colorHex)

            // Edit to collide with existing active subject "زیست‌شناسی" -> rejected with Persian error
            vm.onStartEditSubject(chemistry.id)
            vm.onTitleChanged("  زيست‌شناسي  ")
            vm.onSaveSubject()
            waitForCondition { !vm.uiState.value.isSubmitting && vm.uiState.value.errorMessage != null }
            assertEquals(SubjectEditorMode.EDIT, vm.uiState.value.editorMode)
            assertEquals(ManageSubjectsUseCase.MSG_DUPLICATE_ACTIVE_TITLE, vm.uiState.value.fieldErrors.titleError)
            assertEquals("شیمی دهم", repo.getSubjectById(chemistry.id)?.title)

            // Valid full edit: title, color, teacher, weight, difficulty
            fakeNowUtcMillis += 10_000L
            vm.onTitleChanged("شیمی یازدهم")
            vm.onColorSelected("#00796B")
            vm.onTeacherNameChanged("دکتر رضایی")
            vm.onImportanceWeightSelected(5)
            vm.onDifficultyLevelSelected(4)
            vm.onSaveSubject()
            waitForCondition { !vm.uiState.value.isSubmitting && vm.uiState.value.editorMode == SubjectEditorMode.CLOSED }

            val afterFirstEdit = repo.getSubjectById(chemistry.id)!!
            assertEquals(chemistry.id, afterFirstEdit.id)
            assertEquals("شیمی یازدهم", afterFirstEdit.title)
            assertEquals("#00796B", afterFirstEdit.colorHex)
            assertEquals("دکتر رضایی", afterFirstEdit.teacherName)
            assertEquals(5, afterFirstEdit.importanceWeight)
            assertEquals(4, afterFirstEdit.difficultyLevel)
            assertEquals(chemistry.createdAtUtcMillis, afterFirstEdit.createdAtUtcMillis)
            assertEquals(SubjectViewModel.MSG_SUBJECT_UPDATED, vm.uiState.value.successMessage)

            // Clear optional teacher name -> persisted as null
            vm.onStartEditSubject(chemistry.id)
            vm.onTeacherNameChanged("   ")
            vm.onSaveSubject()
            waitForCondition { !vm.uiState.value.isSubmitting && vm.uiState.value.editorMode == SubjectEditorMode.CLOSED }
            assertNull(repo.getSubjectById(chemistry.id)?.teacherName)
        } finally {
            db.close()
        }
    }

    // Tests 13, 14, 15, 16: Soft archive, idempotent archive, restore, conflict on restore leaving both untouched, field preservation
    @Test
    fun archiveAndUnarchive_preserveData_areIdempotent_andRejectRestoreOnActiveConflict() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)

            val original = (useCase.createSubject(
                SubjectFormInput(
                    title = "هندسه تحلیلی",
                    colorHex = "#6D4AFF",
                    teacherName = "استاد موسوی",
                    importanceWeight = 4,
                    difficultyLevel = 5
                )
            ) as SubjectOperationResult.Success).data

            // 13 & 16. Soft-archive preserves ID and all fields
            assertTrue(useCase.archiveSubject(original.id) is SubjectOperationResult.Success)
            val archivedRow = repo.getSubjectById(original.id)!!
            assertEquals(original.id, archivedRow.id)
            assertTrue(archivedRow.isArchived)
            assertEquals("هندسه تحلیلی", archivedRow.title)
            assertEquals("#6D4AFF", archivedRow.colorHex)
            assertEquals("استاد موسوی", archivedRow.teacherName)
            assertEquals(4, archivedRow.importanceWeight)
            assertEquals(5, archivedRow.difficultyLevel)
            assertEquals(original.createdAtUtcMillis, archivedRow.createdAtUtcMillis)

            // Repeated archive is strictly idempotent & safe
            assertTrue(useCase.archiveSubject(original.id) is SubjectOperationResult.Success)
            assertTrue(repo.getSubjectById(original.id)!!.isArchived)

            // 14. Restore when no conflict succeeds
            assertTrue(useCase.unarchiveSubject(original.id) is SubjectOperationResult.Success)
            assertFalse(repo.getSubjectById(original.id)!!.isArchived)

            // Archive again, create a new active subject with Arabic-equivalent title, then try to restore original
            assertTrue(useCase.archiveSubject(original.id) is SubjectOperationResult.Success)
            val replacement = (useCase.createSubject(
                SubjectFormInput(
                    title = "هندسه   تحليلي",
                    colorHex = "#E65100",
                    teacherName = "استاد نادری",
                    importanceWeight = 5,
                    difficultyLevel = 3
                )
            ) as SubjectOperationResult.Success).data

            // 15. Restore MUST fail with Persian duplicate error, and BOTH rows MUST stay intact!
            val restoreConflict = useCase.unarchiveSubject(original.id)
            assertTrue(restoreConflict is SubjectOperationResult.DuplicateActiveTitle)
            assertEquals(ManageSubjectsUseCase.MSG_DUPLICATE_ON_UNARCHIVE, (restoreConflict as SubjectOperationResult.DuplicateActiveTitle).message)

            val originalAfterConflict = repo.getSubjectById(original.id)!!
            val replacementAfterConflict = repo.getSubjectById(replacement.id)!!
            assertTrue("Archived subject must stay archived on failed restore", originalAfterConflict.isArchived)
            assertEquals("استاد موسوی", originalAfterConflict.teacherName)
            assertFalse("Active subject must stay active and undamaged", replacementAfterConflict.isArchived)
            assertEquals("استاد نادری", replacementAfterConflict.teacherName)
        } finally {
            db.close()
        }
    }

    // Test 17: Archiving a subject preserves all linked historical records (ClassSession, Assignment, Exam, PlanItem, StudySession)
    @Test
    fun archivingSubject_preservesAllHistoricalAcademicLinksAndSnapshots() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val studyPlanRepo = createStudyPlanRepository(db)
            val useCase = ManageSubjectsUseCase(repo)

            val subject = (useCase.createSubject(
                SubjectFormInput(title = "ادبیات فارسی", colorHex = "#8E24AA", importanceWeight = 3, difficultyLevel = 2)
            ) as SubjectOperationResult.Success).data

            val classSession = repo.createClassSession(
                subjectId = subject.id,
                weekdayIndex = 0,
                startMinuteOfDay = 8 * 60,
                endMinuteOfDay = 9 * 60 + 30,
                locationOrRoom = "کلاس ۲۰۱"
            )
            val assignment = repo.createAssignment(
                subjectId = subject.id,
                title = "تمرین آرایه‌های ادبی",
                dueDateJalali = 14040815,
                priority = AssignmentPriority.HIGH
            )
            val exam = repo.createExam(
                subjectId = subject.id,
                title = "امتحان میان‌ترم ادبیات",
                examDateJalali = 14040820,
                examType = ExamType.MIDTERM
            )
            val studyPlanWithItems = studyPlanRepo.createPlanVersion(
                planDateJalali = 14040810,
                planType = StudyPlanType.INITIAL_BASELINE,
                items = listOf(
                    PlanItemDraft(
                        titleSnapshot = "مرور فصل اول ادبیات فارسی",
                        startMinuteOfDay = 17 * 60,
                        durationMinutes = 45,
                        itemOrder = 0,
                        subjectId = subject.id,
                        assignmentId = assignment.id,
                        itemStatus = PlanItemStatus.DONE,
                        notes = "جمع‌بندی آرایه‌ها و تست زمان‌دار"
                    )
                ),
                generationReason = "برنامه پایه روزانه"
            )
            val createdPlanItem = studyPlanWithItems.items.single()

            val studySession = repo.logStudySession(
                sessionDateJalali = 14040810,
                startedAtUtcMillis = fakeNowUtcMillis - 3_600_000L,
                endedAtUtcMillis = fakeNowUtcMillis,
                focusedMinutes = 55,
                subjectId = subject.id,
                planItemId = createdPlanItem.id
            )

            // Soft-archive the subject
            assertTrue(useCase.archiveSubject(subject.id) is SubjectOperationResult.Success)

            // Every historical entity MUST remain intact with the exact same subjectId & snapshot!
            val persistedSessions = repo.observeClassSessionsForSubject(subject.id).first()
            assertEquals(1, persistedSessions.size)
            assertEquals(classSession.id, persistedSessions.single().id)

            val persistedAssignment = repo.getAssignmentById(assignment.id)!!
            assertEquals(subject.id, persistedAssignment.subjectId)
            assertEquals("ادبیات فارسی", persistedAssignment.subjectNameSnapshot)

            val persistedExam = repo.getExamById(exam.id)!!
            assertEquals(subject.id, persistedExam.subjectId)
            assertEquals("ادبیات فارسی", persistedExam.subjectNameSnapshot)

            val persistedPlanItem = studyPlanRepo.getPlanItemById(createdPlanItem.id)
            assertNotNull("PlanItem must remain persisted after archiving subject", persistedPlanItem)
            assertEquals(createdPlanItem.id, persistedPlanItem!!.id)
            assertEquals(studyPlanWithItems.plan.id, persistedPlanItem.studyPlanId)
            assertEquals(subject.id, persistedPlanItem.subjectId)
            assertEquals(assignment.id, persistedPlanItem.assignmentId)
            assertEquals("مرور فصل اول ادبیات فارسی", persistedPlanItem.titleSnapshot)
            assertEquals(PlanItemStatus.DONE, persistedPlanItem.itemStatus)
            assertEquals(17 * 60, persistedPlanItem.startMinuteOfDay)
            assertEquals(45, persistedPlanItem.durationMinutes)
            assertEquals(0, persistedPlanItem.itemOrder)
            assertEquals("جمع‌بندی آرایه‌ها و تست زمان‌دار", persistedPlanItem.notes)

            val persistedPlan = studyPlanRepo.getPlanWithItems(studyPlanWithItems.plan.id)
            assertNotNull(persistedPlan)
            assertEquals(1, persistedPlan!!.items.size)
            assertEquals(createdPlanItem.id, persistedPlan.items.single().id)

            val persistedStudy = repo.getStudySessionById(studySession.id)!!
            assertEquals(subject.id, persistedStudy.subjectId)
            assertEquals(createdPlanItem.id, persistedStudy.planItemId)
            assertEquals("ادبیات فارسی", persistedStudy.subjectNameSnapshot)
        } finally {
            db.close()
        }
    }

    // Test 18: Search (title & teacher name with Arabic/Persian normalization, null teacher safety & clear), Active/Archived filtering, and all 3 sort modes
    @Test
    fun searchFilterAndSort_handlesNormalizedSearchClearSearchActiveArchivedAndAllSortModes() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)
            val vm = SubjectViewModel(useCase)

            useCase.createSubject(
                SubjectFormInput(
                    title = "فیزیک دوازدهم",
                    teacherName = "استاد شریفی",
                    importanceWeight = 5,
                    difficultyLevel = 4
                )
            )
            // Deliberately leave teacherName blank -> stored as null to verify null-safe teacher search
            useCase.createSubject(
                SubjectFormInput(
                    title = "ادبیات فارسی",
                    teacherName = "",
                    importanceWeight = 2,
                    difficultyLevel = 1
                )
            )
            useCase.createSubject(
                SubjectFormInput(
                    title = "ریاضی گسسته",
                    teacherName = "استاد کاظمی",
                    importanceWeight = 4,
                    difficultyLevel = 5
                )
            )
            val archivedHistory = (useCase.createSubject(
                SubjectFormInput(
                    title = "تاریخ معاصر",
                    teacherName = "دکتر رضایی",
                    importanceWeight = 1,
                    difficultyLevel = 2
                )
            ) as SubjectOperationResult.Success).data
            useCase.archiveSubject(archivedHistory.id)

            waitForCondition { vm.uiState.value.activeCount == 3 && vm.uiState.value.archivedCount == 1 }

            // Alphabetical sort on Active tab
            vm.onSortOptionSelected(SubjectSortOption.ALPHABETICAL)
            waitForCondition {
                vm.uiState.value.visibleSubjects.map { it.title } == listOf(
                    "ادبیات فارسی",
                    "ریاضی گسسته",
                    "فیزیک دوازدهم"
                )
            }

            // Sort by importance weight descending (5 -> 4 -> 2)
            vm.onSortOptionSelected(SubjectSortOption.IMPORTANCE_DESC)
            waitForCondition {
                vm.uiState.value.visibleSubjects.map { it.title } == listOf(
                    "فیزیک دوازدهم",
                    "ریاضی گسسته",
                    "ادبیات فارسی"
                )
            }

            // Sort by difficulty level descending (5 -> 4 -> 1)
            vm.onSortOptionSelected(SubjectSortOption.DIFFICULTY_DESC)
            waitForCondition {
                vm.uiState.value.visibleSubjects.map { it.title } == listOf(
                    "ریاضی گسسته",
                    "فیزیک دوازدهم",
                    "ادبیات فارسی"
                )
            }

            // Search by title using Arabic Yeh + extra spaces matches "ریاضی گسسته"
            vm.onSearchQueryChanged("  رياضي   گسسته ")
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("ریاضی گسسته") }

            // Search by teacher name using Arabic Yeh + extra spaces matches "فیزیک دوازدهم" and safely skips null teacherName
            vm.onSearchQueryChanged("  شريفي  ")
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("فیزیک دوازدهم") }

            // Search by teacher name using Arabic Kaf + Yeh matches "ریاضی گسسته"
            vm.onSearchQueryChanged("\u00A0استاد   كاظمي\t")
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("ریاضی گسسته") }

            // Combined teacher-prefix search + sort order (DIFFICULTY_DESC: ریاضی گسسته [5] before فیزیک دوازدهم [4])
            vm.onSearchQueryChanged("استاد")
            waitForCondition {
                vm.uiState.value.visibleSubjects.map { it.title } == listOf(
                    "ریاضی گسسته",
                    "فیزیک دوازدهم"
                )
            }
            vm.onSortOptionSelected(SubjectSortOption.IMPORTANCE_DESC)
            waitForCondition {
                vm.uiState.value.visibleSubjects.map { it.title } == listOf(
                    "فیزیک دوازدهم",
                    "ریاضی گسسته"
                )
            }

            // Clearing search restores all 3 active subjects immediately
            vm.onClearSearch()
            waitForCondition { vm.uiState.value.visibleSubjects.size == 3 }

            // Switch to Archived tab -> shows strictly the 1 archived subject & supports teacher search there too
            vm.onFilterSelected(SubjectFilterTab.ARCHIVED)
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("تاریخ معاصر") }

            vm.onSearchQueryChanged("  دكتر   رضايي ")
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("تاریخ معاصر") }

            vm.onSearchQueryChanged("شریفی")
            waitForCondition { vm.uiState.value.visibleSubjects.isEmpty() }

            vm.onClearSearch()
            waitForCondition { vm.uiState.value.visibleSubjects.map { it.title } == listOf("تاریخ معاصر") }
        } finally {
            db.close()
        }
    }

    // Test 19: Concurrent creation of duplicate active subjects via UseCase allows strictly 1 success
    @Test
    fun concurrentSubjectCreationViaUseCase_allowsStrictlyOneSuccess_andMapsRestToDuplicateError() = runBlocking {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)

            val variants = listOf(
                "عربی دوازدهم",
                "عربي دوازدهم",
                "  عربی   دوازدهم ",
                "عربی\tدوازدهم",
                "\u00A0عربي دوازدهم\u00A0",
                "عربی${" ".repeat(18)}دوازدهم",
                "عربي   دوازدهم",
                "عربی  دوازدهم"
            )
            val gate = CompletableDeferred<Unit>()
            val ready = AtomicInteger(0)
            val jobs = variants.map { title ->
                async(Dispatchers.IO) {
                    ready.incrementAndGet()
                    gate.await()
                    useCase.createSubject(SubjectFormInput(title = title, colorHex = "#1D5FD6"))
                }
            }
            while (ready.get() < variants.size) {
                Thread.sleep(5L)
            }
            gate.complete(Unit)
            val results = jobs.awaitAll()

            assertEquals("Exactly one concurrent creation must succeed", 1, results.count { it is SubjectOperationResult.Success })
            assertEquals(
                "All other concurrent creations must fail as DuplicateActiveTitle with Persian message",
                variants.size - 1,
                results.count {
                    it is SubjectOperationResult.DuplicateActiveTitle &&
                        it.message == ManageSubjectsUseCase.MSG_DUPLICATE_ACTIVE_TITLE
                }
            )
            assertEquals(1, db.subjectDao().getActiveSubjects().size)
        } finally {
            db.close()
        }
    }

    // Test 20: Direct SQLiteConstraintException mapping (Unique index & Title trigger) yields clear Persian messages
    @Test
    fun sqliteConstraintExceptions_mapDeterministicallyToPersianMessages() {
        val uniqueCreateErr = ManageSubjectsUseCase.mapSubjectWriteException(
            SQLiteConstraintException(
                "UNIQUE constraint failed: index '${HadafmandDatabaseIntegrity.IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE}' (code 2067)"
            ),
            isUnarchive = false
        )
        assertTrue(uniqueCreateErr is SubjectOperationResult.DuplicateActiveTitle)
        assertEquals(
            ManageSubjectsUseCase.MSG_DUPLICATE_ACTIVE_TITLE,
            (uniqueCreateErr as SubjectOperationResult.DuplicateActiveTitle).message
        )

        val uniqueUnarchiveErr = ManageSubjectsUseCase.mapSubjectWriteException(
            SQLiteConstraintException("UNIQUE constraint failed: subjects"),
            isUnarchive = true
        )
        assertTrue(uniqueUnarchiveErr is SubjectOperationResult.DuplicateActiveTitle)
        assertEquals(
            ManageSubjectsUseCase.MSG_DUPLICATE_ON_UNARCHIVE,
            (uniqueUnarchiveErr as SubjectOperationResult.DuplicateActiveTitle).message
        )

        val triggerErr = ManageSubjectsUseCase.mapSubjectWriteException(
            SQLiteConstraintException("Subject title must be non-blank and at most 256 characters (code 1811)"),
            isUnarchive = false
        )
        assertTrue(triggerErr is SubjectOperationResult.ValidationFailure)
        assertEquals(
            ManageSubjectsUseCase.MSG_INVALID_TITLE_CONSTRAINT,
            (triggerErr as SubjectOperationResult.ValidationFailure).fieldErrors.titleError
        )
    }

    // Test 21: Closed database during save surfaces explicit Persian StorageFailure without faking Success
    @Test
    fun closedDatabaseDuringSave_surfacesPersianStorageError_withoutFakingSuccess() {
        val db = openPersistentTestDb()
        val repo = createAcademicRepository(db)
        val useCase = ManageSubjectsUseCase(repo)
        val vm = SubjectViewModel(useCase)

        waitForCondition { vm.uiState.value.status is SubjectsLoadStatus.Empty }

        // Close the Room database to simulate an unrecoverable local DB failure
        db.close()

        vm.onStartCreateSubject()
        vm.onTitleChanged("زمین‌شناسی")
        vm.onSaveSubject()

        waitForCondition { !vm.uiState.value.isSubmitting && vm.uiState.value.errorMessage != null }

        val state = vm.uiState.value
        assertEquals(SubjectEditorMode.CREATE, state.editorMode)
        assertEquals(ManageSubjectsUseCase.MSG_STORAGE_FAILURE, state.errorMessage)
        assertNull("Success message must NEVER appear when Room write fails", state.successMessage)
    }

    // Tests 22 & 23 (plus UI End-to-End CRUD, Detail Dialog, Archive/Restore & Back to Profile):
    // Verifies 5-tab NavigationBar, Theme selector, opening Subjects from Profile, creating/viewing/archiving/restoring
    // via Compose UI, and navigating back to Profile without losing Profile state.
    @Test
    fun navigationShellAndSubjectsUi_preservesFiveTabsAndTheme_executesFullSubjectFlow_andReturnsToProfile() {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)
            val vm = SubjectViewModel(useCase)

            var themeMode by mutableStateOf(AppThemeMode.LIGHT)
            val sampleProfileState = ProfileUiState(
                status = ProfileLoadStatus.Ready,
                persistedProfile = StudentProfileSnapshot(
                    displayName = "آرش کاظمی",
                    educationStageValue = "متوسطه دوم",
                    educationStage = EducationStage.UPPER_SECONDARY,
                    gradeLevel = 12,
                    studyField = "ریاضی فیزیک",
                    schoolName = "دبیرستان علامه حلی",
                    academicYearJalali = 1404,
                    dailyStudyTargetMinutes = 180,
                    preferredStudyStartMinuteOfDay = 16 * 60,
                    preferredStudyEndMinuteOfDay = 21 * 60,
                    schoolTimeZoneId = "Asia/Tehran",
                    referenceAcademicYear = 1404,
                    updatedAtUtcMillis = fakeNowUtcMillis
                )
            )
            val noopProfileCallbacks = ProfileCallbacks(
                onStartEditing = {},
                onCancelEditing = {},
                onDisplayNameChanged = {},
                onEducationStageSelected = {},
                onGradeLevelSelected = {},
                onStudyFieldChanged = {},
                onSchoolNameChanged = {},
                onAcademicYearChanged = {},
                onDailyTargetTextChanged = {},
                onDailyTargetUnitChanged = {},
                onDailyTargetPresetSelected = {},
                onPreferredStudyStartChanged = {},
                onPreferredStudyEndChanged = {},
                onSchoolTimeZoneChanged = {},
                onSaveChanges = {},
                onDismissFeedback = {}
            )

            composeTestRule.setContent {
                val subjectsState by vm.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = themeMode == AppThemeMode.DARK, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = themeMode,
                        onThemeModeChange = { themeMode = it },
                        profileUiState = sampleProfileState,
                        profileCallbacks = noopProfileCallbacks,
                        subjectsUiState = subjectsState,
                        subjectsCallbacks = buildSubjectsCallbacks(vm)
                    )
                }
            }
            composeTestRule.waitForIdle()

            // 22. Verify strictly 5 tabs exist and navigate to Profile
            assertEquals(5, HadafmandDestination.entries.size)
            composeTestRule.onNodeWithTag("nav_item_home").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_calendar").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_assignments").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_smart").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_profile").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_profile").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()

            // Verify Theme Selector still works inside Profile
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("theme_option_dark"))
            composeTestRule.onNodeWithTag("theme_option_dark").performClick()
            composeTestRule.waitForIdle()
            assertEquals(AppThemeMode.DARK, themeMode)

            // Open Subject Management from Profile
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("profile_btn_manage_subjects"))
            composeTestRule.onNodeWithTag("profile_btn_manage_subjects").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_subjects").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_profile").assertIsSelected()

            // Add a subject via Compose UI form
            composeTestRule.onNodeWithTag("subjects_fab_add").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_input_title").performTextInput("حسابان ۲")
            composeTestRule.onNodeWithTag("subjects_color_00796B").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("subjects_input_teacher").performScrollTo().performTextInput("استاد شریفی")
            composeTestRule.onNodeWithTag("subjects_weight_5").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("subjects_difficulty_4").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("subjects_editor_btn_save").performScrollTo().performClick()

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.activeCount == 1 && !vm.uiState.value.isEditorOpen && !vm.uiState.value.isSubmitting
            }
            composeTestRule.waitForIdle()

            val createdId = vm.uiState.value.visibleSubjects.single().id
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_item_$createdId"))
            composeTestRule.onNodeWithTag("subjects_item_title_$createdId", useUnmergedTree = true)
                .assertTextContains("حسابان ۲")
            composeTestRule.onNodeWithTag("subjects_item_teacher_$createdId", useUnmergedTree = true)
                .assertTextContains("استاد شریفی", substring = true)

            // Open Subject Detail Dialog and verify fields
            composeTestRule.onNodeWithTag("subjects_item_$createdId").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_detail_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("subjects_detail_title_value").assertTextContains("حسابان ۲")
            composeTestRule.onNodeWithTag("subjects_detail_teacher_value").assertTextContains("استاد شریفی")
            composeTestRule.onNodeWithTag("subjects_detail_btn_close").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("subjects_detail_dialog").assertCountEquals(0)

            // Archive from UI, switch to Archived tab, and Restore from UI
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_btn_archive_$createdId"))
            composeTestRule.onNodeWithTag("subjects_btn_archive_$createdId").performClick()
            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.archivedCount == 1 && vm.uiState.value.activeCount == 0 && !vm.uiState.value.isSubmitting
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_tab_archived"))
            composeTestRule.onNodeWithTag("subjects_tab_archived").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_btn_unarchive_$createdId"))
            composeTestRule.onNodeWithTag("subjects_item_$createdId").assertIsDisplayed()
            composeTestRule.onNodeWithTag("subjects_btn_unarchive_$createdId").performClick()
            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.activeCount == 1 && vm.uiState.value.archivedCount == 0 && !vm.uiState.value.isSubmitting
            }

            // Search in UI & clear search
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_tab_active"))
            composeTestRule.onNodeWithTag("subjects_tab_active").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_list")
                .performScrollToNode(hasTestTag("subjects_search_input"))
            composeTestRule.onNodeWithTag("subjects_search_input").performTextInput("ناموجود")
            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.status is SubjectsLoadStatus.Empty
            }
            composeTestRule.onNodeWithTag("subjects_search_clear").performClick()
            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.visibleSubjects.size == 1
            }

            // 23. Navigate back from SubjectsScreen to ProfileScreen -> Profile state preserved intact!
            composeTestRule.onNodeWithTag("subjects_btn_back").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("profile_value_display_name"))
            composeTestRule.onNodeWithTag("profile_value_display_name").assertTextContains("آرش کاظمی")
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("profile_btn_manage_subjects"))
            composeTestRule.onNodeWithTag("profile_subjects_count_badge", useUnmergedTree = true)
                .assertTextContains("1", substring = true)
        } finally {
            db.close()
        }
    }

    // Additional verification: Direct SubjectsScreen UI test verifying Cancel button inside editor leaves DB untouched
    @Test
    fun subjectsScreen_cancelCreateEditor_doesNotPersistToDatabase() {
        val db = openPersistentTestDb()
        try {
            val repo = createAcademicRepository(db)
            val useCase = ManageSubjectsUseCase(repo)
            val vm = SubjectViewModel(useCase)

            composeTestRule.setContent {
                val state by vm.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    SubjectsScreen(
                        uiState = state,
                        callbacks = buildSubjectsCallbacks(vm),
                        onNavigateBack = {}
                    )
                }
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("subjects_fab_add").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_input_title").performTextInput("درس ثبت‌نشده")
            composeTestRule.onNodeWithTag("subjects_editor_btn_cancel").performScrollTo().performClick()
            composeTestRule.waitForIdle()

            assertFalse(vm.uiState.value.isEditorOpen)
            runBlocking {
                assertTrue(repo.observeAllSubjects().first().isEmpty())
            }
        } finally {
            db.close()
        }
    }
}
