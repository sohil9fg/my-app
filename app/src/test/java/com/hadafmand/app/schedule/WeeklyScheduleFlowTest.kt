package com.hadafmand.app.schedule

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.di.AppContainer
import com.hadafmand.app.domain.schedule.ClassSessionScheduleMode
import com.hadafmand.app.domain.schedule.ManageTimetableImageUseCase
import com.hadafmand.app.domain.schedule.ManageWeeklyScheduleUseCase
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.domain.subject.ManageSubjectsUseCase
import com.hadafmand.app.ui.navigation.HadafmandAppShell
import com.hadafmand.app.ui.navigation.HadafmandDestination
import com.hadafmand.app.ui.schedule.ClassSessionEditorMode
import com.hadafmand.app.ui.schedule.ClassSessionFormMode
import com.hadafmand.app.ui.schedule.WeeklyScheduleLoadStatus
import com.hadafmand.app.ui.schedule.WeeklyScheduleUiState
import com.hadafmand.app.ui.schedule.WeeklyScheduleValidation
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewMode
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewModel
import com.hadafmand.app.ui.screens.SubjectsCallbacks
import com.hadafmand.app.ui.screens.WeeklyScheduleCallbacks
import com.hadafmand.app.ui.screens.WeeklyScheduleScreen
import com.hadafmand.app.ui.subjects.SubjectValidation
import com.hadafmand.app.ui.subjects.SubjectViewModel
import com.hadafmand.app.ui.theme.HadafmandTheme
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Phase 3 Sub-phase E Step 3 comprehensive real integration & Compose UI test suite covering all
 * 24 mandatory scenarios using real SQLite ([HadafmandDatabase]), real [PreferenceDataStoreFactory],
 * real [TimetableImageStore], [ManageWeeklyScheduleUseCase], [ManageTimetableImageUseCase],
 * [WeeklyScheduleViewModel], [WeeklyScheduleScreen], and [HadafmandAppShell] via Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeeklyScheduleFlowTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private val calendarEngine = JalaliCalendarEngine()
    private val dbNamesToCleanup = mutableListOf<String>()
    private val tempDirsToCleanup = mutableListOf<File>()
    private val scopesToCleanup = mutableListOf<CoroutineScope>()

    // 2025-10-07T08:00:00Z -> Asia/Tehran is 1404/07/15 (Tuesday, 11:30 IRST)
    private var fakeNowUtcMillis: Long = 1_759_824_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        scopesToCleanup.forEach { it.cancel() }
        scopesToCleanup.clear()
        dbNamesToCleanup.forEach { name -> context.deleteDatabase(name) }
        dbNamesToCleanup.clear()
        tempDirsToCleanup.forEach { dir -> dir.deleteRecursively() }
        tempDirsToCleanup.clear()
    }

    private data class ScheduleTestEnv(
        val database: HadafmandDatabase,
        val schoolClock: SchoolClock,
        val academicRepository: AcademicRepository,
        val metadataRepository: MetadataRepository,
        val timetableImageStore: TimetableImageStore,
        val manageWeeklyScheduleUseCase: ManageWeeklyScheduleUseCase,
        val manageTimetableImageUseCase: ManageTimetableImageUseCase,
        val manageSubjectsUseCase: ManageSubjectsUseCase,
        val tempDir: File
    )

    private fun createTestEnv(
        initialNowUtcMillis: Long = fakeNowUtcMillis,
        initialTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID
    ): ScheduleTestEnv {
        fakeNowUtcMillis = initialNowUtcMillis
        val dbName = "hadafmand_schedule_${UUID.randomUUID()}.db"
        dbNamesToCleanup += dbName
        val db = Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { fakeNowUtcMillis }
                )
            )
            .build()

        val schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            initialTimeZoneId = initialTimeZoneId,
            nowUtcMillisProvider = { fakeNowUtcMillis }
        )
        val academicRepo = AcademicRepository(
            database = db,
            subjectDao = db.subjectDao(),
            classSessionDao = db.classSessionDao(),
            assignmentDao = db.assignmentDao(),
            examDao = db.examDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
        val metadataRepo = MetadataRepository(
            database = db,
            systemMetadataDao = db.systemMetadataDao(),
            studentProfileDao = db.studentProfileDao(),
            schoolClock = schoolClock
        )

        val tempDir = File(context.cacheDir, "schedule_test_${UUID.randomUUID()}").apply { mkdirs() }
        tempDirsToCleanup += tempDir
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopesToCleanup += dsScope
        val dataStore = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(tempDir, "timetable_meta.preferences_pb")
        }
        val imageStore = TimetableImageStore(
            storageDir = File(tempDir, "timetable_images"),
            dataStore = dataStore,
            nowUtcMillisProvider = { fakeNowUtcMillis }
        )
        val scheduleUseCase = ManageWeeklyScheduleUseCase(
            academicRepository = academicRepo,
            metadataRepository = metadataRepo,
            schoolClock = schoolClock,
            calendarEngine = calendarEngine
        )
        val imageUseCase = ManageTimetableImageUseCase(storage = imageStore)
        val subjectsUseCase = ManageSubjectsUseCase(academicRepository = academicRepo)

        return ScheduleTestEnv(
            database = db,
            schoolClock = schoolClock,
            academicRepository = academicRepo,
            metadataRepository = metadataRepo,
            timetableImageStore = imageStore,
            manageWeeklyScheduleUseCase = scheduleUseCase,
            manageTimetableImageUseCase = imageUseCase,
            manageSubjectsUseCase = subjectsUseCase,
            tempDir = tempDir
        )
    }

    private fun createValidPngBytes(width: Int = 24, height: Int = 24, color: Int = 0xFF1D5FD6.toInt()): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun writeTempPngFile(dir: File, name: String, color: Int = 0xFF1D5FD6.toInt()): File {
        val file = File(dir, name)
        file.writeBytes(createValidPngBytes(color = color))
        return file
    }

    private fun drainMainLooper() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            drainMainLooper()
            if (predicate()) return
            Thread.sleep(20L)
        }
        drainMainLooper()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    private fun buildCallbacks(viewModel: WeeklyScheduleViewModel): WeeklyScheduleCallbacks =
        WeeklyScheduleCallbacks(
            onViewModeSelected = viewModel::onViewModeSelected,
            onSelectWeekday = viewModel::onSelectWeekday,
            onPreviousWeek = viewModel::onPreviousWeek,
            onNextWeek = viewModel::onNextWeek,
            onJumpToCurrentWeek = viewModel::onJumpToCurrentWeek,
            onStartCreateSession = viewModel::onStartCreateSession,
            onStartEditSession = viewModel::onStartEditSession,
            onCancelEditor = viewModel::onCancelEditor,
            onEditorSubjectSelected = viewModel::onEditorSubjectSelected,
            onEditorModeChanged = viewModel::onEditorModeChanged,
            onEditorWeekdaySelected = viewModel::onEditorWeekdaySelected,
            onEditorSpecificDateChanged = viewModel::onEditorSpecificDateChanged,
            onEditorStartTimeChanged = viewModel::onEditorStartTimeChanged,
            onEditorEndTimeChanged = viewModel::onEditorEndTimeChanged,
            onStepStartTime = viewModel::onStepStartTime,
            onStepEndTime = viewModel::onStepEndTime,
            onEditorLocationChanged = viewModel::onEditorLocationChanged,
            onSaveSession = viewModel::onSaveSession,
            onRequestDeleteSession = viewModel::onRequestDeleteSession,
            onCancelDeleteSession = viewModel::onCancelDeleteSession,
            onConfirmDeleteSession = viewModel::onConfirmDeleteSession,
            onTimetableImagePicked = viewModel::onTimetableImagePicked,
            onCancelPendingImagePreview = viewModel::onCancelPendingImagePreview,
            onConfirmSaveTimetableImage = viewModel::onConfirmSaveTimetableImage,
            onRequestRemoveTimetableImage = viewModel::onRequestRemoveTimetableImage,
            onCancelRemoveTimetableImage = viewModel::onCancelRemoveTimetableImage,
            onConfirmRemoveTimetableImage = viewModel::onConfirmRemoveTimetableImage,
            onTimetableImageDecodeError = viewModel::onTimetableImageDecodeError,
            onTimetableImageDecodeSuccess = viewModel::onTimetableImageDecodeSuccess,
            onDismissFeedback = viewModel::onDismissFeedback,
            onRetryLoad = viewModel::onRetryLoad
        )

    private fun buildSubjectsCallbacks(viewModel: SubjectViewModel): SubjectsCallbacks =
        SubjectsCallbacks(
            onFilterSelected = viewModel::onFilterSelected,
            onSearchQueryChanged = viewModel::onSearchQueryChanged,
            onClearSearch = viewModel::onClearSearch,
            onSortOptionSelected = viewModel::onSortOptionSelected,
            onOpenSubjectDetail = viewModel::onOpenSubjectDetail,
            onCloseSubjectDetail = viewModel::onCloseSubjectDetail,
            onStartCreateSubject = viewModel::onStartCreateSubject,
            onStartEditSubject = viewModel::onStartEditSubject,
            onCancelEditor = viewModel::onCancelEditor,
            onTitleChanged = viewModel::onTitleChanged,
            onColorSelected = viewModel::onColorSelected,
            onTeacherNameChanged = viewModel::onTeacherNameChanged,
            onImportanceWeightSelected = viewModel::onImportanceWeightSelected,
            onDifficultyLevelSelected = viewModel::onDifficultyLevelSelected,
            onSaveSubject = viewModel::onSaveSubject,
            onArchiveSubject = viewModel::onArchiveSubject,
            onUnarchiveSubject = viewModel::onUnarchiveSubject,
            onDismissFeedback = viewModel::onDismissFeedback,
            onRetryLoad = viewModel::onRetryLoad
        )

    // Scenario 1: Iranian Saturday-to-Friday week order & UI strip
    @Test
    fun scenario01_iranianWeekRunsSaturdayToFridayAndDisplaysAllSevenDays() {
        val env = createTestEnv()
        try {
            runBlocking {
                env.academicRepository.createSubject(title = "ریاضی", colorHex = "#1D5FD6")
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.weekDays.size == 7 }
            composeTestRule.waitForIdle()

            val days = viewModel.uiState.value.weekDays
            assertEquals(IranWeekday.SATURDAY, days[0].weekday)
            assertEquals(IranWeekday.SUNDAY, days[1].weekday)
            assertEquals(IranWeekday.MONDAY, days[2].weekday)
            assertEquals(IranWeekday.TUESDAY, days[3].weekday)
            assertEquals(IranWeekday.WEDNESDAY, days[4].weekday)
            assertEquals(IranWeekday.THURSDAY, days[5].weekday)
            assertEquals(IranWeekday.FRIDAY, days[6].weekday)

            // 1404/07/15 is Tuesday -> week starts Saturday 1404/07/12 and ends Friday 1404/07/18
            assertEquals(JalaliDate(1404, 7, 12), days.first().jalaliDate)
            assertEquals(JalaliDate(1404, 7, 18), days.last().jalaliDate)
            assertTrue(days[3].isToday)

            for (i in 0..6) {
                composeTestRule.onNodeWithTag("weekly_schedule_day_tab_$i").assertIsDisplayed()
            }
        } finally {
            env.database.close()
        }
    }

    // Scenario 2: Previous week, next week, and jump back to current week
    @Test
    fun scenario02_weekNavigationMovesPreviousNextAndJumpsBackToCurrentWeek() {
        val env = createTestEnv()
        try {
            runBlocking {
                env.academicRepository.createSubject(title = "فیزیک", colorHex = "#00796B")
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.displayedWeekStartSaturday == JalaliDate(1404, 7, 12) }
            assertTrue(viewModel.uiState.value.isViewingCurrentWeek)

            composeTestRule.onNodeWithTag("weekly_schedule_next_week").performClick()
            waitUntil { viewModel.uiState.value.displayedWeekStartSaturday == JalaliDate(1404, 7, 19) }
            assertFalse(viewModel.uiState.value.isViewingCurrentWeek)
            composeTestRule.onNodeWithTag("weekly_schedule_btn_current_week").assertIsDisplayed()

            composeTestRule.onNodeWithTag("weekly_schedule_prev_week").performClick()
            composeTestRule.onNodeWithTag("weekly_schedule_prev_week").performClick()
            waitUntil { viewModel.uiState.value.displayedWeekStartSaturday == JalaliDate(1404, 7, 5) }

            composeTestRule.onNodeWithTag("weekly_schedule_btn_current_week").performClick()
            waitUntil {
                viewModel.uiState.value.isViewingCurrentWeek &&
                    viewModel.uiState.value.displayedWeekStartSaturday == JalaliDate(1404, 7, 12)
            }
        } finally {
            env.database.close()
        }
    }

    // Scenario 3: Timezone reactivity recalculates "today" without altering class session start/end minutes
    @Test
    fun scenario03_schoolTimeZoneChangeUpdatesTodayWithoutAlteringSessionTimes() {
        // 2025-10-06T22:00:00Z:
        // - In UTC: 2025-10-06 22:00 -> Jalali 1404/07/14 (Monday)
        // - In Asia/Tehran (UTC+3:30): 2025-10-07 01:30 -> Jalali 1404/07/15 (Tuesday)
        val boundaryUtcMillis = 1_759_788_000_000L
        val env = createTestEnv(
            initialNowUtcMillis = boundaryUtcMillis,
            initialTimeZoneId = "Asia/Tehran"
        )
        try {
            val sessionId = runBlocking {
                env.metadataRepository.ensureMetadataInitialized()
                val subject = env.academicRepository.createSubject(title = "شیمی", colorHex = "#6D4AFF")
                env.academicRepository.createClassSession(
                    subjectId = subject.id,
                    weekdayIndex = IranWeekday.MONDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30,
                    locationOrRoom = "آزمایشگاه"
                ).id
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil {
                viewModel.uiState.value.schoolTimeZoneId == "Asia/Tehran" &&
                    viewModel.uiState.value.todayJalaliDate == JalaliDate(1404, 7, 15)
            }
            assertEquals(IranWeekday.TUESDAY, viewModel.uiState.value.todayWeekday)

            // Switch authoritative timezone in system_metadata to UTC
            runBlocking {
                env.metadataRepository.updateSchoolTimeZone("UTC")
            }

            waitUntil {
                viewModel.uiState.value.schoolTimeZoneId == "UTC" &&
                    viewModel.uiState.value.todayJalaliDate == JalaliDate(1404, 7, 14)
            }
            assertEquals(IranWeekday.MONDAY, viewModel.uiState.value.todayWeekday)

            // Verify class session start/end minutes were NEVER shifted by timezone change
            val persisted = runBlocking { env.academicRepository.getClassSessionById(sessionId) }
            assertNotNull(persisted)
            assertEquals(8 * 60, persisted!!.startMinuteOfDay)
            assertEquals(9 * 60 + 30, persisted.endMinuteOfDay)
        } finally {
            env.database.close()
        }
    }

    // Scenario 4: Create recurring weekly class session persisted in Room
    @Test
    fun scenario04_createRecurringWeeklyClassSessionPersistsInRoom() {
        val env = createTestEnv()
        try {
            val subject = runBlocking {
                env.academicRepository.createSubject(
                    title = "حسابان",
                    colorHex = "#1D5FD6",
                    teacherName = "استاد رضایی"
                )
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.hasActiveSubjects }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("weekly_schedule_fab_add").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("session_editor_subject_${subject.id}").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("session_editor_weekday_0").performScrollTo().performClick() // Saturday
            composeTestRule.onNodeWithTag("session_editor_input_location").performScrollTo()
            composeTestRule.onNodeWithTag("session_editor_input_location").performTextInput("کلاس ۱۰۲")
            composeTestRule.onNodeWithTag("session_editor_btn_save").performScrollTo()
            composeTestRule.onNodeWithTag("session_editor_btn_save").performClick()

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                !viewModel.uiState.value.isEditorOpen && viewModel.uiState.value.successMessage != null
            }

            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertEquals(1, persisted.size)
            assertEquals(subject.id, persisted[0].subjectId)
            assertTrue(persisted[0].isRecurringWeekly)
            assertNull(persisted[0].specificDateJalali)
            assertEquals(IranWeekday.SATURDAY.indexFromSaturday, persisted[0].weekdayIndex)
            assertEquals(8 * 60, persisted[0].startMinuteOfDay)
            assertEquals(9 * 60 + 30, persisted[0].endMinuteOfDay)
            assertEquals("کلاس ۱۰۲", persisted[0].locationOrRoom)
        } finally {
            env.database.close()
        }
    }

    // Scenario 5: Create specific-date (makeup) class session with validated Jalali date & canonical weekday
    @Test
    fun scenario05_createSpecificDateSessionComputesCanonicalWeekdayAndAppearsOnlyOnTargetDate() {
        val env = createTestEnv()
        try {
            val subject = runBlocking {
                env.academicRepository.createSubject(title = "فیزیک جبرانی", colorHex = "#00796B")
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.hasActiveSubjects }

            viewModel.onStartCreateSession()
            viewModel.onEditorSubjectSelected(subject.id)
            viewModel.onEditorModeChanged(ClassSessionFormMode.SPECIFIC_DATE)
            // 1404/07/17 is Thursday (پنجشنبه)
            viewModel.onEditorSpecificDateChanged("۱۴۰۴/۰۷/۱۷")
            assertEquals(IranWeekday.THURSDAY.persianName, viewModel.uiState.value.editorSpecificDateWeekdayLabel)

            viewModel.onEditorStartTimeChanged("۱۴:۰۰")
            viewModel.onEditorEndTimeChanged("۱۵:۳۰")
            viewModel.onSaveSession()

            waitUntil { !viewModel.uiState.value.isEditorOpen && viewModel.uiState.value.successMessage != null }

            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertEquals(1, persisted.size)
            assertFalse(persisted[0].isRecurringWeekly)
            assertEquals(14040717, persisted[0].specificDateJalali)
            assertEquals(IranWeekday.THURSDAY.indexFromSaturday, persisted[0].weekdayIndex)

            // Visible in current week on Thursday
            val currentThursday = viewModel.uiState.value.weekDays.first { it.weekday == IranWeekday.THURSDAY }
            assertEquals(1, currentThursday.sessions.size)

            // NOT visible in next week's Thursday
            viewModel.onNextWeek()
            waitUntil { !viewModel.uiState.value.isViewingCurrentWeek }
            val nextThursday = viewModel.uiState.value.weekDays.first { it.weekday == IranWeekday.THURSDAY }
            assertTrue(nextThursday.sessions.isEmpty())
        } finally {
            env.database.close()
        }
    }

    // Scenario 6: Invalid Jalali date error in form (e.g. 1404/12/30 in non-leap year 1404)
    @Test
    fun scenario06_invalidJalaliDateShowsFieldErrorAndDoesNotPersist() {
        val env = createTestEnv()
        try {
            val subject = runBlocking {
                env.academicRepository.createSubject(title = "زیست‌شناسی", colorHex = "#2E7D32")
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.hasActiveSubjects }

            viewModel.onStartCreateSession()
            viewModel.onEditorSubjectSelected(subject.id)
            viewModel.onEditorModeChanged(ClassSessionFormMode.SPECIFIC_DATE)
            viewModel.onEditorSpecificDateChanged("1404/12/30")
            viewModel.onSaveSession()

            assertTrue(viewModel.uiState.value.isEditorOpen)
            assertNotNull(viewModel.uiState.value.editorErrors.dateError)
            assertTrue(viewModel.uiState.value.editorErrors.dateError!!.contains("معتبر نیست"))
            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertTrue(persisted.isEmpty())
        } finally {
            env.database.close()
        }
    }

    // Scenario 7: Invalid time errors (end <= start AND duration < 15 minutes in UI)
    @Test
    fun scenario07_invalidTimeRangeAndShortDurationBelow15MinutesRejectedInUiValidation() {
        val env = createTestEnv()
        try {
            val subject = runBlocking {
                env.academicRepository.createSubject(title = "ادبیات", colorHex = "#E65100")
            }
            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.hasActiveSubjects }

            // Case A: end <= start
            viewModel.onStartCreateSession()
            viewModel.onEditorSubjectSelected(subject.id)
            viewModel.onEditorStartTimeChanged("10:00")
            viewModel.onEditorEndTimeChanged("10:00")
            viewModel.onSaveSession()
            assertNotNull(viewModel.uiState.value.editorErrors.timeRangeError)
            assertTrue(viewModel.uiState.value.editorErrors.timeRangeError!!.contains("بعد از ساعت شروع"))

            // Case B: duration < 15 minutes (08:00 -> 08:10 = 10 minutes)
            viewModel.onEditorStartTimeChanged("08:00")
            viewModel.onEditorEndTimeChanged("08:10")
            viewModel.onSaveSession()
            assertNotNull(viewModel.uiState.value.editorErrors.timeRangeError)
            assertTrue(viewModel.uiState.value.editorErrors.timeRangeError!!.contains("۱۵"))

            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertTrue(persisted.isEmpty())
        } finally {
            env.database.close()
        }
    }

    // Scenario 8: Conflict error message in Persian with conflicting subject name and time range
    @Test
    fun scenario08_overlappingClassDisplaysDetailedPersianConflictMessageAndBlocksWrite() {
        val env = createTestEnv()
        try {
            val (math, physics) = runBlocking {
                val m = env.academicRepository.createSubject(title = "ریاضی گسسته", colorHex = "#1D5FD6")
                val p = env.academicRepository.createSubject(title = "فیزیک دوازدهم", colorHex = "#00796B")
                env.academicRepository.createClassSession(
                    subjectId = m.id,
                    weekdayIndex = IranWeekday.SATURDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30
                )
                m to p
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.status == WeeklyScheduleLoadStatus.Content }

            viewModel.onStartCreateSession(prefillWeekday = IranWeekday.SATURDAY)
            viewModel.onEditorSubjectSelected(physics.id)
            viewModel.onEditorWeekdaySelected(IranWeekday.SATURDAY)
            viewModel.onEditorStartTimeChanged("09:00")
            viewModel.onEditorEndTimeChanged("10:30")
            viewModel.onSaveSession()

            waitUntil { viewModel.uiState.value.editorErrors.conflictError != null }
            composeTestRule.waitForIdle()

            val conflictMsg = viewModel.uiState.value.editorErrors.conflictError!!
            assertTrue(viewModel.uiState.value.isEditorOpen)
            assertTrue(conflictMsg.contains(math.title))
            assertTrue(conflictMsg.contains("شنبه"))
            assertTrue(conflictMsg.contains("۰۸:۰۰"))
            assertTrue(conflictMsg.contains("۰۹:۳۰"))
            composeTestRule.onNodeWithTag("session_editor_conflict_error").assertIsDisplayed()

            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertEquals(1, persisted.size)
        } finally {
            env.database.close()
        }
    }

    // Scenario 9: Back-to-back sessions without overlap are allowed
    @Test
    fun scenario09_backToBackSessionsWithoutOverlapSucceed() {
        val env = createTestEnv()
        try {
            val (math, physics) = runBlocking {
                val m = env.academicRepository.createSubject(title = "ریاضی", colorHex = "#1D5FD6")
                val p = env.academicRepository.createSubject(title = "فیزیک", colorHex = "#00796B")
                env.academicRepository.createClassSession(
                    subjectId = m.id,
                    weekdayIndex = IranWeekday.SUNDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30
                )
                m to p
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.status == WeeklyScheduleLoadStatus.Content }

            viewModel.onStartCreateSession(prefillWeekday = IranWeekday.SUNDAY)
            viewModel.onEditorSubjectSelected(physics.id)
            viewModel.onEditorWeekdaySelected(IranWeekday.SUNDAY)
            viewModel.onEditorStartTimeChanged("09:30")
            viewModel.onEditorEndTimeChanged("11:00")
            viewModel.onSaveSession()

            waitUntil { !viewModel.uiState.value.isEditorOpen && viewModel.uiState.value.successMessage != null }

            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertEquals(2, persisted.size)
            assertFalse(viewModel.uiState.value.hasActiveConflicts)
            assertEquals(math.id, persisted.minBy { it.startMinuteOfDay }.subjectId)
        } finally {
            env.database.close()
        }
    }

    // Scenario 10: Edit session without conflicting with itself
    @Test
    fun scenario10_editExistingSessionDoesNotConflictWithItself() {
        val env = createTestEnv()
        try {
            val sessionId = runBlocking {
                val subject = env.academicRepository.createSubject(title = "هندسه", colorHex = "#6D4AFF")
                env.academicRepository.createClassSession(
                    subjectId = subject.id,
                    weekdayIndex = IranWeekday.MONDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30,
                    locationOrRoom = "کلاس ۳۰۱"
                ).id
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.status == WeeklyScheduleLoadStatus.Content }

            val item = viewModel.uiState.value.weekDays
                .first { it.weekday == IranWeekday.MONDAY }
                .sessions
                .first { it.sessionId == sessionId }

            viewModel.onStartEditSession(item)
            assertEquals(ClassSessionEditorMode.EDIT, viewModel.uiState.value.editorMode)
            // Overlap with its own old interval [08:00, 09:30) -> [08:15, 09:45)
            viewModel.onEditorStartTimeChanged("08:15")
            viewModel.onEditorEndTimeChanged("09:45")
            viewModel.onEditorLocationChanged("کلاس ۳۰۲")
            viewModel.onSaveSession()

            waitUntil { !viewModel.uiState.value.isEditorOpen && viewModel.uiState.value.successMessage != null }

            val updated = runBlocking { env.academicRepository.getClassSessionById(sessionId) }
            assertNotNull(updated)
            assertEquals(8 * 60 + 15, updated!!.startMinuteOfDay)
            assertEquals(9 * 60 + 45, updated.endMinuteOfDay)
            assertEquals("کلاس ۳۰۲", updated.locationOrRoom)
        } finally {
            env.database.close()
        }
    }

    // Scenario 11: Delete class session with confirmation dialog & real Room deletion
    @Test
    fun scenario11_deleteSessionRequiresConfirmationAndRemovesFromRoom() {
        val env = createTestEnv()
        try {
            val sessionId = runBlocking {
                val subject = env.academicRepository.createSubject(title = "شیمی", colorHex = "#D81B60")
                env.academicRepository.createClassSession(
                    subjectId = subject.id,
                    weekdayIndex = IranWeekday.TUESDAY.indexFromSaturday,
                    startMinuteOfDay = 10 * 60,
                    endMinuteOfDay = 11 * 60 + 30
                ).id
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.status == WeeklyScheduleLoadStatus.Content }
            composeTestRule.waitForIdle()

            // Scroll session card into view, click delete -> dialog appears -> cancel preserves session
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("class_session_card_$sessionId"))
            composeTestRule.onNodeWithTag("class_session_btn_delete_$sessionId").performClick()
            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("session_delete_confirm_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("session_delete_confirm_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("session_delete_btn_cancel").performClick()
            composeTestRule.waitForIdle()
            assertNotNull(runBlocking { env.academicRepository.getClassSessionById(sessionId) })

            // Click delete again -> confirm removes from Room
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("class_session_card_$sessionId"))
            composeTestRule.onNodeWithTag("class_session_btn_delete_$sessionId").performClick()
            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("session_delete_confirm_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("session_delete_btn_confirm").performClick()

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                viewModel.uiState.value.pendingDeleteSession == null &&
                    viewModel.uiState.value.status == WeeklyScheduleLoadStatus.EmptyNoSessions
            }
            assertNull(runBlocking { env.academicRepository.getClassSessionById(sessionId) })
        } finally {
            env.database.close()
        }
    }

    // Scenario 12: Empty state when no active subjects exist -> navigates to Subjects screen
    @Test
    fun scenario12_emptyNoSubjectsStateNavigatesToSubjectsScreen() {
        val env = createTestEnv()
        try {
            val subjectViewModel = SubjectViewModel(env.manageSubjectsUseCase)
            val scheduleFactory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )

            composeTestRule.setContent {
                val subjectsState by subjectViewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        subjectsUiState = subjectsState,
                        subjectsCallbacks = buildSubjectsCallbacks(subjectViewModel),
                        weeklyScheduleViewModelFactory = scheduleFactory
                    )
                }
            }

            composeTestRule.onNodeWithTag(HadafmandDestination.CALENDAR.navTestTag).performClick()
            composeTestRule.onNodeWithTag("calendar_btn_weekly_schedule").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("weekly_schedule_empty_no_subjects")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("weekly_schedule_empty_no_subjects"))
            composeTestRule.onNodeWithTag("weekly_schedule_empty_no_subjects").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("weekly_schedule_fab_add").assertCountEquals(0)

            composeTestRule.onNodeWithTag("weekly_schedule_btn_go_to_subjects").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("screen_subjects")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("screen_subjects").assertIsDisplayed()
        } finally {
            env.database.close()
        }
    }

    // Scenario 13: Subject color (including corrupt hex fallback) and teacherName sourced from SubjectEntity
    @Test
    fun scenario13_displaysSubjectColorAndTeacherNameFromSubjectEntityWithoutPollutingLocation() {
        val env = createTestEnv()
        try {
            // Verify corrupt hex color safely falls back to default color without throwing
            assertEquals(Color(0xFF1D5FD6), SubjectValidation.parseColorOrDefault("#INVALID_HEX"))

            val sessionId = runBlocking {
                val subject = env.academicRepository.createSubject(
                    title = "زیست دوازدهم",
                    colorHex = "#2E7D32",
                    teacherName = "دکتر موسوی"
                )
                env.academicRepository.createClassSession(
                    subjectId = subject.id,
                    weekdayIndex = IranWeekday.TUESDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30,
                    locationOrRoom = "آزمایشگاه ۲"
                ).id
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                viewModel.uiState.value.status == WeeklyScheduleLoadStatus.Content
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("class_session_card_$sessionId"))
            composeTestRule.onNodeWithTag("class_session_card_$sessionId").assertIsDisplayed()
            composeTestRule.onNodeWithText("دبیر: دکتر موسوی", substring = true).assertExists()
            composeTestRule.onNodeWithText("مکان: آزمایشگاه ۲", substring = true).assertExists()

            val rawSession = runBlocking { env.academicRepository.getClassSessionById(sessionId) }
            assertEquals("آزمایشگاه ۲", rawSession?.locationOrRoom)
        } finally {
            env.database.close()
        }
    }

    // Scenario 14: Legacy active conflict detection & UI warning banner after unarchiving a subject
    @Test
    fun scenario14_unarchivingConflictingSubjectSurfacesWarningBannerAndBadges() {
        val env = createTestEnv()
        try {
            val (sessionAId, sessionBId) = runBlocking {
                val subA = env.academicRepository.createSubject(title = "عربی", colorHex = "#0277BD")
                val sA = env.academicRepository.createClassSession(
                    subjectId = subA.id,
                    weekdayIndex = IranWeekday.TUESDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60,
                    endMinuteOfDay = 9 * 60 + 30
                ).id
                // Archive subject A so subject B can legally take the same slot
                env.academicRepository.archiveSubject(subA.id)
                val subB = env.academicRepository.createSubject(title = "دینی", colorHex = "#8E24AA")
                val sB = env.academicRepository.createClassSession(
                    subjectId = subB.id,
                    weekdayIndex = IranWeekday.TUESDAY.indexFromSaturday,
                    startMinuteOfDay = 8 * 60 + 30,
                    endMinuteOfDay = 10 * 60
                ).id
                // Unarchive subject A -> creates a legacy active conflict
                env.academicRepository.unarchiveSubject(subA.id)
                sA to sB
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.hasActiveConflicts }
            composeTestRule.waitForIdle()

            assertEquals(1, viewModel.uiState.value.activeConflicts.size)
            assertTrue(sessionAId in viewModel.uiState.value.conflictingSessionIds)
            assertTrue(sessionBId in viewModel.uiState.value.conflictingSessionIds)

            composeTestRule.onNodeWithTag("weekly_schedule_conflict_banner")
                .assertIsDisplayed()
                .assertTextContains(
                    "تداخل زمانی بین کلاس‌های فعال شناسایی شده است.",
                    substring = true
                )
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("class_session_card_$sessionAId"))
            composeTestRule.onNodeWithTag("class_session_conflict_badge_$sessionAId").assertIsDisplayed()

            // Resolving conflict by deleting session B clears the warning banner
            runBlocking { env.academicRepository.deleteClassSession(sessionBId) }
            waitUntil { !viewModel.uiState.value.hasActiveConflicts }
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("weekly_schedule_conflict_banner").assertCountEquals(0)
        } finally {
            env.database.close()
        }
    }

    // Scenario 15: Displays previously saved timetable reference image on load
    @Test
    fun scenario15_displaysSavedTimetableReferenceImageOnStartup() {
        val env = createTestEnv()
        try {
            runBlocking {
                env.academicRepository.createSubject(title = "زبان انگلیسی", colorHex = "#455A64")
                val saveResult = env.manageTimetableImageUseCase.saveTimetableImage(
                    TimetableImageSource.fromBytes(createValidPngBytes(), declaredMimeType = "image/png")
                )
                assertTrue(saveResult is TimetableImageSaveResult.Success)
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                viewModel.uiState.value.timetableImageState is TimetableImageState.Available
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("weekly_schedule_timetable_image_card"))
            composeTestRule.onNodeWithTag("timetable_image_preview").assertExists()
            composeTestRule.onNodeWithTag("timetable_image_btn_replace").assertExists()
            composeTestRule.onNodeWithTag("timetable_image_btn_remove").assertExists()
        } finally {
            env.database.close()
        }
    }

    // Scenario 16: Pick image -> Preview -> Cancel preserves previous saved image intact
    @Test
    fun scenario16_pickImagePreviewAndCancelPreservesExistingSavedImage() {
        val env = createTestEnv()
        try {
            val originalMetadata = runBlocking {
                env.academicRepository.createSubject(title = "ریاضی", colorHex = "#1D5FD6")
                val res = env.manageTimetableImageUseCase.saveTimetableImage(
                    TimetableImageSource.fromBytes(createValidPngBytes(color = 0xFF1D5FD6.toInt()), "image/png")
                ) as TimetableImageSaveResult.Success
                res.metadata
            }
            val newPickedFile = writeTempPngFile(env.tempDir, "picked_new.png", color = 0xFF2E7D32.toInt())

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {},
                        onLaunchImagePickerOverride = { deliver -> deliver(Uri.fromFile(newPickedFile)) }
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                viewModel.uiState.value.timetableImageState is TimetableImageState.Available
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("weekly_schedule_timetable_image_card"))
            composeTestRule.onNodeWithTag("timetable_image_btn_replace").performClick()
            composeTestRule.waitForIdle()

            // Preview confirmation dialog shown
            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("timetable_image_confirm_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("timetable_image_confirm_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("timetable_image_confirm_cancel").performClick()
            composeTestRule.waitForIdle()

            // Original saved image and SHA-256 remain completely unchanged
            val afterState = runBlocking { env.manageTimetableImageUseCase.loadTimetableImageState() }
            assertTrue(afterState is TimetableImageState.Available)
            assertEquals(originalMetadata.sha256Hex, (afterState as TimetableImageState.Available).metadata.sha256Hex)
            assertEquals(originalMetadata.fileName, afterState.metadata.fileName)
        } finally {
            env.database.close()
        }
    }

    // Scenario 17: Pick image -> Preview -> Confirm saves atomically into TimetableImageStore
    @Test
    fun scenario17_pickImagePreviewAndConfirmSavesIntoTimetableImageStore() {
        val env = createTestEnv()
        try {
            runBlocking {
                env.academicRepository.createSubject(title = "فیزیک", colorHex = "#00796B")
            }
            val pickedFile = writeTempPngFile(env.tempDir, "fresh_timetable.png", color = 0xFF6D4AFF.toInt())

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {},
                        onLaunchImagePickerOverride = { deliver -> deliver(Uri.fromFile(pickedFile)) }
                    )
                }
            }

            waitUntil { !viewModel.uiState.value.isTimetableImageLoading }
            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("timetable_image_btn_pick"))
            composeTestRule.onNodeWithTag("timetable_image_btn_pick").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("timetable_image_confirm_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("timetable_image_confirm_save").performClick()

            waitUntil {
                viewModel.uiState.value.timetableImageState is TimetableImageState.Available &&
                    viewModel.uiState.value.pendingImagePreviewUriString == null
            }

            val persisted = runBlocking { env.manageTimetableImageUseCase.loadTimetableImageState() }
            assertTrue(persisted is TimetableImageState.Available)
            val available = persisted as TimetableImageState.Available
            assertTrue(available.file.exists())
            assertEquals("image/png", available.metadata.mimeType)
            assertEquals(WeeklyScheduleViewModel.MSG_IMAGE_SAVED, viewModel.uiState.value.successMessage)
        } finally {
            env.database.close()
        }
    }

    // Scenario 18: Coil decode error renders safe fallback without crashing or auto-deleting stored file (P3E2-INFO-01)
    @Test
    fun scenario18_coilDecodeErrorShowsSafeFallbackWithoutCrashOrAutoDelete() {
        val env = createTestEnv()
        try {
            val saved = runBlocking {
                env.academicRepository.createSubject(title = "شیمی", colorHex = "#D81B60")
                env.manageTimetableImageUseCase.saveTimetableImage(
                    TimetableImageSource.fromBytes(createValidPngBytes(), "image/png")
                ) as TimetableImageSaveResult.Success
            }

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(viewModel),
                        onNavigateBack = {}
                    )
                }
            }

            waitUntil { viewModel.uiState.value.timetableImageState is TimetableImageState.Available }
            val availableState = viewModel.uiState.value.timetableImageState as TimetableImageState.Available
            val fileKey = WeeklyScheduleViewModel.buildTimetableImageFileKey(availableState)

            // Trigger Coil onError callback
            viewModel.onTimetableImageDecodeError(fileKey)
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("weekly_schedule_list")
                .performScrollToNode(hasTestTag("timetable_image_decode_error_fallback"))
            composeTestRule.onNodeWithTag("timetable_image_decode_error_fallback").assertIsDisplayed()
            composeTestRule.onNodeWithTag("timetable_image_btn_replace").assertIsDisplayed()
            composeTestRule.onNodeWithTag("timetable_image_btn_remove").assertIsDisplayed()

            // Stored file and DataStore metadata MUST NOT be auto-deleted
            assertTrue(saved.file.exists())
            val reloaded = runBlocking { env.manageTimetableImageUseCase.loadTimetableImageState() }
            assertTrue(reloaded is TimetableImageState.Available)
        } finally {
            env.database.close()
        }
    }

    // Scenario 19: Replace and remove timetable reference image
    @Test
    fun scenario19_replaceAndRemoveTimetableImageUpdatesStoreAndCleansUpFiles() {
        val env = createTestEnv()
        try {
            val firstSaved = runBlocking {
                env.academicRepository.createSubject(title = "ادبیات", colorHex = "#E65100")
                env.manageTimetableImageUseCase.saveTimetableImage(
                    TimetableImageSource.fromBytes(createValidPngBytes(color = 0xFF1D5FD6.toInt()), "image/png")
                ) as TimetableImageSaveResult.Success
            }
            val secondBytes = createValidPngBytes(width = 32, height = 32, color = 0xFFC62828.toInt())

            val viewModel = WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            waitUntil { viewModel.uiState.value.timetableImageState is TimetableImageState.Available }

            // Replace
            viewModel.onConfirmSaveTimetableImage(
                TimetableImageSource.fromBytes(secondBytes, declaredMimeType = "image/png")
            )
            waitUntil {
                val state = viewModel.uiState.value.timetableImageState
                state is TimetableImageState.Available &&
                    state.metadata.fileName != firstSaved.metadata.fileName
            }
            val replaced = viewModel.uiState.value.timetableImageState as TimetableImageState.Available
            assertNotEquals(firstSaved.metadata.sha256Hex, replaced.metadata.sha256Hex)
            assertFalse(firstSaved.file.exists())
            assertTrue(replaced.file.exists())

            // Remove via confirmation flow
            viewModel.onRequestRemoveTimetableImage()
            assertTrue(viewModel.uiState.value.pendingRemoveImageConfirmation)
            viewModel.onConfirmRemoveTimetableImage()
            waitUntil {
                viewModel.uiState.value.timetableImageState is TimetableImageState.NoImage &&
                    !viewModel.uiState.value.pendingRemoveImageConfirmation
            }
            assertFalse(replaced.file.exists())
            assertEquals(
                TimetableImageState.NoImage,
                runBlocking { env.manageTimetableImageUseCase.loadTimetableImageState() }
            )
        } finally {
            env.database.close()
        }
    }

    // Scenario 20: Enter from CalendarScreen -> WeeklyScheduleScreen -> back & origin tab CALENDAR preserved
    @Test
    fun scenario20_enterFromCalendarPreservesCalendarTabAndReturnsCleanly() {
        val env = createTestEnv()
        try {
            runBlocking { env.academicRepository.createSubject(title = "ریاضی", colorHex = "#1D5FD6") }
            val scheduleFactory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )

            composeTestRule.setContent {
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        weeklyScheduleViewModelFactory = scheduleFactory
                    )
                }
            }

            composeTestRule.onNodeWithTag(HadafmandDestination.CALENDAR.navTestTag).performClick()
            composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()

            composeTestRule.onNodeWithTag("calendar_btn_weekly_schedule").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("screen_weekly_schedule").assertIsDisplayed()
            composeTestRule.onNodeWithTag(HadafmandDestination.CALENDAR.navTestTag).assertIsSelected()

            // Return via top-bar back button
            composeTestRule.onNodeWithTag("weekly_schedule_back_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()

            // Re-enter and return by clicking CALENDAR origin tab
            composeTestRule.onNodeWithTag("calendar_btn_weekly_schedule").performClick()
            composeTestRule.onNodeWithTag("screen_weekly_schedule").assertIsDisplayed()
            composeTestRule.onNodeWithTag(HadafmandDestination.CALENDAR.navTestTag).performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()
        } finally {
            env.database.close()
        }
    }

    // Scenario 21: Enter from ProfileScreen -> WeeklyScheduleScreen -> back & origin tab PROFILE preserved
    @Test
    fun scenario21_enterFromProfilePreservesProfileTabAndReturnsCleanly() {
        val env = createTestEnv()
        try {
            runBlocking { env.academicRepository.createSubject(title = "فیزیک", colorHex = "#00796B") }
            val scheduleFactory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )

            composeTestRule.setContent {
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        weeklyScheduleViewModelFactory = scheduleFactory
                    )
                }
            }

            composeTestRule.onNodeWithTag(HadafmandDestination.PROFILE.navTestTag).performClick()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("profile_btn_weekly_schedule"))
            composeTestRule.onNodeWithTag("profile_btn_weekly_schedule").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("screen_weekly_schedule").assertIsDisplayed()
            composeTestRule.onNodeWithTag(HadafmandDestination.PROFILE.navTestTag).assertIsSelected()

            // Return via back button
            composeTestRule.onNodeWithTag("weekly_schedule_back_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()

            // Re-enter and return by tapping PROFILE origin tab
            composeTestRule.onNodeWithTag("profile_list")
                .performScrollToNode(hasTestTag("profile_btn_weekly_schedule"))
            composeTestRule.onNodeWithTag("profile_btn_weekly_schedule").performClick()
            composeTestRule.onNodeWithTag("screen_weekly_schedule").assertIsDisplayed()
            composeTestRule.onNodeWithTag(HadafmandDestination.PROFILE.navTestTag).performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
        } finally {
            env.database.close()
        }
    }

    // Scenario 22: Exact 5 main tabs preserved without adding a 6th tab
    @Test
    fun scenario22_exactFiveMainNavigationTabsPreserved() {
        val env = createTestEnv()
        try {
            val scheduleFactory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            assertEquals(5, HadafmandDestination.entries.size)

            composeTestRule.setContent {
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        weeklyScheduleViewModelFactory = scheduleFactory
                    )
                }
            }

            HadafmandDestination.entries.forEach { destination ->
                composeTestRule.onNodeWithTag(destination.navTestTag).assertIsDisplayed()
            }
        } finally {
            env.database.close()
        }
    }

    // Scenario 23: State preserved across Configuration Changes + AppContainer Singleton TimetableImageStore (P3E2-LOW-01)
    @Test
    fun scenario23_stateSurvivesConfigurationChangeAndAppContainerExposesSingletonStore() {
        val env = createTestEnv()
        try {
            runBlocking { env.academicRepository.createSubject(title = "شیمی", colorHex = "#6D4AFF") }

            // Verify P3E2-LOW-01: AppContainer holds a single lazy TimetableImageStore instance
            val container = AppContainer(context)
            assertSame(container.timetableImageStore, container.timetableImageStore)
            assertSame(container.manageTimetableImageUseCase, container.manageTimetableImageUseCase)
            assertSame(container.manageWeeklyScheduleUseCase, container.manageWeeklyScheduleUseCase)

            // Simulate configuration change retaining the same ViewModelStore (like NavBackStackEntry)
            val retainedStore = ViewModelStore()
            val factory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )
            val vmBeforeConfigChange = ViewModelProvider(retainedStore, factory)[WeeklyScheduleViewModel::class.java]
            waitUntil { vmBeforeConfigChange.uiState.value.hasActiveSubjects }

            vmBeforeConfigChange.onViewModeSelected(WeeklyScheduleViewMode.WEEKLY)
            vmBeforeConfigChange.onNextWeek()
            vmBeforeConfigChange.onStartCreateSession(prefillWeekday = IranWeekday.WEDNESDAY)
            vmBeforeConfigChange.onEditorLocationChanged("اتاق کنفرانس")
            waitUntil { !vmBeforeConfigChange.uiState.value.isViewingCurrentWeek }

            var configTick by mutableStateOf(0)
            composeTestRule.setContent {
                // Force full composition rebuild simulating orientation/theme change while ViewModelStore survives
                val currentTick = configTick
                val vm = ViewModelProvider(retainedStore, factory)[WeeklyScheduleViewModel::class.java]
                val state by vm.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = currentTick % 2 == 1, forceRtl = true) {
                    WeeklyScheduleScreen(
                        uiState = state,
                        callbacks = buildCallbacks(vm),
                        onNavigateBack = {}
                    )
                }
            }

            configTick = 1
            composeTestRule.waitForIdle()

            val vmAfterConfigChange = ViewModelProvider(retainedStore, factory)[WeeklyScheduleViewModel::class.java]
            assertSame(vmBeforeConfigChange, vmAfterConfigChange)
            assertEquals(WeeklyScheduleViewMode.WEEKLY, vmAfterConfigChange.uiState.value.viewMode)
            assertFalse(vmAfterConfigChange.uiState.value.isViewingCurrentWeek)
            assertTrue(vmAfterConfigChange.uiState.value.isEditorOpen)
            assertEquals("اتاق کنفرانس", vmAfterConfigChange.uiState.value.editorForm.locationText)
            composeTestRule.onNodeWithTag("session_editor_dialog").assertIsDisplayed()

            retainedStore.clear()
        } finally {
            env.database.close()
        }
    }

    // Scenario 24: Exiting and re-entering WeeklyScheduleScreen clears stale success banners and drafts
    @Test
    fun scenario24_exitingAndReenteringScreenDoesNotReplayOldSuccessBannerOrDraftForm() {
        val env = createTestEnv()
        try {
            val subject = runBlocking {
                env.academicRepository.createSubject(title = "حسابان", colorHex = "#1D5FD6")
            }
            val scheduleFactory = WeeklyScheduleViewModel.Factory(
                manageWeeklyScheduleUseCase = env.manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = env.manageTimetableImageUseCase
            )

            composeTestRule.setContent {
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandAppShell(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        weeklyScheduleViewModelFactory = scheduleFactory
                    )
                }
            }

            // Enter from Calendar
            composeTestRule.onNodeWithTag(HadafmandDestination.CALENDAR.navTestTag).performClick()
            composeTestRule.onNodeWithTag("calendar_btn_weekly_schedule").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("weekly_schedule_fab_add")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Create a session so a success banner is shown
            composeTestRule.onNodeWithTag("weekly_schedule_fab_add").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("session_editor_subject_${subject.id}").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("session_editor_btn_save").performScrollTo().performClick()

            composeTestRule.waitUntil(5_000L) {
                drainMainLooper()
                composeTestRule.onAllNodesWithTag("weekly_schedule_success_banner")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("weekly_schedule_success_banner").assertIsDisplayed()

            // Also open a half-filled editor then leave via cancel
            composeTestRule.onNodeWithTag("weekly_schedule_fab_add").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("session_editor_input_location").performScrollTo()
            composeTestRule.onNodeWithTag("session_editor_input_location").performTextClearance()
            composeTestRule.onNodeWithTag("session_editor_input_location").performTextInput("پیش‌نویس قدیمی")
            composeTestRule.onNodeWithTag("session_editor_btn_cancel").performScrollTo().performClick()

            // Exit WeeklyScheduleScreen back to Calendar (pops route-scoped NavBackStackEntry!)
            composeTestRule.onNodeWithTag("weekly_schedule_back_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()

            // Re-enter WeeklyScheduleScreen -> fresh ViewModel must NOT replay old success banner or draft
            composeTestRule.onNodeWithTag("calendar_btn_weekly_schedule").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_weekly_schedule").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("weekly_schedule_success_banner").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("session_editor_dialog").assertCountEquals(0)

            // Verify persisted session from first visit is still loaded cleanly from Room
            val persisted = runBlocking { env.academicRepository.observeAllClassSessions().first() }
            assertEquals(1, persisted.size)
        } finally {
            env.database.close()
        }
    }
}
