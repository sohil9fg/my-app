package com.hadafmand.app.profile

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.core.preferences.PendingProfileMutationKind
import com.hadafmand.app.core.preferences.PendingStudyPreferencesJournal
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesReadState
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandMigrations
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.TimeZoneUpdatePolicy
import com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryConflictException
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryResult
import com.hadafmand.app.domain.profile.UpdateStudentProfileUseCase
import com.hadafmand.app.ui.navigation.HadafmandRoot
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingCallbacks
import com.hadafmand.app.ui.onboarding.OnboardingFormInput
import com.hadafmand.app.ui.onboarding.OnboardingGateStatus
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.onboarding.OnboardingViewModel
import com.hadafmand.app.ui.profile.ProfileEditForm
import com.hadafmand.app.ui.profile.ProfileLoadStatus
import com.hadafmand.app.ui.profile.ProfileRecoveryStatus
import com.hadafmand.app.ui.profile.ProfileValidationException
import com.hadafmand.app.ui.profile.ProfileViewModel
import com.hadafmand.app.ui.screens.ProfileCallbacks
import com.hadafmand.app.ui.screens.ProfileScreen
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import java.io.IOException
import java.util.UUID

/**
 * Phase 3 Sub-phase C comprehensive integration & hardening tests covering:
 * - Student Profile viewing & editing across all 9 fields (Room + DataStore + SchoolClock)
 * - Validation including 60-char new name cap AND legacy 61..80-char name preservation (LOW-01)
 * - Cancel edit reverting draft to persisted data
 * - Room write failure rollback keeping prior DataStore & Room intact
 * - DataStore protobuf corruption recovery via ReplaceFileCorruptionHandler (MEDIUM-02)
 * - DataStore IOException read resilience without swallowing write errors (MEDIUM-02)
 * - DataStore min-30-minute study window decoding parity (LOW-02)
 * - Concurrent CompleteOnboardingUseCase.execute() serialization under onboardingMutex (MEDIUM-01)
 * - Persistent intent-journal crash recovery (roll-forward & roll-back) across restart
 * - Onboarding Completed status preservation + 5-tab navigation + Theme switcher intact
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ProfileManagementAndHardeningTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private val dbFilesToCleanup = mutableListOf<String>()
    private val tempFilesToCleanup = mutableListOf<File>()
    private val scopesToCancel = mutableListOf<CoroutineScope>()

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
        dbName: String = "hadafmand_profile_${UUID.randomUUID()}.db",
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
                    generationIdProvider = { "gen-p3c-test" }
                )
            )
            .allowMainThreadQueries()
            .build()
    }

    private fun createIsolatedStudyPreferencesRepo(
        file: File = File(context.cacheDir, "profile_prefs_${UUID.randomUUID()}.preferences_pb")
    ): Triple<StudyPreferencesRepository, DataStore<Preferences>, CoroutineScope> {
        if (file !in tempFilesToCleanup) {
            tempFilesToCleanup += file
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopesToCancel += scope
        val dataStore = PreferenceDataStoreFactory.create(
            corruptionHandler = StudyPreferencesRepository.createCorruptionHandler(),
            scope = scope
        ) { file }
        return Triple(StudyPreferencesRepository(dataStore), dataStore, scope)
    }

    private fun buildOnboardingCallbacks(vm: OnboardingViewModel): OnboardingCallbacks = OnboardingCallbacks(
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

    private fun buildProfileCallbacks(vm: ProfileViewModel): ProfileCallbacks = ProfileCallbacks(
        onStartEditing = vm::onStartEditing,
        onCancelEditing = vm::onCancelEditing,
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
        onSaveChanges = vm::onSaveChanges,
        onDismissFeedback = vm::onDismissFeedback,
        onRetryRecovery = vm::onRetryRecovery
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

    private suspend fun seedCompletedUpperSecondaryProfile(
        completeUseCase: CompleteOnboardingUseCase
    ) {
        completeUseCase.execute(
            OnboardingFormInput(
                displayName = "سارا محمدی",
                educationStage = EducationStage.UPPER_SECONDARY,
                gradeLevel = 11,
                studyField = "ریاضی فیزیک",
                schoolName = "دبیرستان فرزانگان",
                academicYearText = "1404",
                dailyTargetText = "120",
                dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                preferredStudyStartMinuteOfDay = 16 * 60,
                preferredStudyEndMinuteOfDay = 21 * 60,
                schoolTimeZoneId = "Asia/Tehran"
            )
        )
    }

    // Tests 1, 2, 3, 20, 21: Load existing profile, view all fields, edit display name via Compose UI,
    // verify immediate reflection without restart, Completed status preserved, 5 tabs + theme switcher intact.
    @Test
    fun profileScreen_loadsAndDisplaysAllFields_editsNameViaUi_preservesCompletedAndTabs() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
            val sharedMutex = Mutex()
            val completeUseCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock, sharedMutex)
            val updateUseCase = UpdateStudentProfileUseCase(metadataRepo, studyPrefsRepo, clock, sharedMutex)

            runBlocking { seedCompletedUpperSecondaryProfile(completeUseCase) }

            val onboardingVm = OnboardingViewModel(completeUseCase)
            val profileVm = ProfileViewModel(updateUseCase)
            var themeMode by mutableStateOf(AppThemeMode.LIGHT)

            composeTestRule.setContent {
                val onboardingState by onboardingVm.uiState.collectAsStateWithLifecycle()
                val profileState by profileVm.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = themeMode == AppThemeMode.DARK, forceRtl = true) {
                    HadafmandRoot(
                        onboardingUiState = onboardingState,
                        onboardingCallbacks = buildOnboardingCallbacks(onboardingVm),
                        themeMode = themeMode,
                        onThemeModeChange = { themeMode = it },
                        profileUiState = profileState,
                        profileCallbacks = buildProfileCallbacks(profileVm)
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                onboardingVm.uiState.value.status == OnboardingGateStatus.Completed &&
                    profileVm.uiState.value.persistedProfile != null
            }
            composeTestRule.waitForIdle()

            // Navigate to Profile tab and verify all 9 persisted fields are displayed
            composeTestRule.onNodeWithTag("nav_item_profile").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
            composeTestRule.onNodeWithTag("profile_value_display_name").assertTextContains("سارا محمدی")
            composeTestRule.onNodeWithTag("profile_value_stage").assertTextContains("متوسطه دوم")
            composeTestRule.onNodeWithTag("profile_value_grade").assertTextContains("پایه یازدهم")
            composeTestRule.onNodeWithTag("profile_value_study_field").assertTextContains("ریاضی فیزیک")
            composeTestRule.onNodeWithTag("profile_value_school_name").assertTextContains("دبیرستان فرزانگان")

            composeTestRule.onNodeWithTag("profile_list").performScrollToNode(hasTestTag("profile_study_card"))
            composeTestRule.onNodeWithTag("profile_value_academic_year").assertTextContains("1404-1405")
            composeTestRule.onNodeWithTag("profile_value_daily_target").assertTextContains("120", substring = true)
            composeTestRule.onNodeWithTag("profile_value_study_start").assertTextContains("16:00")
            composeTestRule.onNodeWithTag("profile_value_study_end").assertTextContains("21:00")
            composeTestRule.onNodeWithTag("profile_value_timezone").assertTextContains("Asia/Tehran")

            // Enter Edit mode and change display name
            composeTestRule.onNodeWithTag("profile_list").performScrollToNode(hasTestTag("profile_personal_card"))
            composeTestRule.onNodeWithTag("profile_btn_edit").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("profile_input_display_name").performTextClearance()
            composeTestRule.onNodeWithTag("profile_input_display_name").performTextInput("سارا محمدی نژاد")

            composeTestRule.onNodeWithTag("profile_list").performScrollToNode(hasTestTag("profile_edit_actions_row"))
            composeTestRule.onNodeWithTag("profile_btn_save").performClick()

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !profileVm.uiState.value.isEditing &&
                    profileVm.uiState.value.persistedProfile?.displayName == "سارا محمدی نژاد"
            }
            composeTestRule.waitForIdle()

            // Immediately reflected without restart, Onboarding remains Completed
            composeTestRule.onNodeWithTag("profile_list").performScrollToNode(hasTestTag("profile_personal_card"))
            composeTestRule.onNodeWithTag("profile_value_display_name").assertTextContains("سارا محمدی نژاد")
            assertEquals(OnboardingGateStatus.Completed, onboardingVm.uiState.value.status)

            // Verify Theme switcher & all 5 tabs remain 100% functional
            composeTestRule.onNodeWithTag("profile_list").performScrollToNode(hasTestTag("theme_option_dark"))
            composeTestRule.onNodeWithTag("theme_option_dark").performClick()
            composeTestRule.waitForIdle()
            assertEquals(AppThemeMode.DARK, themeMode)

            composeTestRule.onNodeWithTag("nav_item_home").performClick()
            composeTestRule.waitForIdle()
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
            composeTestRule.onNodeWithTag("nav_item_profile").assertIsSelected()
        } finally {
            db.close()
        }
    }

    // Tests 4, 5, 6, 7, 8, 9: Edit stage/grade/field, school, academic year, daily target,
    // study window, and timezone (verifying Room, system_metadata, DataStore, SchoolClock & restart).
    @Test
    fun updateProfile_editsAllAcademicStudyAndTimeZoneFields_andPersistsAcrossRestart() = runBlocking {
        val dbName = "hadafmand_profile_edit_all_${UUID.randomUUID()}.db"
        val prefsFile = File(context.cacheDir, "edit_all_prefs_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFile

        val clock1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db1 = openPersistentDb(dbName = dbName, clock = clock1)
        val (studyPrefsRepo1, _, scope1) = createIsolatedStudyPreferencesRepo(prefsFile)
        try {
            val metadataRepo1 = MetadataRepository(db1, db1.systemMetadataDao(), db1.studentProfileDao(), clock1)
            val mutex1 = Mutex()
            val completeUseCase1 = CompleteOnboardingUseCase(metadataRepo1, studyPrefsRepo1, clock1, mutex1)
            val updateUseCase1 = UpdateStudentProfileUseCase(metadataRepo1, studyPrefsRepo1, clock1, mutex1)

            seedCompletedUpperSecondaryProfile(completeUseCase1)

            // Update 1: Upper secondary -> different grade/field/school/year/target/window/timezone
            val updatedUpper = updateUseCase1.execute(
                ProfileEditForm(
                    displayName = "سارا محمدی",
                    educationStage = EducationStage.UPPER_SECONDARY,
                    gradeLevel = 12,
                    studyField = "علوم تجربی",
                    schoolName = "دبیرستان علامه حلی ۲",
                    academicYearText = "۱۴۰۵",
                    dailyTargetText = "3.5",
                    dailyTargetUnit = DailyTargetInputUnit.HOURS,
                    preferredStudyStartMinuteOfDay = 17 * 60,
                    preferredStudyEndMinuteOfDay = 22 * 60 + 30,
                    schoolTimeZoneId = "Europe/Berlin"
                )
            )

            assertEquals(12, updatedUpper.gradeLevel)
            assertEquals("علوم تجربی", updatedUpper.studyField)
            assertEquals("دبیرستان علامه حلی ۲", updatedUpper.schoolName)
            assertEquals(1405, updatedUpper.academicYearJalali)
            assertEquals(210, updatedUpper.dailyStudyTargetMinutes)
            assertEquals(17 * 60, updatedUpper.preferredStudyStartMinuteOfDay)
            assertEquals(22 * 60 + 30, updatedUpper.preferredStudyEndMinuteOfDay)
            assertEquals("Europe/Berlin", updatedUpper.schoolTimeZoneId)
            assertEquals("Europe/Berlin", clock1.currentTimeZoneId())
            assertEquals("Europe/Berlin", metadataRepo1.getMetadata()?.schoolTimeZoneId)
            assertEquals("Europe/Berlin", metadataRepo1.getStudentProfile()?.schoolTimeZoneId)

            // Update 2: Switch to Lower Secondary (studyField becomes عمومی automatically, clear schoolName)
            val updatedLower = updateUseCase1.execute(
                ProfileEditForm(
                    displayName = "کیان محمدی",
                    educationStage = EducationStage.LOWER_SECONDARY,
                    gradeLevel = 8,
                    studyField = "",
                    schoolName = "   ",
                    academicYearText = "1404",
                    dailyTargetText = "90",
                    dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                    preferredStudyStartMinuteOfDay = 15 * 60,
                    preferredStudyEndMinuteOfDay = 19 * 60,
                    schoolTimeZoneId = "Asia/Dubai"
                )
            )
            assertEquals("متوسطه اول", updatedLower.educationStageValue)
            assertEquals(8, updatedLower.gradeLevel)
            assertEquals(OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD, updatedLower.studyField)
            assertNull(updatedLower.schoolName)
            assertEquals("Asia/Dubai", clock1.currentTimeZoneId())
        } finally {
            db1.close()
            closeScopeAndAwait(scope1)
        }

        // Restart session: verify Room, DataStore, and restored SchoolClock match
        val clock2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db2 = openPersistentDb(dbName = dbName, clock = clock2)
        try {
            val metadataRepo2 = MetadataRepository(db2, db2.systemMetadataDao(), db2.studentProfileDao(), clock2)
            val (studyPrefsRepo2, _, _) = createIsolatedStudyPreferencesRepo(prefsFile)
            val restoredTz = metadataRepo2.restorePersistedSchoolTimeZone()
            val updateUseCase2 = UpdateStudentProfileUseCase(metadataRepo2, studyPrefsRepo2, clock2)
            val snapshot = updateUseCase2.getStudentProfileSnapshot()

            assertEquals("Asia/Dubai", restoredTz)
            assertEquals("Asia/Dubai", clock2.currentTimeZoneId())
            assertNotNull(snapshot)
            assertEquals("کیان محمدی", snapshot!!.displayName)
            assertEquals("متوسطه اول", snapshot.educationStageValue)
            assertEquals(8, snapshot.gradeLevel)
            assertEquals(OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD, snapshot.studyField)
            assertNull(snapshot.schoolName)
            assertEquals(1404, snapshot.academicYearJalali)
            assertEquals(90, snapshot.dailyStudyTargetMinutes)
            assertEquals(15 * 60, snapshot.preferredStudyStartMinuteOfDay)
            assertEquals(19 * 60, snapshot.preferredStudyEndMinuteOfDay)
            assertEquals("Asia/Dubai", snapshot.schoolTimeZoneId)
        } finally {
            db2.close()
        }
    }

    // Tests 10, 11, 12, 13: Reject blank/short/>60-char new name, PRESERVE existing 61..80-char legacy
    // name when unchanged while editing other fields, reject incompatible grade, invalid year/hours/window/tz.
    @Test
    fun validation_enforces60CharCapForNewNames_preservesLegacy61To80CharName_andRejectsInvalidFields() = runBlocking {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
            val updateUseCase = UpdateStudentProfileUseCase(metadataRepo, studyPrefsRepo, clock)

            // Seed a legacy 72-character displayName directly via MetadataRepository (created before 60-char tightening)
            val legacy72CharName = "الف".repeat(24) // 72 Persian characters (in 61..80)
            assertEquals(72, legacy72CharName.length)
            metadataRepo.saveStudentProfile(
                displayName = legacy72CharName,
                gradeLevel = 11,
                educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                schoolTimeZoneId = "Asia/Tehran",
                dailyStudyTargetMinutes = 120,
                timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
            )

            // Legacy profile MUST still be considered Completed (never kicked back to Onboarding)
            assertTrue(OnboardingValidation.isCompletedProfile(metadataRepo.getStudentProfile()))

            // Editing OTHER fields (e.g., dailyTarget + schoolName) while leaving legacy 72-char name unchanged MUST SUCCEED
            val preservedResult = updateUseCase.execute(
                ProfileEditForm(
                    displayName = legacy72CharName,
                    educationStage = EducationStage.UPPER_SECONDARY,
                    gradeLevel = 12,
                    studyField = "ریاضی فیزیک",
                    schoolName = "دبیرستان شاهد",
                    academicYearText = "1404",
                    dailyTargetText = "180",
                    dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                    preferredStudyStartMinuteOfDay = 16 * 60,
                    preferredStudyEndMinuteOfDay = 21 * 60,
                    schoolTimeZoneId = "Asia/Tehran"
                )
            )
            assertEquals(legacy72CharName, preservedResult.displayName)
            assertEquals(12, preservedResult.gradeLevel)
            assertEquals(180, preservedResult.dailyStudyTargetMinutes)
            assertEquals("دبیرستان شاهد", preservedResult.schoolName)

            // Modifying the name to a DIFFERENT 65-char name MUST be rejected (> 60 chars)
            val new65CharName = "ب".repeat(65)
            try {
                updateUseCase.execute(
                    preservedResult.toEditForm().copy(displayName = new65CharName)
                )
                fail("Modified name exceeding 60 characters must be rejected")
            } catch (ex: ProfileValidationException) {
                assertNotNull(ex.errors.displayNameError)
            }

            // Blank & 1-char name rejected
            for (badName in listOf("", "   ", "آ")) {
                try {
                    updateUseCase.execute(preservedResult.toEditForm().copy(displayName = badName))
                    fail("Name '$badName' must be rejected")
                } catch (ex: ProfileValidationException) {
                    assertNotNull(ex.errors.displayNameError)
                }
            }

            // Incompatible grade for stage rejected (Lower Secondary with grade 11)
            try {
                updateUseCase.execute(
                    preservedResult.toEditForm().copy(
                        educationStage = EducationStage.LOWER_SECONDARY,
                        gradeLevel = 11
                    )
                )
                fail("Incompatible grade for stage must be rejected")
            } catch (ex: ProfileValidationException) {
                assertNotNull(ex.errors.gradeLevelError)
            }

            // Invalid academic year, out-of-range target, <30 min window, and invalid timezone rejected
            try {
                updateUseCase.execute(
                    preservedResult.toEditForm().copy(
                        academicYearText = "1390",
                        dailyTargetText = "10",
                        preferredStudyStartMinuteOfDay = 18 * 60,
                        preferredStudyEndMinuteOfDay = 18 * 60 + 20,
                        schoolTimeZoneId = "Mars/Phobos"
                    )
                )
                fail("Invalid academic year, study target, study window, and timezone must all be rejected")
            } catch (ex: ProfileValidationException) {
                assertNotNull(ex.errors.academicYearError)
                assertNotNull(ex.errors.dailyTargetError)
                assertNotNull(ex.errors.studyTimeRangeError)
                assertNotNull(ex.errors.schoolTimeZoneError)
            }

            // Verify legacy name and persisted profile were NEVER mutated or truncated by failed edits
            assertEquals(legacy72CharName, metadataRepo.getStudentProfile()?.displayName)
            assertEquals("Asia/Tehran", clock.currentTimeZoneId())
        } finally {
            db.close()
        }
    }

    // Test 14: Cancelling edit restores persisted data cleanly without writing anything.
    @Test
    fun cancelEditing_revertsUnsavedDraftToPersistedData() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
            val completeUseCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)
            val updateUseCase = UpdateStudentProfileUseCase(metadataRepo, studyPrefsRepo, clock)

            runBlocking { seedCompletedUpperSecondaryProfile(completeUseCase) }

            val vm = ProfileViewModel(updateUseCase)
            waitForCondition { vm.uiState.value.persistedProfile != null }

            vm.onStartEditing()
            assertTrue(vm.uiState.value.isEditing)
            vm.onDisplayNameChanged("نام موقت تغییریافته")
            vm.onSchoolNameChanged("مدرسه موقت")
            vm.onDailyTargetTextChanged("300")
            vm.onSchoolTimeZoneChanged("Europe/London")

            vm.onCancelEditing()
            assertFalse(vm.uiState.value.isEditing)
            assertEquals("سارا محمدی", vm.uiState.value.form.displayName)
            assertEquals("دبیرستان فرزانگان", vm.uiState.value.form.schoolName)
            assertEquals("120", vm.uiState.value.form.dailyTargetText)
            assertEquals("Asia/Tehran", vm.uiState.value.form.schoolTimeZoneId)

            runBlocking {
                assertEquals("سارا محمدی", metadataRepo.getStudentProfile()?.displayName)
                assertEquals("دبیرستان فرزانگان", studyPrefsRepo.getStudyPreferences().schoolName)
                assertEquals("Asia/Tehran", clock.currentTimeZoneId())
            }
        } finally {
            db.close()
        }
    }

    // Test 15: Room failure during profile update preserves prior committed DataStore & Room data,
    // clears pending journal, keeps SchoolClock untouched, and surfaces Error state for retry.
    @Test
    fun roomFailureDuringProfileUpdate_preservesPriorPreferencesAndProfile_andSurfacesError() {
        val dbName = "hadafmand_profile_fail_${UUID.randomUUID()}.db"
        val prefsFile = File(context.cacheDir, "profile_fail_prefs_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFile

        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(dbName = dbName, clock = clock)
        val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
        val (studyPrefsRepo, _, _) = createIsolatedStudyPreferencesRepo(prefsFile)
        val completeUseCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)
        val updateUseCase = UpdateStudentProfileUseCase(metadataRepo, studyPrefsRepo, clock)

        runBlocking { seedCompletedUpperSecondaryProfile(completeUseCase) }

        val vm = ProfileViewModel(updateUseCase)
        waitForCondition { vm.uiState.value.persistedProfile != null }

        vm.onStartEditing()
        vm.onDisplayNameChanged("نام جدید ناموفق")
        vm.onSchoolNameChanged("مدرسه جدید ناموفق")
        vm.onPreferredStudyStartChanged(18 * 60)
        vm.onPreferredStudyEndChanged(22 * 60)
        vm.onSchoolTimeZoneChanged("Europe/Istanbul")

        // Force real SQLite failure right before save
        db.close()

        vm.onSaveChanges()
        waitForCondition { vm.uiState.value.status is ProfileLoadStatus.Error }

        assertTrue(vm.uiState.value.isEditing)
        assertNotNull(vm.uiState.value.errorMessage)
        assertEquals("نام جدید ناموفق", vm.uiState.value.form.displayName)
        assertEquals("Asia/Tehran", clock.currentTimeZoneId())

        runBlocking {
            val prefs = studyPrefsRepo.getStudyPreferences()
            assertEquals("دبیرستان فرزانگان", prefs.schoolName)
            assertEquals(16 * 60, prefs.preferredStudyStartMinuteOfDay)
            assertEquals(21 * 60, prefs.preferredStudyEndMinuteOfDay)
            assertNull(studyPrefsRepo.getPendingMutationJournal())
        }

        val reopenedDb = openPersistentDb(dbName = dbName, clock = clock)
        try {
            runBlocking {
                assertEquals("سارا محمدی", reopenedDb.studentProfileDao().getProfile()?.displayName)
                assertEquals("Asia/Tehran", reopenedDb.systemMetadataDao().getMetadata()?.schoolTimeZoneId)
            }
        } finally {
            reopenedDb.close()
        }
    }

    // Test 16 & LOW-02: Corrupted DataStore protobuf file recovers safely via ReplaceFileCorruptionHandler;
    // raw study window < 30 minutes falls back to safe default 16:00..21:00.
    @Test
    fun studyPreferencesRepository_recoversFromCorruptedProtobufFile_andRejectsShortRawWindow() = runBlocking {
        val corruptFile = File(context.cacheDir, "corrupt_study_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += corruptFile
        // Write garbage non-protobuf bytes to trigger CorruptionException
        corruptFile.writeBytes(byteArrayOf(0x7F, 0x13, 0x55, 0x00, -1, -2, 0x42, 0x7A))

        val (repo, dataStore, _) = createIsolatedStudyPreferencesRepo(corruptFile)
        val recovered = repo.getStudyPreferences()
        assertNull(recovered.schoolName)
        assertEquals(StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY, recovered.preferredStudyStartMinuteOfDay)
        assertEquals(StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY, recovered.preferredStudyEndMinuteOfDay)

        // LOW-02 parity: manually inject invalid 15-minute window (< 30 min) into DataStore
        dataStore.edit { prefs ->
            prefs[intPreferencesKey("preferred_study_start_minute")] = 18 * 60
            prefs[intPreferencesKey("preferred_study_end_minute")] = 18 * 60 + 15
        }
        val decoded = repo.getStudyPreferences()
        assertEquals(StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY, decoded.preferredStudyStartMinuteOfDay)
        assertEquals(StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY, decoded.preferredStudyEndMinuteOfDay)
    }

    // Test 17 (MEDIUM-02 / P3C-MEDIUM-01 / P3C-LOW-01): Persistent IOException on read surfaces
    // explicit ReadFailure (never masquerading defaults as persisted data), propagates IOException
    // on critical pending-journal reads (never returning null/NoPendingTransaction), and NEVER
    // swallows write failures!
    @Test
    fun studyPreferencesRepository_handlesReadIOExceptionGracefully_andNeverSwallowsWriteFailure() = runBlocking {
        val failingDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                throw IOException("Simulated disk read error")
            }

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                throw IOException("Simulated disk write failure")
            }
        }

        val repo = StudyPreferencesRepository(
            dataStore = failingDataStore,
            maxReadRetries = 2,
            initialRetryBackoffMillis = 5L
        )

        // Reactive UI stream MUST emit explicit ReadFailure instead of crashing or returning fake defaults
        val readState = repo.studyPreferencesStateFlow.first()
        assertTrue("Expected ReadFailure, got $readState", readState is StudyPreferencesReadState.ReadFailure)
        assertEquals(3, (readState as StudyPreferencesReadState.ReadFailure).attemptsExhausted)

        // Direct getStudyPreferences() MUST propagate IOException after retries are exhausted
        var directReadThrewIOException = false
        try {
            repo.getStudyPreferences()
        } catch (_: IOException) {
            directReadThrewIOException = true
        }
        assertTrue("getStudyPreferences() must propagate persistent IOException", directReadThrewIOException)

        // Critical pending-journal read MUST propagate IOException (NEVER return null!)
        var journalReadThrewIOException = false
        try {
            repo.getPendingMutationJournal()
        } catch (_: IOException) {
            journalReadThrewIOException = true
        }
        assertTrue("getPendingMutationJournal() must propagate IOException", journalReadThrewIOException)

        // Write failure MUST propagate (never silently reported as success!)
        var writeThrewIOException = false
        try {
            repo.saveStudyPreferences(StudyPreferences(schoolName = "مدرسه تست"))
        } catch (_: IOException) {
            writeThrewIOException = true
        }
        assertTrue("DataStore write IOException must propagate to caller", writeThrewIOException)
    }

    // Test 18 (MEDIUM-01): Two concurrent coroutines calling CompleteOnboardingUseCase.execute()
    // strictly serialize under onboardingMutex -> exactly ONE succeeds, the second fails with
    // IllegalStateException, and BOTH Room and DataStore belong to the single winning request!
    @Test
    fun concurrentCompleteOnboarding_allowsExactlyOneWinner_andKeepsRoomAndDataStoreAligned() = runBlocking {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metadataRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (studyPrefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
            val useCase = CompleteOnboardingUseCase(metadataRepo, studyPrefsRepo, clock)

            val inputA = OnboardingFormInput(
                displayName = "دانش‌آموز اول",
                educationStage = EducationStage.UPPER_SECONDARY,
                gradeLevel = 12,
                studyField = "ریاضی فیزیک",
                schoolName = "مدرسه اول",
                academicYearText = "1404",
                dailyTargetText = "180",
                dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                preferredStudyStartMinuteOfDay = 15 * 60,
                preferredStudyEndMinuteOfDay = 20 * 60,
                schoolTimeZoneId = "Asia/Tehran"
            )
            val inputB = OnboardingFormInput(
                displayName = "دانش‌آموز دوم",
                educationStage = EducationStage.LOWER_SECONDARY,
                gradeLevel = 8,
                studyField = "",
                schoolName = "مدرسه دوم",
                academicYearText = "1404",
                dailyTargetText = "90",
                dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                preferredStudyStartMinuteOfDay = 17 * 60,
                preferredStudyEndMinuteOfDay = 21 * 60,
                schoolTimeZoneId = "Europe/Berlin"
            )

            val startGate = CompletableDeferred<Unit>()
            val jobA = async(Dispatchers.IO) {
                startGate.await()
                runCatching { useCase.execute(inputA) }
            }
            val jobB = async(Dispatchers.IO) {
                startGate.await()
                runCatching { useCase.execute(inputB) }
            }
            startGate.complete(Unit)

            val results = awaitAll(jobA, jobB)
            val successes = results.filter { it.isSuccess }
            val failures = results.filter { it.isFailure }

            assertEquals("Exactly one concurrent Onboarding request must succeed", 1, successes.size)
            assertEquals("Exactly one concurrent Onboarding request must be rejected", 1, failures.size)
            assertTrue(failures.single().exceptionOrNull() is IllegalStateException)

            val winner = successes.single().getOrThrow()
            val persistedProfile = metadataRepo.getStudentProfile()!!
            val persistedMetadata = metadataRepo.getMetadata()!!
            val persistedPrefs = studyPrefsRepo.getStudyPreferences()

            // Room, SystemMetadata, SchoolClock, and DataStore MUST all belong to the exact same winner!
            assertEquals(winner.displayName, persistedProfile.displayName)
            assertEquals(winner.gradeLevel, persistedProfile.gradeLevel)
            assertEquals(winner.schoolTimeZoneId, persistedProfile.schoolTimeZoneId)
            assertEquals(winner.schoolTimeZoneId, persistedMetadata.schoolTimeZoneId)
            assertEquals(winner.schoolTimeZoneId, clock.currentTimeZoneId())
            assertEquals(winner.schoolName, persistedPrefs.schoolName)
            assertEquals(winner.preferredStudyStartMinuteOfDay, persistedPrefs.preferredStudyStartMinuteOfDay)
            assertEquals(winner.preferredStudyEndMinuteOfDay, persistedPrefs.preferredStudyEndMinuteOfDay)
            assertNull(studyPrefsRepo.getPendingMutationJournal())
        } finally {
            db.close()
        }
    }

    // Test 19: Persistent intent-journal crash recovery across Restart:
    // Case A: Crash AFTER Room commit & BEFORE DataStore finalization -> startup recovery rolls forward!
    // Case B: Crash AFTER staging journal & BEFORE Room commit -> startup recovery rolls back cleanly!
    @Test
    fun crashRecoveryBetweenRoomAndDataStore_rollsForwardCommittedUpdate_andRollsBackUncommitted() = runBlocking {
        // --- Case A: Crash between Phase 2 (Room committed) and Phase 3 (DataStore finalized) ---
        val dbNameA = "hadafmand_crash_fwd_${UUID.randomUUID()}.db"
        val prefsFileA = File(context.cacheDir, "crash_fwd_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFileA

        val clockA1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbA1 = openPersistentDb(dbName = dbNameA, clock = clockA1)
        val (prefsRepoA1, _, scopeA1) = createIsolatedStudyPreferencesRepo(prefsFileA)
        try {
            val metaRepoA1 = MetadataRepository(dbA1, dbA1.systemMetadataDao(), dbA1.studentProfileDao(), clockA1)
            val completeA1 = CompleteOnboardingUseCase(metaRepoA1, prefsRepoA1, clockA1)
            seedCompletedUpperSecondaryProfile(completeA1)

            // Simulate Phase 1 (stage journal) + Phase 2 (Room commit), then SIGKILL before Phase 3!
            val targetPrefs = StudyPreferences(
                schoolName = "مدرسه بازیابی‌شده",
                preferredStudyStartMinuteOfDay = 18 * 60,
                preferredStudyEndMinuteOfDay = 22 * 60
            )
            val prevSnapshotA = metaRepoA1.getRoomProfileStateSnapshot()
            val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                entity = prevSnapshotA.profile,
                authoritativeMetadataTimeZoneId = prevSnapshotA.authoritativeTimeZoneId
            )
            val expectedFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                displayName = "سارا پس از کرش",
                educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                gradeLevel = 12,
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                dailyStudyTargetMinutes = 180,
                schoolTimeZoneId = "Europe/Berlin",
                authoritativeMetadataTimeZoneId = "Europe/Berlin"
            )
            prefsRepoA1.stagePendingMutation(
                PendingStudyPreferencesJournal(
                    transactionId = "tx-crash-roll-forward",
                    kind = PendingProfileMutationKind.PROFILE_UPDATE,
                    targetPreferences = targetPrefs,
                    expectedRoomFingerprint = expectedFp,
                    previousRoomFingerprint = prevFp,
                    previousProfileUpdatedAtUtcMillis = prevSnapshotA.profile!!.updatedAtUtcMillis,
                    createdAtUtcMillis = aban1404UtcMillis
                )
            )
            metaRepoA1.saveStudentProfile(
                displayName = "سارا پس از کرش",
                gradeLevel = 12,
                educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                schoolTimeZoneId = "Europe/Berlin",
                dailyStudyTargetMinutes = 180,
                timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
            )
            // Crash simulated here: Phase 3 commitPendingMutation was NEVER called!
            assertEquals("دبیرستان فرزانگان", prefsRepoA1.getStudyPreferences().schoolName)
        } finally {
            dbA1.close()
            closeScopeAndAwait(scopeA1)
        }

        // Restart A: Startup recovery MUST roll forward DataStore to match committed Room!
        val clockA2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbA2 = openPersistentDb(dbName = dbNameA, clock = clockA2)
        try {
            val metaRepoA2 = MetadataRepository(dbA2, dbA2.systemMetadataDao(), dbA2.studentProfileDao(), clockA2)
            val (prefsRepoA2, _, _) = createIsolatedStudyPreferencesRepo(prefsFileA)
            val updateUseCaseA2 = UpdateStudentProfileUseCase(metaRepoA2, prefsRepoA2, clockA2)

            val recovery = updateUseCaseA2.reconcilePendingMutation()
            assertTrue("Expected RolledForward, got $recovery", recovery is ProfileSyncRecoveryResult.RolledForward)
            assertEquals("مدرسه بازیابی‌شده", prefsRepoA2.getStudyPreferences().schoolName)
            assertEquals(18 * 60, prefsRepoA2.getStudyPreferences().preferredStudyStartMinuteOfDay)
            assertEquals(22 * 60, prefsRepoA2.getStudyPreferences().preferredStudyEndMinuteOfDay)
            assertNull(prefsRepoA2.getPendingMutationJournal())
        } finally {
            dbA2.close()
        }

        // --- Case B: Crash between Phase 1 (journal staged) and Phase 2 (Room NOT committed) ---
        val dbNameB = "hadafmand_crash_rb_${UUID.randomUUID()}.db"
        val prefsFileB = File(context.cacheDir, "crash_rb_${UUID.randomUUID()}.preferences_pb")
        tempFilesToCleanup += prefsFileB

        val clockB1 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbB1 = openPersistentDb(dbName = dbNameB, clock = clockB1)
        val (prefsRepoB1, _, scopeB1) = createIsolatedStudyPreferencesRepo(prefsFileB)
        try {
            val metaRepoB1 = MetadataRepository(dbB1, dbB1.systemMetadataDao(), dbB1.studentProfileDao(), clockB1)
            val completeB1 = CompleteOnboardingUseCase(metaRepoB1, prefsRepoB1, clockB1)
            seedCompletedUpperSecondaryProfile(completeB1)

            val prevSnapshotB = metaRepoB1.getRoomProfileStateSnapshot()
            val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                entity = prevSnapshotB.profile,
                authoritativeMetadataTimeZoneId = prevSnapshotB.authoritativeTimeZoneId
            )
            prefsRepoB1.stagePendingMutation(
                PendingStudyPreferencesJournal(
                    transactionId = "tx-crash-roll-back",
                    kind = PendingProfileMutationKind.PROFILE_UPDATE,
                    targetPreferences = StudyPreferences(
                        schoolName = "مدرسه ناتمام",
                        preferredStudyStartMinuteOfDay = 19 * 60,
                        preferredStudyEndMinuteOfDay = 23 * 60
                    ),
                    expectedRoomFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
                        displayName = "نام ثبت‌نشده در Room",
                        educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                        gradeLevel = 12,
                        studyField = "ریاضی فیزیک",
                        academicYearJalali = 1404,
                        dailyStudyTargetMinutes = 180,
                        schoolTimeZoneId = "Asia/Tehran",
                        authoritativeMetadataTimeZoneId = "Asia/Tehran"
                    ),
                    previousRoomFingerprint = prevFp,
                    previousProfileUpdatedAtUtcMillis = prevSnapshotB.profile!!.updatedAtUtcMillis,
                    createdAtUtcMillis = aban1404UtcMillis
                )
            )
            // Crash simulated here before Room transaction commits!
        } finally {
            dbB1.close()
            closeScopeAndAwait(scopeB1)
        }

        // Restart B: Startup recovery MUST discard uncommitted journal & keep prior committed preferences intact!
        val clockB2 = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val dbB2 = openPersistentDb(dbName = dbNameB, clock = clockB2)
        try {
            val metaRepoB2 = MetadataRepository(dbB2, dbB2.systemMetadataDao(), dbB2.studentProfileDao(), clockB2)
            val (prefsRepoB2, _, _) = createIsolatedStudyPreferencesRepo(prefsFileB)
            val updateUseCaseB2 = UpdateStudentProfileUseCase(metaRepoB2, prefsRepoB2, clockB2)

            val recovery = updateUseCaseB2.reconcilePendingMutation()
            assertTrue("Expected RolledBack, got $recovery", recovery is ProfileSyncRecoveryResult.RolledBack)
            assertEquals("دبیرستان فرزانگان", prefsRepoB2.getStudyPreferences().schoolName)
            assertEquals(16 * 60, prefsRepoB2.getStudyPreferences().preferredStudyStartMinuteOfDay)
            assertEquals(21 * 60, prefsRepoB2.getStudyPreferences().preferredStudyEndMinuteOfDay)
            assertEquals("سارا محمدی", metaRepoB2.getStudentProfile()?.displayName)
            assertNull(prefsRepoB2.getPendingMutationJournal())
        } finally {
            dbB2.close()
        }
    }

    /**
     * Controlled DataStore wrapper backed by a real [PreferenceDataStoreFactory] file that can
     * deterministically inject read/write [IOException]s (persistent or transient N-failure bursts)
     * or non-[IOException] errors without faking the persistence layer.
     */
    private class FaultInjectableDataStore(
        private val delegate: DataStore<Preferences>
    ) : DataStore<Preferences> {
        val failAllReads = AtomicBoolean(false)
        val remainingTransientReadFailures = AtomicInteger(0)
        @Volatile
        var nonIoReadError: Throwable? = null
        val readAttempts = AtomicInteger(0)

        override val data: Flow<Preferences> = flow {
            readAttempts.incrementAndGet()
            nonIoReadError?.let { throw it }
            if (failAllReads.get()) {
                throw IOException("Injected persistent DataStore read IOException")
            }
            if (remainingTransientReadFailures.getAndUpdate { current -> if (current > 0) current - 1 else 0 } > 0) {
                throw IOException("Injected transient DataStore read IOException")
            }
            delegate.data.collect { emit(it) }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            delegate.updateData(transform)
    }

    // Remediation Test 1 & 2 (P3C-MEDIUM-01):
    // Pending journal read IOException MUST propagate (never return NoPendingTransaction), preserve
    // the journal & Room & committed DataStore untouched, block new writes while failing, and then
    // cleanly Roll Forward once disk reading recovers.
    @Test
    fun pendingJournalReadIOException_neverFalselyReturnsNoPending_preservesJournal_andRollsForwardAfterRecovery() =
        runBlocking {
            val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
            val db = openPersistentDb(clock = clock)
            try {
                val metaRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
                val (realPrefsRepo, realDataStore, _) = createIsolatedStudyPreferencesRepo()
                val faultStore = FaultInjectableDataStore(realDataStore)
                val faultPrefsRepo = StudyPreferencesRepository(
                    dataStore = faultStore,
                    maxReadRetries = 1,
                    initialRetryBackoffMillis = 5L
                )
                val completeUseCase = CompleteOnboardingUseCase(metaRepo, realPrefsRepo, clock)
                seedCompletedUpperSecondaryProfile(completeUseCase)

                // Stage pending journal + commit Room (simulating crash before DataStore Finalize)
                val preSnapshot = metaRepo.getRoomProfileStateSnapshot()
                val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    entity = preSnapshot.profile,
                    authoritativeMetadataTimeZoneId = preSnapshot.authoritativeTimeZoneId
                )
                val expectedFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    displayName = "سارا پس از قطع برق",
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    gradeLevel = 12,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    dailyStudyTargetMinutes = 150,
                    schoolTimeZoneId = "Europe/Berlin",
                    authoritativeMetadataTimeZoneId = "Europe/Berlin"
                )
                realPrefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-io-protected-01",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "دبیرستان همگام‌شده",
                            preferredStudyStartMinuteOfDay = 17 * 60,
                            preferredStudyEndMinuteOfDay = 21 * 60 + 30
                        ),
                        expectedRoomFingerprint = expectedFp,
                        previousRoomFingerprint = prevFp,
                        previousProfileUpdatedAtUtcMillis = preSnapshot.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )
                metaRepo.saveStudentProfile(
                    displayName = "سارا پس از قطع برق",
                    gradeLevel = 12,
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Europe/Berlin",
                    dailyStudyTargetMinutes = 150,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
                val roomUpdatedAtAfterCommit = metaRepo.getStudentProfile()!!.updatedAtUtcMillis

                // Inject persistent IOException on DataStore reads
                faultStore.failAllReads.set(true)
                val updateUseCase = UpdateStudentProfileUseCase(metaRepo, faultPrefsRepo, clock)

                // 1) reconcilePendingMutation MUST propagate IOException (NEVER NoPendingTransaction!)
                var reconcileThrewIo = false
                try {
                    updateUseCase.reconcilePendingMutation()
                } catch (_: IOException) {
                    reconcileThrewIo = true
                }
                assertTrue("reconcilePendingMutation must propagate IOException", reconcileThrewIo)

                // 2) execute() MUST fail before mutating Room or deleting the pending journal
                var executeThrewIo = false
                try {
                    updateUseCase.execute(
                        ProfileEditForm(
                            displayName = "تغییر جدید غیرمجاز هنگام خطا",
                            educationStage = EducationStage.UPPER_SECONDARY,
                            gradeLevel = 12,
                            studyField = "ریاضی فیزیک",
                            schoolName = "مدرسه مزاحم",
                            academicYearText = "1404",
                            dailyTargetText = "90",
                            dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                            preferredStudyStartMinuteOfDay = 15 * 60,
                            preferredStudyEndMinuteOfDay = 19 * 60,
                            schoolTimeZoneId = "Asia/Tehran"
                        )
                    )
                } catch (_: IOException) {
                    executeThrewIo = true
                }
                assertTrue("execute() must propagate IOException and block new writes", executeThrewIo)

                // Verify via real underlying DataStore & Room that NOTHING was deleted or overwritten!
                val preservedJournal = realPrefsRepo.getPendingMutationJournal()
                assertNotNull("Pending journal MUST be preserved when read fails", preservedJournal)
                assertEquals("tx-io-protected-01", preservedJournal!!.transactionId)
                assertEquals("دبیرستان فرزانگان", realPrefsRepo.getStudyPreferences().schoolName)
                assertEquals("سارا پس از قطع برق", metaRepo.getStudentProfile()?.displayName)
                assertEquals(roomUpdatedAtAfterCommit, metaRepo.getStudentProfile()?.updatedAtUtcMillis)

                // 3) Clear IOException -> Retry reconciliation MUST Roll Forward cleanly!
                faultStore.failAllReads.set(false)
                val recovery = updateUseCase.reconcilePendingMutation()
                assertTrue("Expected RolledForward after I/O recovery, got $recovery", recovery is ProfileSyncRecoveryResult.RolledForward)
                assertEquals("tx-io-protected-01", (recovery as ProfileSyncRecoveryResult.RolledForward).transactionId)
                assertEquals("دبیرستان همگام‌شده", faultPrefsRepo.getStudyPreferences().schoolName)
                assertEquals(17 * 60, faultPrefsRepo.getStudyPreferences().preferredStudyStartMinuteOfDay)
                assertEquals(21 * 60 + 30, faultPrefsRepo.getStudyPreferences().preferredStudyEndMinuteOfDay)
                assertNull("Journal must be cleared after successful roll-forward", faultPrefsRepo.getPendingMutationJournal())
            } finally {
                db.close()
            }
        }

    // Remediation Tests 3, 4 & 5 (P3C-MEDIUM-02):
    // Timezone split between system_metadata ("UTC") and student_profile ("Asia/Tehran"):
    // - Case A: Target Asia/Tehran + new schoolName, crash BEFORE Room commit -> RolledBack (NO false RollForward!)
    // - Case B: Same split, Room commits (unifying both to Asia/Tehran), crash BEFORE Finalize -> RolledForward!
    // - Case C: Pure DataStore-only update (no Room or metadata change) -> single-store path with no journal!
    @Test
    fun timezoneSplitPreCommitAndPostCommit_disambiguatesRollbackAndRollForward_andSkipsJournalForDataStoreOnlyEdit() =
        runBlocking {
            val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
            val db = openPersistentDb(clock = clock)
            try {
                val metaRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
                val (prefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
                val completeUseCase = CompleteOnboardingUseCase(metaRepo, prefsRepo, clock)
                val updateUseCase = UpdateStudentProfileUseCase(metaRepo, prefsRepo, clock)
                seedCompletedUpperSecondaryProfile(completeUseCase)

                // Artificially introduce legacy split-brain timezone:
                // system_metadata.schoolTimeZoneId = "UTC", student_profile.schoolTimeZoneId = "Asia/Tehran"
                val currentMeta = metaRepo.getMetadata()!!
                db.systemMetadataDao().updateMetadata(currentMeta.copy(schoolTimeZoneId = "UTC"))
                assertEquals("UTC", metaRepo.getMetadata()!!.schoolTimeZoneId)
                assertEquals("Asia/Tehran", metaRepo.getStudentProfile()!!.schoolTimeZoneId)

                val splitSnapshot = metaRepo.getRoomProfileStateSnapshot()
                val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    entity = splitSnapshot.profile,
                    authoritativeMetadataTimeZoneId = splitSnapshot.authoritativeTimeZoneId
                )
                val expectedFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    displayName = "سارا محمدی",
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    gradeLevel = 11,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    dailyStudyTargetMinutes = 120,
                    schoolTimeZoneId = "Asia/Tehran",
                    authoritativeMetadataTimeZoneId = "Asia/Tehran"
                )
                assertFalse(
                    "Authoritative metadata timezone MUST distinguish split pre-commit from unified post-commit",
                    prevFp == expectedFp
                )

                // Case A: Crash BEFORE Room commit -> MUST Roll Back (NOT falsely Roll Forward!)
                prefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-tz-split-pre-commit",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "مدرسه ثبت‌نشده",
                            preferredStudyStartMinuteOfDay = 17 * 60,
                            preferredStudyEndMinuteOfDay = 21 * 60
                        ),
                        expectedRoomFingerprint = expectedFp,
                        previousRoomFingerprint = prevFp,
                        previousProfileUpdatedAtUtcMillis = splitSnapshot.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )
                val preCommitRecovery = updateUseCase.reconcilePendingMutation()
                assertTrue("Expected RolledBack for uncommitted tz-split, got $preCommitRecovery", preCommitRecovery is ProfileSyncRecoveryResult.RolledBack)
                assertEquals("دبیرستان فرزانگان", prefsRepo.getStudyPreferences().schoolName)
                assertEquals("UTC", metaRepo.getMetadata()!!.schoolTimeZoneId)
                assertNull(prefsRepo.getPendingMutationJournal())

                // Case B: Same split, Room commits (metadata unified to Asia/Tehran + monotonic timestamp), crash BEFORE Finalize -> MUST Roll Forward!
                val splitSnapshotB = metaRepo.getRoomProfileStateSnapshot()
                prefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-tz-split-post-commit",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "مدرسه پس از یکسان‌سازی",
                            preferredStudyStartMinuteOfDay = 17 * 60 + 30,
                            preferredStudyEndMinuteOfDay = 22 * 60
                        ),
                        expectedRoomFingerprint = expectedFp,
                        previousRoomFingerprint = prevFp,
                        previousProfileUpdatedAtUtcMillis = splitSnapshotB.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )
                val beforeCommitUpdatedAt = splitSnapshotB.profile.updatedAtUtcMillis
                // Even with frozen clock returning exact same timestamp, MetadataRepository guarantees monotonic updatedAtUtcMillis!
                metaRepo.saveStudentProfile(
                    displayName = "سارا محمدی",
                    gradeLevel = 11,
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Asia/Tehran",
                    dailyStudyTargetMinutes = 120,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
                assertTrue(
                    "updatedAtUtcMillis must be strictly monotonic even under frozen clock",
                    metaRepo.getStudentProfile()!!.updatedAtUtcMillis > beforeCommitUpdatedAt
                )

                val postCommitRecovery = updateUseCase.reconcilePendingMutation()
                assertTrue("Expected RolledForward for committed tz-split, got $postCommitRecovery", postCommitRecovery is ProfileSyncRecoveryResult.RolledForward)
                assertEquals("مدرسه پس از یکسان‌سازی", prefsRepo.getStudyPreferences().schoolName)
                assertEquals(17 * 60 + 30, prefsRepo.getStudyPreferences().preferredStudyStartMinuteOfDay)
                assertEquals("Asia/Tehran", metaRepo.getMetadata()!!.schoolTimeZoneId)
                assertNull(prefsRepo.getPendingMutationJournal())

                // Case C: Pure DataStore-only edit (no Room/metadata column changes) takes single-store path
                val updatedAtBeforePrefsOnly = metaRepo.getStudentProfile()!!.updatedAtUtcMillis
                val prefsOnlySnapshot = updateUseCase.execute(
                    ProfileEditForm(
                        displayName = "سارا محمدی",
                        educationStage = EducationStage.UPPER_SECONDARY,
                        gradeLevel = 11,
                        studyField = "ریاضی فیزیک",
                        schoolName = "مدرسه فقط DataStore",
                        academicYearText = "1404",
                        dailyTargetText = "120",
                        dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                        preferredStudyStartMinuteOfDay = 15 * 60,
                        preferredStudyEndMinuteOfDay = 20 * 60,
                        schoolTimeZoneId = "Asia/Tehran"
                    )
                )
                assertEquals("مدرسه فقط DataStore", prefsOnlySnapshot.schoolName)
                assertEquals(updatedAtBeforePrefsOnly, metaRepo.getStudentProfile()!!.updatedAtUtcMillis)
                assertNull(prefsRepo.getPendingMutationJournal())
            } finally {
                db.close()
            }
        }

    // Remediation Test 6 (P3C-MEDIUM-02):
    // Unknown/contradictory Room state OR malformed journal MUST produce RecoveryConflict,
    // NEVER clear the journal, NEVER auto-finalize DataStore, and block subsequent writes safely.
    @Test
    fun contradictoryRoomStateAndMalformedJournal_produceRecoveryConflict_preserveJournal_andHaltMutations() =
        runBlocking {
            val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
            val db = openPersistentDb(clock = clock)
            try {
                val metaRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
                val (prefsRepo, dataStore, _) = createIsolatedStudyPreferencesRepo()
                val completeUseCase = CompleteOnboardingUseCase(metaRepo, prefsRepo, clock)
                val updateUseCase = UpdateStudentProfileUseCase(metaRepo, prefsRepo, clock)
                seedCompletedUpperSecondaryProfile(completeUseCase)

                val preSnapshot = metaRepo.getRoomProfileStateSnapshot()
                val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    entity = preSnapshot.profile,
                    authoritativeMetadataTimeZoneId = preSnapshot.authoritativeTimeZoneId
                )
                val expectedFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    displayName = "سارا حالت هدف",
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    gradeLevel = 12,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    dailyStudyTargetMinutes = 180,
                    schoolTimeZoneId = "Asia/Tehran",
                    authoritativeMetadataTimeZoneId = "Asia/Tehran"
                )
                prefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-conflict-01",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "مدرسه در حالت تعارض",
                            preferredStudyStartMinuteOfDay = 18 * 60,
                            preferredStudyEndMinuteOfDay = 22 * 60
                        ),
                        expectedRoomFingerprint = expectedFp,
                        previousRoomFingerprint = prevFp,
                        previousProfileUpdatedAtUtcMillis = preSnapshot.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )

                // Externally mutate Room to an unrelated 3rd state (neither pre-commit nor post-commit!)
                metaRepo.saveStudentProfile(
                    displayName = "حالت سوم غیرمنتظره",
                    gradeLevel = 10,
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    studyField = "علوم تجربی",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Asia/Dubai",
                    dailyStudyTargetMinutes = 90,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )

                val recovery = updateUseCase.reconcilePendingMutation()
                assertTrue("Expected RecoveryConflict, got $recovery", recovery is ProfileSyncRecoveryResult.RecoveryConflict)
                assertEquals("tx-conflict-01", (recovery as ProfileSyncRecoveryResult.RecoveryConflict).transactionId)

                // Pending journal MUST NOT be cleared and committed DataStore MUST NOT be finalized!
                val stillPending = prefsRepo.getPendingMutationJournal()
                assertNotNull("Journal must remain preserved on RecoveryConflict", stillPending)
                assertEquals("tx-conflict-01", stillPending!!.transactionId)
                assertEquals("دبیرستان فرزانگان", prefsRepo.getStudyPreferences().schoolName)

                // Subsequent writes MUST halt with ProfileSyncRecoveryConflictException without touching Room
                var threwConflict = false
                try {
                    updateUseCase.execute(
                        ProfileEditForm(
                            displayName = "تلاش نوشتن هنگام تعارض",
                            educationStage = EducationStage.UPPER_SECONDARY,
                            gradeLevel = 12,
                            studyField = "ریاضی فیزیک",
                            schoolName = "مدرسه جدید",
                            academicYearText = "1404",
                            dailyTargetText = "120",
                            dailyTargetUnit = DailyTargetInputUnit.MINUTES,
                            preferredStudyStartMinuteOfDay = 16 * 60,
                            preferredStudyEndMinuteOfDay = 21 * 60,
                            schoolTimeZoneId = "Asia/Tehran"
                        )
                    )
                } catch (_: ProfileSyncRecoveryConflictException) {
                    threwConflict = true
                }
                assertTrue("execute() must throw ProfileSyncRecoveryConflictException on unresolved conflict", threwConflict)
                assertEquals("حالت سوم غیرمنتظره", metaRepo.getStudentProfile()?.displayName)

                // Also verify malformed partial journal keys produce RecoveryConflict without deleting keys
                prefsRepo.clearPendingMutation("tx-conflict-01")
                dataStore.edit { prefs ->
                    prefs[stringPreferencesKey("pending_profile_tx_id")] = "tx-malformed-partial"
                    // Deliberately omit required pending keys
                }
                val malformedRecovery = updateUseCase.reconcilePendingMutation()
                assertTrue(
                    "Expected RecoveryConflict on malformed journal, got $malformedRecovery",
                    malformedRecovery is ProfileSyncRecoveryResult.RecoveryConflict
                )
                assertEquals(
                    "tx-malformed-partial",
                    (malformedRecovery as ProfileSyncRecoveryResult.RecoveryConflict).transactionId
                )
                assertEquals(
                    "tx-malformed-partial",
                    dataStore.data.first()[stringPreferencesKey("pending_profile_tx_id")]
                )
            } finally {
                db.close()
            }
        }

    // Remediation Tests 7 & 8 (P3C-LOW-01):
    // - Transient IOException bursts recover automatically via retryWhen and emit real persisted data
    // - Persistent IOException emits explicit ReadFailure (never fake defaults), then recovers live
    //   on the SAME collector once disk recovers and requestPreferencesRetry() is called
    // - Non-IOException errors propagate and are NEVER swallowed
    @Test
    fun studyPreferencesStateFlow_recoversFromTransientIOException_andSupportsRetryAfterPersistentFailure() =
        runBlocking {
            val (realRepo, realDataStore, _) = createIsolatedStudyPreferencesRepo()
            val expectedRealPrefs = StudyPreferences(
                schoolName = "دبیرستان واقعی ذخیره‌شده",
                preferredStudyStartMinuteOfDay = 17 * 60,
                preferredStudyEndMinuteOfDay = 22 * 60
            )
            realRepo.saveStudyPreferences(expectedRealPrefs)

            val faultStore = FaultInjectableDataStore(realDataStore)
            val resilientRepo = StudyPreferencesRepository(
                dataStore = faultStore,
                maxReadRetries = 3,
                initialRetryBackoffMillis = 5L
            )

            // Part A: 2 transient IOExceptions (< maxReadRetries=3) -> automatic retryWhen recovery to real data
            faultStore.remainingTransientReadFailures.set(2)
            val recoveredState = resilientRepo.studyPreferencesStateFlow.first()
            assertTrue("Expected automatic Loaded recovery, got $recoveredState", recoveredState is StudyPreferencesReadState.Loaded)
            assertEquals(expectedRealPrefs, (recoveredState as StudyPreferencesReadState.Loaded).preferences)
            assertTrue("Expected at least 3 attempts (2 failures + 1 success)", faultStore.readAttempts.get() >= 3)

            // Part B: Persistent IOException (> maxReadRetries) -> ReadFailure, then live retry recovery!
            faultStore.failAllReads.set(true)
            val observedStates = CopyOnWriteArrayList<StudyPreferencesReadState>()
            val collectorJob = launch(Dispatchers.IO) {
                resilientRepo.studyPreferencesStateFlow.collect { observedStates += it }
            }
            try {
                waitForCondition { observedStates.any { it is StudyPreferencesReadState.ReadFailure } }
                assertTrue(
                    "Persistent IOException must never masquerade as Loaded default preferences",
                    observedStates.none { it is StudyPreferencesReadState.Loaded }
                )

                // Recover storage and trigger live re-subscription via requestPreferencesRetry()
                faultStore.failAllReads.set(false)
                resilientRepo.requestPreferencesRetry()

                waitForCondition { observedStates.any { it is StudyPreferencesReadState.Loaded } }
                val loaded = observedStates.last { it is StudyPreferencesReadState.Loaded } as StudyPreferencesReadState.Loaded
                assertEquals(expectedRealPrefs, loaded.preferences)
            } finally {
                collectorJob.cancel()
                collectorJob.join()
            }

            // Part C: Non-IOException error MUST NOT be swallowed!
            faultStore.nonIoReadError = IllegalStateException("Unexpected programming error")
            var propagatedNonIo = false
            try {
                resilientRepo.studyPreferencesStateFlow.first()
            } catch (ex: IllegalStateException) {
                propagatedNonIo = ex.message?.contains("Unexpected programming error") == true
            }
            assertTrue("Non-IOException must propagate without being swallowed", propagatedNonIo)
        }

    // Remediation Tests 9 & 10 (P3C-LOW-02):
    // - Startup Reconcile IOException in ProfileViewModel surfaces explicit Failed/Error state with
    //   canRetryLoadOrRecovery == true, never fakes Ready/Success, preserves journal & data, blocks
    //   editing/dismissal, and cleanly synchronizes Room & DataStore after onRetryRecovery().
    // - ProfileScreen renders profile_error_banner with profile_btn_retry and omits profile_missing_card.
    @Test
    fun profileViewModel_surfacesStartupReconcileFailure_preservesJournal_andSynchronizesAfterRetry() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metaRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (realPrefsRepo, realDataStore, _) = createIsolatedStudyPreferencesRepo()
            val faultStore = FaultInjectableDataStore(realDataStore)
            val faultPrefsRepo = StudyPreferencesRepository(
                dataStore = faultStore,
                maxReadRetries = 1,
                initialRetryBackoffMillis = 5L
            )
            val completeUseCase = CompleteOnboardingUseCase(metaRepo, realPrefsRepo, clock)

            runBlocking {
                seedCompletedUpperSecondaryProfile(completeUseCase)
                val preSnapshot = metaRepo.getRoomProfileStateSnapshot()
                val prevFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    entity = preSnapshot.profile,
                    authoritativeMetadataTimeZoneId = preSnapshot.authoritativeTimeZoneId
                )
                val expectedFp = StudyPreferencesRepository.computeRoomProfileFingerprint(
                    displayName = "سارا پس از تلاش مجدد",
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    gradeLevel = 12,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    dailyStudyTargetMinutes = 180,
                    schoolTimeZoneId = "Asia/Dubai",
                    authoritativeMetadataTimeZoneId = "Asia/Dubai"
                )
                realPrefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-vm-retry-01",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "دبیرستان پس از Retry",
                            preferredStudyStartMinuteOfDay = 18 * 60,
                            preferredStudyEndMinuteOfDay = 22 * 60
                        ),
                        expectedRoomFingerprint = expectedFp,
                        previousRoomFingerprint = prevFp,
                        previousProfileUpdatedAtUtcMillis = preSnapshot.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )
                metaRepo.saveStudentProfile(
                    displayName = "سارا پس از تلاش مجدد",
                    gradeLevel = 12,
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Asia/Dubai",
                    dailyStudyTargetMinutes = 180,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
            }

            // Inject startup read IOException BEFORE constructing ProfileViewModel
            faultStore.failAllReads.set(true)
            val updateUseCase = UpdateStudentProfileUseCase(metaRepo, faultPrefsRepo, clock)
            val vm = ProfileViewModel(updateUseCase)

            composeTestRule.setContent {
                val state by vm.uiState.collectAsStateWithLifecycle()
                HadafmandTheme(darkTheme = false, forceRtl = true) {
                    ProfileScreen(
                        themeMode = AppThemeMode.LIGHT,
                        onThemeModeChange = {},
                        profileUiState = state,
                        profileCallbacks = buildProfileCallbacks(vm)
                    )
                }
            }

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.recoveryStatus is ProfileRecoveryStatus.Failed
            }
            composeTestRule.waitForIdle()

            // Verify explicit failure state: NO fake Ready/Success, Retry enabled, journal intact!
            val failedState = vm.uiState.value
            assertTrue(failedState.status is ProfileLoadStatus.Error)
            assertTrue(failedState.recoveryStatus is ProfileRecoveryStatus.Failed)
            assertTrue(failedState.canRetryLoadOrRecovery)
            assertNotNull(failedState.errorMessage)
            assertNull(failedState.successMessage)

            // Editing and dismissing MUST NOT bypass the blocking recovery failure
            vm.onStartEditing()
            assertFalse(vm.uiState.value.isEditing)
            vm.onDismissFeedback()
            assertTrue(vm.uiState.value.status is ProfileLoadStatus.Error)
            assertTrue(vm.uiState.value.canRetryLoadOrRecovery)

            // UI MUST display error banner + Retry button, and MUST NOT falsely claim profile is missing
            composeTestRule.onNodeWithTag("profile_error_banner").assertIsDisplayed()
            composeTestRule.onNodeWithTag("profile_btn_retry").assertIsDisplayed()
            composeTestRule.onNodeWithTag("profile_missing_card").assertDoesNotExist()

            runBlocking {
                assertEquals("tx-vm-retry-01", realPrefsRepo.getPendingMutationJournal()?.transactionId)
                assertEquals("دبیرستان فرزانگان", realPrefsRepo.getStudyPreferences().schoolName)
            }

            // Resolve IOException and tap the Retry button in the UI!
            faultStore.failAllReads.set(false)
            composeTestRule.onNodeWithTag("profile_btn_retry").performClick()

            composeTestRule.waitUntil(5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiState.value.recoveryStatus == ProfileRecoveryStatus.Healthy &&
                    vm.uiState.value.status == ProfileLoadStatus.Ready &&
                    vm.uiState.value.persistedProfile?.schoolName == "دبیرستان پس از Retry"
            }
            composeTestRule.waitForIdle()

            val recoveredState = vm.uiState.value
            assertEquals(ProfileRecoveryStatus.Healthy, recoveredState.recoveryStatus)
            assertEquals(ProfileLoadStatus.Ready, recoveredState.status)
            assertFalse(recoveredState.canRetryLoadOrRecovery)
            assertNull(recoveredState.errorMessage)
            assertEquals("سارا پس از تلاش مجدد", recoveredState.persistedProfile?.displayName)
            assertEquals("دبیرستان پس از Retry", recoveredState.persistedProfile?.schoolName)
            assertEquals("Asia/Dubai", recoveredState.persistedProfile?.schoolTimeZoneId)

            composeTestRule.onNodeWithTag("profile_value_display_name").assertTextContains("سارا پس از تلاش مجدد")
            composeTestRule.onNodeWithTag("profile_value_school_name").assertTextContains("دبیرستان پس از Retry")

            runBlocking {
                assertNull(realPrefsRepo.getPendingMutationJournal())
                assertEquals("دبیرستان پس از Retry", realPrefsRepo.getStudyPreferences().schoolName)
            }
        } finally {
            db.close()
        }
    }

    // Remediation Test 11 (P3C-LOW-02 + P3C-MEDIUM-02):
    // ProfileViewModel MUST surface RecoveryConflict explicitly with isConflict=true,
    // canRetryLoadOrRecovery=true, never emit fake Ready/Success, and preserve the journal intact.
    @Test
    fun profileViewModel_surfacesRecoveryConflictExplicitly_andPreservesJournalWithoutFakingReady() {
        val clock = SchoolClock(calendarEngine, nowUtcMillisProvider = { aban1404UtcMillis })
        val db = openPersistentDb(clock = clock)
        try {
            val metaRepo = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
            val (prefsRepo, _, _) = createIsolatedStudyPreferencesRepo()
            val completeUseCase = CompleteOnboardingUseCase(metaRepo, prefsRepo, clock)
            val updateUseCase = UpdateStudentProfileUseCase(metaRepo, prefsRepo, clock)

            runBlocking {
                seedCompletedUpperSecondaryProfile(completeUseCase)
                val preSnapshot = metaRepo.getRoomProfileStateSnapshot()
                prefsRepo.stagePendingMutation(
                    PendingStudyPreferencesJournal(
                        transactionId = "tx-vm-conflict-01",
                        kind = PendingProfileMutationKind.PROFILE_UPDATE,
                        targetPreferences = StudyPreferences(
                            schoolName = "مدرسه در حالت تعارض VM",
                            preferredStudyStartMinuteOfDay = 18 * 60,
                            preferredStudyEndMinuteOfDay = 22 * 60
                        ),
                        expectedRoomFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
                            displayName = "حالت هدف ناموجود",
                            educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                            gradeLevel = 12,
                            studyField = "ریاضی فیزیک",
                            academicYearJalali = 1404,
                            dailyStudyTargetMinutes = 180,
                            schoolTimeZoneId = "Asia/Tehran",
                            authoritativeMetadataTimeZoneId = "Asia/Tehran"
                        ),
                        previousRoomFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
                            entity = preSnapshot.profile,
                            authoritativeMetadataTimeZoneId = preSnapshot.authoritativeTimeZoneId
                        ),
                        previousProfileUpdatedAtUtcMillis = preSnapshot.profile!!.updatedAtUtcMillis,
                        createdAtUtcMillis = aban1404UtcMillis
                    )
                )
                // Mutate Room to an unrelated 3rd state
                metaRepo.saveStudentProfile(
                    displayName = "تغییر خارجی غیرمنتظره",
                    gradeLevel = 10,
                    educationStage = EducationStage.UPPER_SECONDARY.persistedValue,
                    studyField = "علوم تجربی",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Europe/Berlin",
                    dailyStudyTargetMinutes = 90,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
            }

            val vm = ProfileViewModel(updateUseCase)
            waitForCondition { vm.uiState.value.recoveryStatus is ProfileRecoveryStatus.Failed }

            val state = vm.uiState.value
            val recoveryFailed = state.recoveryStatus as ProfileRecoveryStatus.Failed
            assertTrue("Expected conflict flag to be true", recoveryFailed.isConflict)
            assertTrue(state.status is ProfileLoadStatus.Error)
            assertTrue(state.canRetryLoadOrRecovery)
            assertNull(state.successMessage)
            assertNotNull(state.errorMessage)

            runBlocking {
                assertEquals("tx-vm-conflict-01", prefsRepo.getPendingMutationJournal()?.transactionId)
                assertEquals("دبیرستان فرزانگان", prefsRepo.getStudyPreferences().schoolName)
            }
        } finally {
            db.close()
        }
    }
}
