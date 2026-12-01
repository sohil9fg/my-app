package com.hadafmand.app.onboarding

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandMigrations
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase
import com.hadafmand.app.ui.navigation.HadafmandRoot
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingCallbacks
import com.hadafmand.app.ui.onboarding.OnboardingFormInput
import com.hadafmand.app.ui.onboarding.OnboardingGateStatus
import com.hadafmand.app.ui.onboarding.OnboardingStep
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.onboarding.OnboardingValidationException
import com.hadafmand.app.ui.onboarding.OnboardingValidationResult
import com.hadafmand.app.ui.onboarding.OnboardingViewModel
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Phase 3 Sub-phase B comprehensive Onboarding, Validation, ViewModel, Room/DataStore Persistence,
 * SchoolClock/SystemMetadata Synchronization, Failure Rollback, Restart Recovery, and Compose
 * Navigation integration tests running on real SQLite & DataStore via Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class OnboardingFlowAndPersistenceTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private val dbFilesToCleanup = mutableListOf<String>()
    private val tempFilesToCleanup = mutableListOf<File>()
    private val scopesToCancel = mutableListOf<CoroutineScope>()

    // Fixed deterministic school date: 15 Aban 1404 (academic year 1404-1405)
    private val calendarEngine = JalaliCalendarEngine()
    private val aban1404UtcMillis: Long = SchoolClock(calendarEngine).toEpochUtcMillis(
        jalaliDate = JalaliDate(1404, 8, 15),
        minuteOfDay = 10 * 60
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        scopesToCancel.forEach { closeScopeAndAwait(it) }
        scopesToCancel.clear()
        dbFilesToCleanup.forEach { context.deleteDatabase(it) }
        dbFilesToCleanup.clear()
        tempFilesToCleanup.forEach { runCatching { it.delete() } }
        tempFilesToCleanup.clear()
    }

    private fun closeScopeAndAwait(scope: CoroutineScope) {
        scope.cancel()
        runBlocking {
            scope.coroutineContext[Job]?.join()
        }
    }

    private fun openPersistentDb(
        dbName: String = "hadafmand_onboarding_${UUID.randomUUID()}.db",
        clock: SchoolClock
    ): HadafmandDatabase {
        if (dbName !in dbFilesToCleanup) {
            dbFilesToCleanup += dbName
        }
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(*HadafmandMigrations.ALL_MIGRATIONS)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { clock.currentEpochUtcMillis() },
                    generationIdProvider = { "gen-p3b-test" }
                )
            )
            .allowMainThreadQueries()
            .build()
    }

    private fun createIsolatedStudyPreferencesRepo(
        file: File = File(context.cacheDir, "study_prefs_${UUID.randomUUID()}.preferences_pb")
    ): Pair<StudyPreferencesRepository, CoroutineScope> {
        if (file !in tempFilesToCleanup) {
            tempFilesToCleanup += file
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopesToCancel += scope
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        return StudyPreferencesRepository(dataStore) to scope
    }

    private fun buildCallbacks(vm: OnboardingViewModel): OnboardingCallbacks = OnboardingCallbacks(
        onDisplayNameChanged = vm::onDisplayNameChanged,
        onEducationStageSelected = vm::onEducationStageSelected,
        onGradeLevelSelected = vm::onGradeLevelSelected,
        onStudyFieldChanged = vm::onStudyFieldChanged,
        onSchoolNameChanged = vm::onSchoolNameChanged,
        onAcademicYearChanged = vm::onAcademicYearChanged,
        onDailyTargetTextChanged = vm::onDailyTargetTextChanged,
        onDailyTargetUnitChanged = vm::onDailyTargetUnitChanged,
        onDailyTargetPresetSelected = vm::onDailyTargetPresetSelected,
        onPreferredStudyStartChanged = vm::onPreferredStudyStartChanged,
        onPreferredStudyEndChanged = vm::onPreferredStudyEndChanged,
        onSchoolTimeZoneChanged = vm::onSchoolTimeZoneChanged,
        onNextStep = vm::onNextStep,
        onPreviousStep = vm::onPreviousStep,
        onSubmit = vm::onSubmitOnboarding,
        onDismissError = vm::onDismissError
    )

    private fun waitForCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out after ${timeoutMs}ms waiting for expected state")
            }
            Thread.sleep(20L)
        }
    }

    // Test 1: First launch without profile shows Onboarding (never Home)
    @Test
    fun firstLaunchWithoutProfile_showsOnboardingAndNeverHome() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)
            val viewModel = OnboardingViewModel(useCase)

            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandRoot(
                        onboardingUiState = state,
                        onboardingCallbacks = buildCallbacks(viewModel),
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {}
                    )
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                viewModel.uiState.value.status == OnboardingGateStatus.OnboardingRequired
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("screen_onboarding").assertIsDisplayed()
            composeTestRule.onNodeWithTag("onboarding_step_1").assertIsDisplayed()
            assertEquals("1404", viewModel.uiState.value.form.academicYearText)
            assertEquals(SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID, viewModel.uiState.value.form.schoolTimeZoneId)
        } finally {
            db.close()
        }
    }

    // Test 2: Complete Onboarding successfully (Upper Secondary via full Compose UI + Lower Secondary without studyField)
    @Test
    fun completeOnboarding_persistsUpperSecondaryProfileAndPreferences_andLowerSecondaryWithoutField() {
        // Case A: Upper secondary student via full multi-step Compose UI
        val clockA = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbA = openPersistentDb(clock = clockA)
        try {
            val metadataRepo = MetadataRepository(dbA, dbA.systemMetadataDao(), dbA.studentProfileDao(), clockA)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clockA)
            val viewModel = OnboardingViewModel(useCase)

            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandRoot(
                        onboardingUiState = state,
                        onboardingCallbacks = buildCallbacks(viewModel),
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {}
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                viewModel.uiState.value.status == OnboardingGateStatus.OnboardingRequired
            }
            composeTestRule.waitForIdle()

            // Step 1: Name, Upper Secondary, Grade 12, Math-Physics, optional School Name
            composeTestRule.onNodeWithTag("onboarding_input_display_name").performTextInput("سارا محمدی")
            composeTestRule.onNodeWithTag("onboarding_stage_upper").performScrollTo().performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("onboarding_grade_12").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("onboarding_field_0").performScrollTo().performClick() // ریاضی فیزیک
            composeTestRule.onNodeWithTag("onboarding_input_school_name").performScrollTo().performTextInput("دبیرستان فرزانگان")
            composeTestRule.onNodeWithTag("onboarding_button_next").performClick()
            composeTestRule.waitForIdle()

            // Step 2: Switch daily target to Hours, enter Persian digits ۲.۵ (150 min), adjust study start +30m
            composeTestRule.onNodeWithTag("onboarding_step_2").assertIsDisplayed()
            composeTestRule.onNodeWithTag("onboarding_unit_hours").performScrollTo().performClick()
            composeTestRule.onNodeWithTag("onboarding_input_daily_target").performScrollTo().performTextClearance()
            composeTestRule.onNodeWithTag("onboarding_input_daily_target").performTextInput("۲.۵")
            composeTestRule.onNodeWithTag("onboarding_study_start_plus").performScrollTo().performClick() // 16:30
            composeTestRule.onNodeWithTag("onboarding_button_next").performClick()
            composeTestRule.waitForIdle()

            // Step 3: Review & Submit
            composeTestRule.onNodeWithTag("onboarding_step_3").assertIsDisplayed()
            composeTestRule.onNodeWithTag("onboarding_button_submit").performClick()

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                viewModel.uiState.value.status == OnboardingGateStatus.Completed
            }
            composeTestRule.waitForIdle()

            // Must enter Home automatically
            composeTestRule.onNodeWithTag("screen_home").assertIsDisplayed()

            // Verify persisted Room profile + DataStore study preferences
            runBlocking {
                val savedProfile = metadataRepo.getStudentProfile()
                assertNotNull(savedProfile)
                assertEquals("سارا محمدی", savedProfile!!.displayName)
                assertEquals("متوسطه دوم", savedProfile.educationStage)
                assertEquals(12, savedProfile.gradeLevel)
                assertEquals("ریاضی فیزیک", savedProfile.studyField)
                assertEquals(1404, savedProfile.academicYearJalali)
                assertEquals(150, savedProfile.dailyStudyTargetMinutes)
                assertEquals("Asia/Tehran", savedProfile.schoolTimeZoneId)

                val savedPrefs = studyPrefsRepo.getStudyPreferences()
                assertEquals("دبیرستان فرزانگان", savedPrefs.schoolName)
                assertEquals(16 * 60 + 30, savedPrefs.preferredStudyStartMinuteOfDay)
                assertEquals(21 * 60, savedPrefs.preferredStudyEndMinuteOfDay)
            }
        } finally {
            dbA.close()
        }

        // Case B: Lower secondary student — studyField NOT required and schoolName optional
        val clockB = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbB = openPersistentDb(clock = clockB)
        try {
            val metadataRepo = MetadataRepository(dbB, dbB.systemMetadataDao(), dbB.studentProfileDao(), clockB)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clockB)

            runBlocking {
                useCase.execute(
                    OnboardingFormInput(
                        displayName = "کیان راد",
                        educationStage = EducationStage.LOWER_SECONDARY,
                        gradeLevel = 8,
                        studyField = "", // Not required for lower secondary!
                        schoolName = "", // Optional!
                        academicYearText = "1404",
                        dailyTargetText = "90",
                        dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                        preferredStudyStartMinuteOfDay = 15 * 60,
                        preferredStudyEndMinuteOfDay = 19 * 60,
                        schoolTimeZoneId = "Asia/Tehran"
                    )
                )

                val savedProfile = metadataRepo.getStudentProfile()!!
                assertEquals("متوسطه اول", savedProfile.educationStage)
                assertEquals(8, savedProfile.gradeLevel)
                assertEquals(OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD, savedProfile.studyField)
                assertEquals(90, savedProfile.dailyStudyTargetMinutes)

                val savedPrefs = studyPrefsRepo.getStudyPreferences()
                assertNull(savedPrefs.schoolName)
                assertEquals(15 * 60, savedPrefs.preferredStudyStartMinuteOfDay)
                assertEquals(19 * 60, savedPrefs.preferredStudyEndMinuteOfDay)
            }
        } finally {
            dbB.close()
        }
    }

    // Test 3 & Test 4: Close & reopen persistent DB enters Home directly and prevents Onboarding replay/overwrite
    @Test
    fun reopenAfterCompletedOnboarding_entersHomeDirectly_andPreventsReplayOrOverwrite() {
        val dbName = "hadafmand_reopen_onboarding_${UUID.randomUUID()}.db"
        val prefsFile = File(context.cacheDir, "reopen_prefs_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFile

        // Session 1: Complete Onboarding, close DB and DataStore cleanly (simulating full app termination)
        val clock1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db1 = openPersistentDb(dbName = dbName, clock = clock1)
        val (studyPrefsRepo1, scope1) = createIsolatedStudyPreferencesRepo(prefsFile)
        try {
            val metadataRepo1 = MetadataRepository(db1, db1.systemMetadataDao(), db1.studentProfileDao(), clock1)
            val useCase1 = CompleteOnboardingUseCase(metadataRepo1, studyPrefsRepo1, clock1)

            runBlocking {
                useCase1.execute(
                    OnboardingFormInput(
                        displayName = "مهدی کریمی",
                        educationStage = EducationStage.UPPER_SECONDARY,
                        gradeLevel = 11,
                        studyField = "علوم تجربی",
                        schoolName = "علامه حلی",
                        academicYearText = "1404",
                        dailyTargetText = "180",
                        dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                        preferredStudyStartMinuteOfDay = 17 * 60,
                        preferredStudyEndMinuteOfDay = 22 * 60,
                        schoolTimeZoneId = "Asia/Tehran"
                    )
                )
                assertTrue(useCase1.isOnboardingCompleted())
            }
        } finally {
            db1.close()
            closeScopeAndAwait(scope1)
        }

        // Session 2: Fresh DB handle, fresh DataStore, fresh Repository, fresh ViewModel -> enters Home directly
        val clock2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db2 = openPersistentDb(dbName = dbName, clock = clock2)
        try {
            val metadataRepo2 = MetadataRepository(db2, db2.systemMetadataDao(), db2.studentProfileDao(), clock2)
            val (studyPrefsRepo2, _) = createIsolatedStudyPreferencesRepo(prefsFile)
            val useCase2 = CompleteOnboardingUseCase(metadataRepo2, studyPrefsRepo2, clock2)
            val viewModel2 = OnboardingViewModel(useCase2)

            composeTestRule.setContent {
                val state by viewModel2.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    HadafmandRoot(
                        onboardingUiState = state,
                        onboardingCallbacks = buildCallbacks(viewModel2),
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {}
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                viewModel2.uiState.value.status == OnboardingGateStatus.Completed
            }
            composeTestRule.waitForIdle()

            // Must land straight on Home without displaying Onboarding
            composeTestRule.onNodeWithTag("screen_home").assertIsDisplayed()

            // Attempting to re-run Onboarding must be rejected and NEVER overwrite existing student profile
            runBlocking {
                var overwriteBlocked = false
                try {
                    useCase2.execute(
                        OnboardingFormInput(
                            displayName = "کاربر جایگزین",
                            educationStage = EducationStage.LOWER_SECONDARY,
                            gradeLevel = 7,
                            academicYearText = "1404",
                            dailyTargetText = "60",
                            schoolTimeZoneId = "Asia/Tehran"
                        )
                    )
                } catch (_: IllegalStateException) {
                    overwriteBlocked = true
                }
                assertTrue("Existing completed profile must not be overwritten by Onboarding", overwriteBlocked)
                assertEquals("مهدی کریمی", metadataRepo2.getStudentProfile()?.displayName)
                assertEquals("علامه حلی", studyPrefsRepo2.getStudyPreferences().schoolName)
            }
        } finally {
            db2.close()
        }
    }

    // Test 5: Reject blank and too-short student display name
    @Test
    fun validation_rejectsBlankAndTooShortDisplayName() {
        val blankResult = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "   ",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 7,
                academicYearText = "1404",
                dailyTargetText = "120",
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(blankResult is OnboardingValidationResult.Invalid)
        assertNotNull((blankResult as OnboardingValidationResult.Invalid).errors.displayNameError)

        val shortResult = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "آ",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 7,
                academicYearText = "1404",
                dailyTargetText = "120",
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(shortResult is OnboardingValidationResult.Invalid)
        assertNotNull((shortResult as OnboardingValidationResult.Invalid).errors.displayNameError)
    }

    // Test 6: Reject incompatible grade for selected education stage (and missing study field for upper secondary)
    @Test
    fun validation_rejectsIncompatibleGradeForEducationStage_andMissingUpperSecondaryField() {
        val lowerWithGrade10 = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "نگار احمدی",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 10,
                academicYearText = "1404",
                dailyTargetText = "120",
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(lowerWithGrade10 is OnboardingValidationResult.Invalid)
        assertNotNull((lowerWithGrade10 as OnboardingValidationResult.Invalid).errors.gradeLevelError)

        val upperWithGrade8 = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "نگار احمدی",
                educationStage = EducationStage.UPPER_SECONDARY,
                gradeLevel = 8,
                studyField = "ریاضی فیزیک",
                academicYearText = "1404",
                dailyTargetText = "120",
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(upperWithGrade8 is OnboardingValidationResult.Invalid)
        assertNotNull((upperWithGrade8 as OnboardingValidationResult.Invalid).errors.gradeLevelError)

        val upperWithoutField = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "نگار احمدی",
                educationStage = EducationStage.UPPER_SECONDARY,
                gradeLevel = 11,
                studyField = "   ",
                academicYearText = "1404",
                dailyTargetText = "120",
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(upperWithoutField is OnboardingValidationResult.Invalid)
        assertNotNull((upperWithoutField as OnboardingValidationResult.Invalid).errors.studyFieldError)
    }

    // Test 7: Reject invalid academic year AND prove dynamic SchoolClock year computation (no hardcoding)
    @Test
    fun validation_rejectsInvalidAcademicYear_andComputesDefaultDynamicallyFromSchoolClock() = runBlocking {
        // Clock set to Mehr 1406 -> academic year must dynamically resolve to 1406 (not hardcoded 1404)
        val mehr1406Millis = SchoolClock(calendarEngine).toEpochUtcMillis(
            jalaliDate = JalaliDate(1406, 7, 5),
            minuteOfDay = 9 * 60
        )
        val clock1406 = SchoolClock(calendarEngine, nowUtcMillisProvider = { mehr1406Millis })
        val db = openPersistentDb(clock = clock1406)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock1406)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock1406)
            val defaults = useCase.loadInitialDefaults()
            assertEquals(1406, defaults.suggestedAcademicYearJalali)
        } finally {
            db.close()
        }

        for (badYear in listOf("2025", "1300", "1500", "abc", "")) {
            val res = OnboardingValidation.validateAll(
                input = OnboardingFormInput(
                    displayName = "امیر حسینی",
                    educationStage = EducationStage.LOWER_SECONDARY,
                    gradeLevel = 9,
                    academicYearText = badYear,
                    dailyTargetText = "120",
                    schoolTimeZoneId = "Asia/Tehran"
                ),
                referenceAcademicYear = 1404
            )
            assertTrue("Academic year '$badYear' must be rejected", res is OnboardingValidationResult.Invalid)
            assertNotNull((res as OnboardingValidationResult.Invalid).errors.academicYearError)
        }
    }

    // Test 8: Reject out-of-range daily study target AND invalid study time range
    @Test
    fun validation_rejectsOutOfRangeDailyStudyTarget_andInvalidStudyWindow() {
        for (badMinutes in listOf("0", "-10", "14", "961", "2000", "xyz")) {
            val res = OnboardingValidation.validateAll(
                input = OnboardingFormInput(
                    displayName = "آوا نادری",
                    educationStage = EducationStage.LOWER_SECONDARY,
                    gradeLevel = 7,
                    academicYearText = "1404",
                    dailyTargetText = badMinutes,
                    dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                    schoolTimeZoneId = "Asia/Tehran"
                ),
                referenceAcademicYear = 1404
            )
            assertTrue("Target '$badMinutes' min must be rejected", res is OnboardingValidationResult.Invalid)
            assertNotNull((res as OnboardingValidationResult.Invalid).errors.dailyTargetError)
        }

        for (badHours in listOf("0.1", "17", "-2")) {
            val res = OnboardingValidation.validateAll(
                input = OnboardingFormInput(
                    displayName = "آوا نادری",
                    educationStage = EducationStage.LOWER_SECONDARY,
                    gradeLevel = 7,
                    academicYearText = "1404",
                    dailyTargetText = badHours,
                    dailyTargetUnit = DailyTargetInputUnit.HOURS,
                    schoolTimeZoneId = "Asia/Tehran"
                ),
                referenceAcademicYear = 1404
            )
            assertTrue("Target '$badHours' hr must be rejected", res is OnboardingValidationResult.Invalid)
            assertNotNull((res as OnboardingValidationResult.Invalid).errors.dailyTargetError)
        }

        val invertedWindow = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "آوا نادری",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 7,
                academicYearText = "1404",
                dailyTargetText = "120",
                preferredStudyStartMinuteOfDay = 20 * 60,
                preferredStudyEndMinuteOfDay = 18 * 60,
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(invertedWindow is OnboardingValidationResult.Invalid)
        assertNotNull((invertedWindow as OnboardingValidationResult.Invalid).errors.studyTimeRangeError)

        val tooShortWindow = OnboardingValidation.validateAll(
            input = OnboardingFormInput(
                displayName = "آوا نادری",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 7,
                academicYearText = "1404",
                dailyTargetText = "120",
                preferredStudyStartMinuteOfDay = 18 * 60,
                preferredStudyEndMinuteOfDay = 18 * 60 + 15,
                schoolTimeZoneId = "Asia/Tehran"
            ),
            referenceAcademicYear = 1404
        )
        assertTrue(tooShortWindow is OnboardingValidationResult.Invalid)
        assertNotNull((tooShortWindow as OnboardingValidationResult.Invalid).errors.studyTimeRangeError)
    }

    // Test 9: Reject invalid school timezone ID (zero writes to DB or SchoolClock)
    @Test
    fun validation_rejectsInvalidSchoolTimeZoneId_withoutMutatingDbOrSchoolClock() = runBlocking {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)

            for (badZone in listOf("", "   ", "Invalid/Zone", "Tehran", "Mars/Olympus")) {
                var rejected = false
                try {
                    useCase.execute(
                        OnboardingFormInput(
                            displayName = "رضا علوی",
                            educationStage = EducationStage.LOWER_SECONDARY,
                            gradeLevel = 8,
                            academicYearText = "1404",
                            dailyTargetText = "120",
                            schoolTimeZoneId = badZone
                        )
                    )
                } catch (e: OnboardingValidationException) {
                    rejected = e.errors.schoolTimeZoneError != null
                }
                assertTrue("Invalid timezone '$badZone' must be rejected", rejected)
            }

            assertNull(metadataRepo.getStudentProfile())
            assertEquals("Asia/Tehran", clock.currentTimeZoneId())
            assertEquals("Asia/Tehran", metadataRepo.getMetadata()?.schoolTimeZoneId)
        } finally {
            db.close()
        }
    }

    // Test 10: Saving custom timezone synchronizes StudentProfile, SystemMetadata, and SchoolClock across restart
    @Test
    fun completeOnboarding_synchronizesCustomTimeZoneWithProfileSystemMetadataAndSchoolClock() = runBlocking {
        val dbName = "hadafmand_tz_sync_${UUID.randomUUID()}.db"
        val clock1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db1 = openPersistentDb(dbName = dbName, clock = clock1)
        try {
            val metadataRepo1 = MetadataRepository(db1, db1.systemMetadataDao(), db1.studentProfileDao(), clock1)
            val (studyPrefsRepo1, _) = createIsolatedStudyPreferencesRepo()
            val useCase1 = CompleteOnboardingUseCase(metadataRepo1, studyPrefsRepo1, clock1)

            useCase1.execute(
                OnboardingFormInput(
                    displayName = "نیلوفر شریفی",
                    educationStage = EducationStage.UPPER_SECONDARY,
                    gradeLevel = 10,
                    studyField = "ادبیات و علوم انسانی",
                    academicYearText = "1404",
                    dailyTargetText = "2",
                    dailyTargetUnit = DailyTargetInputUnit.HOURS,
                    preferredStudyStartMinuteOfDay = 15 * 60,
                    preferredStudyEndMinuteOfDay = 20 * 60,
                    schoolTimeZoneId = "Europe/Berlin"
                )
            )

            assertEquals("Europe/Berlin", clock1.currentTimeZoneId())
            assertEquals("Europe/Berlin", metadataRepo1.getMetadata()?.schoolTimeZoneId)
            assertEquals("Europe/Berlin", metadataRepo1.getStudentProfile()?.schoolTimeZoneId)
        } finally {
            db1.close()
        }

        // Restart: fresh SchoolClock starts at Asia/Tehran until restorePersistedSchoolTimeZone runs
        val clock2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db2 = openPersistentDb(dbName = dbName, clock = clock2)
        try {
            val metadataRepo2 = MetadataRepository(db2, db2.systemMetadataDao(), db2.studentProfileDao(), clock2)
            val restored = metadataRepo2.restorePersistedSchoolTimeZone()
            assertEquals("Europe/Berlin", restored)
            assertEquals("Europe/Berlin", clock2.currentTimeZoneId())
            assertEquals("Europe/Berlin", metadataRepo2.getStudentProfile()?.schoolTimeZoneId)
        } finally {
            db2.close()
        }
    }

    // Test 11: Storage failure during submission rolls back DataStore, keeps DB/SchoolClock intact, surfaces Error state
    @Test
    fun storageFailure_preservesPreviousPreferencesAndProfile_andSurfacesErrorState() {
        val dbName = "hadafmand_failure_rollback_${UUID.randomUUID()}.db"
        val prefsFile = File(context.cacheDir, "failure_prefs_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFile

        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(dbName = dbName, clock = clock)
        val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
        val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo(prefsFile)

        val originalPrefs = StudyPreferences(
            schoolName = "مدرسه قبلی",
            preferredStudyStartMinuteOfDay = 14 * 60,
            preferredStudyEndMinuteOfDay = 18 * 60
        )
        runBlocking {
            studyPrefsRepo.saveStudyPreferences(originalPrefs)
        }

        val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)
        val viewModel = OnboardingViewModel(useCase)

        // Wait for clean initialization while DB is open
        waitForCondition { viewModel.uiState.value.status == OnboardingGateStatus.OnboardingRequired }

        // User fills valid Onboarding data across all steps
        viewModel.onDisplayNameChanged("فرهاد تهرانی")
        viewModel.onEducationStageSelected(EducationStage.LOWER_SECONDARY)
        viewModel.onGradeLevelSelected(9)
        viewModel.onSchoolNameChanged("مدرسه جدید ناموفق")
        viewModel.onAcademicYearChanged("1404")
        viewModel.onDailyTargetTextChanged("150")
        viewModel.onPreferredStudyStartChanged(17 * 60)
        viewModel.onPreferredStudyEndChanged(21 * 60)
        viewModel.onSchoolTimeZoneChanged("Europe/Istanbul")

        // Inject real SQLite failure right before submission by closing DB
        db.close()

        viewModel.onSubmitOnboarding()

        waitForCondition { viewModel.uiState.value.status is OnboardingGateStatus.Error }

        // Verify Error state exposed, form inputs preserved for retry, SchoolClock untouched, and DataStore rolled back!
        assertTrue(viewModel.uiState.value.status is OnboardingGateStatus.Error)
        assertNotNull(viewModel.uiState.value.errorMessage)
        assertEquals("فرهاد تهرانی", viewModel.uiState.value.form.displayName)
        assertEquals("Asia/Tehran", clock.currentTimeZoneId())

        runBlocking {
            val prefsAfterFailure = studyPrefsRepo.getStudyPreferences()
            assertEquals(originalPrefs, prefsAfterFailure)
        }

        // Reopen DB and confirm zero partial profile row was written and metadata timezone is intact
        val reopenedDb = openPersistentDb(dbName = dbName, clock = clock)
        try {
            runBlocking {
                assertNull(reopenedDb.studentProfileDao().getProfile())
                assertEquals("Asia/Tehran", reopenedDb.systemMetadataDao().getMetadata()?.schoolTimeZoneId)
            }
        } finally {
            reopenedDb.close()
        }
    }

    // Test 12: After completing Onboarding, 5-tab Navigation and Theme switching remain 100% functional
    @Test
    fun afterOnboardingCompletion_fiveTabNavigationAndThemeSwitcherWorkIntact() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)

            runBlocking {
                useCase.execute(
                    OnboardingFormInput(
                        displayName = "الناز موسوی",
                        educationStage = EducationStage.LOWER_SECONDARY,
                        gradeLevel = 7,
                        academicYearText = "1404",
                        dailyTargetText = "90",
                        schoolTimeZoneId = "Asia/Tehran"
                    )
                )
            }
            val viewModel = OnboardingViewModel(useCase)
            var currentThemeMode by mutableStateOf(AppThemeMode.LIGHT)

            composeTestRule.setContent {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(
                    darkTheme = currentThemeMode == AppThemeMode.DARK,
                    forceRtl = true
                ) {
                    HadafmandRoot(
                        onboardingUiState = state,
                        onboardingCallbacks = buildCallbacks(viewModel),
                        themeMode = currentThemeMode,
                        onThemeModeChange = { currentThemeMode = it }
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                viewModel.uiState.value.status == OnboardingGateStatus.Completed
            }
            composeTestRule.waitForIdle()

            // Verify all 5 tabs and Theme switcher work identically to Phase 1
            composeTestRule.onNodeWithTag("screen_home").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_calendar").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_assignments").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_assignments").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_smart").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_smart").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_profile").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
            composeTestRule.onNodeWithTag("nav_item_profile").assertIsSelected()

            composeTestRule.onNodeWithTag("theme_option_dark").performClick()
            composeTestRule.waitForIdle()
            assertEquals(AppThemeMode.DARK, currentThemeMode)
        } finally {
            db.close()
        }
    }

    // Test 13: Abrupt exit mid-Onboarding never marks profile completed; back navigation preserves inputs; restart recovery works
    @Test
    fun abruptExitMidOnboarding_neverMarksCompleted_andBackNavigationPreservesDraftInputs() {
        val dbName = "hadafmand_abrupt_exit_${UUID.randomUUID()}.db"
        val prefsFile = File(context.cacheDir, "abrupt_prefs_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFile

        // Run 1: User enters Step 1, moves to Step 2, navigates back to Step 1 (inputs preserved), then app exits abruptly
        val clock1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db1 = openPersistentDb(dbName = dbName, clock = clock1)
        val (studyPrefsRepo1, scope1) = createIsolatedStudyPreferencesRepo(prefsFile)
        try {
            val metadataRepo1 = MetadataRepository(db1, db1.systemMetadataDao(), db1.studentProfileDao(), clock1)
            val useCase1 = CompleteOnboardingUseCase(metadataRepo1, studyPrefsRepo1, clock1)
            val vm1 = OnboardingViewModel(useCase1)

            waitForCondition { vm1.uiState.value.status == OnboardingGateStatus.OnboardingRequired }

            vm1.onDisplayNameChanged("سینا رحیمی")
            vm1.onEducationStageSelected(EducationStage.UPPER_SECONDARY)
            vm1.onGradeLevelSelected(11)
            vm1.onStudyFieldChanged("ریاضی فیزیک")
            vm1.onSchoolNameChanged("دبیرستان البرز")
            assertEquals(OnboardingGateStatus.OnboardingInProgress, vm1.uiState.value.status)

            vm1.onNextStep()
            assertEquals(OnboardingStep.STUDY_SCHEDULE_AND_GOAL, vm1.uiState.value.currentStep)
            vm1.onDailyTargetTextChanged("210")

            // Go back to Step 1: all Step 1 & Step 2 draft values must remain preserved!
            vm1.onPreviousStep()
            assertEquals(OnboardingStep.IDENTITY_AND_EDUCATION, vm1.uiState.value.currentStep)
            assertEquals("سینا رحیمی", vm1.uiState.value.form.displayName)
            assertEquals("دبیرستان البرز", vm1.uiState.value.form.schoolName)
            assertEquals("210", vm1.uiState.value.form.dailyTargetText)

            // Simulate abrupt app exit before finishing Step 3
        } finally {
            db1.close()
            closeScopeAndAwait(scope1)
        }

        // Run 2 (Restart after abrupt exit): Must STILL require Onboarding (never partially completed!)
        val clock2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db2 = openPersistentDb(dbName = dbName, clock = clock2)
        try {
            val metadataRepo2 = MetadataRepository(db2, db2.systemMetadataDao(), db2.studentProfileDao(), clock2)
            val (studyPrefsRepo2, _) = createIsolatedStudyPreferencesRepo(prefsFile)
            val useCase2 = CompleteOnboardingUseCase(metadataRepo2, studyPrefsRepo2, clock2)
            val vm2 = OnboardingViewModel(useCase2)

            waitForCondition { vm2.uiState.value.status == OnboardingGateStatus.OnboardingRequired }
            runBlocking {
                assertFalse(useCase2.isOnboardingCompleted())
                assertNull(metadataRepo2.getStudentProfile())
            }
        } finally {
            db2.close()
        }
    }
}
