package com.hadafmand.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.assignments.AssignmentsViewModel
import com.hadafmand.app.ui.calendar.CalendarViewModel
import com.hadafmand.app.ui.home.HomeDashboardViewModel
import com.hadafmand.app.ui.localai.LocalAiChatViewModel
import com.hadafmand.app.ui.localai.LocalAiModelsViewModel
import com.hadafmand.app.ui.navigation.HadafmandRoot
import com.hadafmand.app.ui.onboarding.OnboardingCallbacks
import com.hadafmand.app.ui.onboarding.OnboardingViewModel
import com.hadafmand.app.ui.profile.BackupViewModel
import com.hadafmand.app.ui.profile.ProfileViewModel
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewModel
import com.hadafmand.app.ui.screens.ProfileCallbacks
import com.hadafmand.app.ui.screens.SubjectsCallbacks
import com.hadafmand.app.ui.smart.SmartHubViewModel
import com.hadafmand.app.ui.subjects.SubjectViewModel
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as HadafmandApplication).container
        val themeRepository = container.themePreferencesRepository
        val onboardingViewModel = ViewModelProvider(
            this,
            OnboardingViewModel.Factory(container.completeOnboardingUseCase)
        )[OnboardingViewModel::class.java]
        val profileViewModel = ViewModelProvider(
            this,
            ProfileViewModel.Factory(container.updateStudentProfileUseCase)
        )[ProfileViewModel::class.java]
        val subjectViewModel = ViewModelProvider(
            this,
            SubjectViewModel.Factory(container.manageSubjectsUseCase)
        )[SubjectViewModel::class.java]
        val weeklyScheduleViewModelFactory = WeeklyScheduleViewModel.Factory(
            manageWeeklyScheduleUseCase = container.manageWeeklyScheduleUseCase,
            manageTimetableImageUseCase = container.manageTimetableImageUseCase
        )
        val homeDashboardViewModelFactory = HomeDashboardViewModel.factory(
            metadataRepository = container.metadataRepository,
            manageCalendarUseCase = container.manageCalendarUseCase,
            manageAssignmentsAndExamsUseCase = container.manageAssignmentsAndExamsUseCase,
            studyAnalyticsEngine = container.studyAnalyticsEngine,
            holidayPackManager = container.officialHolidayPackManager,
            calendarEngine = container.jalaliCalendarEngine,
            schoolClock = container.schoolClock
        )
        val calendarViewModelFactory = CalendarViewModel.factory(
            manageCalendarUseCase = container.manageCalendarUseCase,
            monthlyCalendarCheckManager = container.monthlyCalendarCheckManager,
            calendarEngine = container.jalaliCalendarEngine,
            schoolClock = container.schoolClock,
            prayerTimesRepository = container.prayerTimesRepository
        )
        val assignmentsViewModelFactory = AssignmentsViewModel.factory(
            useCase = container.manageAssignmentsAndExamsUseCase,
            attachmentStorageManager = container.attachmentStorageManager,
            reminderScheduler = container.reminderScheduler,
            calendarEngine = container.jalaliCalendarEngine,
            schoolClock = container.schoolClock
        )
        val smartHubViewModelFactory = SmartHubViewModel.factory(
            studyPlanUseCase = container.manageStudyPlanUseCase,
            analyticsEngine = container.studyAnalyticsEngine,
            assistantUseCase = container.localAssistantUseCase,
            researchUseCase = container.manageResearchUseCase,
            academicRepository = container.academicRepository,
            auditStore = container.operationAuditStore,
            calendarEngine = container.jalaliCalendarEngine,
            schoolClock = container.schoolClock
        )
        val backupViewModelFactory = BackupViewModel.factory(
            backupArchiveManager = container.backupArchiveManager,
            attachmentStorageManager = container.attachmentStorageManager,
            reminderScheduler = container.reminderScheduler
        )
        val localAiChatViewModelFactory = LocalAiChatViewModel.lazyFactory(
            orchestratorProvider = { container.localAIOrchestrator },
            modelManagerProvider = { container.modelManager },
            runtimeProvider = { container.localModelRuntime },
            conversationRepositoryProvider = { container.conversationRepository },
            fileProcessorProvider = { container.localFileProcessor },
            visionProcessorProvider = { container.visionProcessor },
            imageGenerationCoordinatorProvider = { container.offlineImageGenerationCoordinator }
        )
        val localAiModelsViewModelFactory = LocalAiModelsViewModel.lazyFactory(
            modelManagerProvider = { container.modelManager },
            preferencesRepositoryProvider = { container.localAiPreferencesRepository },
            conversationRepositoryProvider = { container.conversationRepository },
            memoryStoreProvider = { container.conversationMemoryStore },
            attachmentVaultProvider = { container.localAiAttachmentVault },
            orchestratorProvider = { container.localAIOrchestrator },
            modelStorageManagerProvider = { container.modelStorageManager }
        )

        setContent {
            val themeMode by themeRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = AppThemeMode.SYSTEM
            )
            val onboardingUiState by onboardingViewModel.uiState.collectAsStateWithLifecycle()
            val profileUiState by profileViewModel.uiState.collectAsStateWithLifecycle()
            val subjectsUiState by subjectViewModel.uiState.collectAsStateWithLifecycle()
            val coroutineScope = rememberCoroutineScope()

            val onboardingCallbacks = remember(onboardingViewModel) {
                OnboardingCallbacks(
                    onDisplayNameChanged = onboardingViewModel::onDisplayNameChanged,
                    onEducationStageSelected = onboardingViewModel::onEducationStageSelected,
                    onGradeLevelSelected = onboardingViewModel::onGradeLevelSelected,
                    onStudyFieldChanged = onboardingViewModel::onStudyFieldChanged,
                    onSchoolNameChanged = onboardingViewModel::onSchoolNameChanged,
                    onAcademicYearChanged = onboardingViewModel::onAcademicYearChanged,
                    onDailyTargetTextChanged = onboardingViewModel::onDailyTargetTextChanged,
                    onDailyTargetUnitChanged = onboardingViewModel::onDailyTargetUnitChanged,
                    onDailyTargetPresetSelected = onboardingViewModel::onDailyTargetPresetSelected,
                    onPreferredStudyStartChanged = onboardingViewModel::onPreferredStudyStartChanged,
                    onPreferredStudyEndChanged = onboardingViewModel::onPreferredStudyEndChanged,
                    onSchoolTimeZoneChanged = onboardingViewModel::onSchoolTimeZoneChanged,
                    onNextStep = onboardingViewModel::onNextStep,
                    onPreviousStep = onboardingViewModel::onPreviousStep,
                    onSubmit = onboardingViewModel::onSubmitOnboarding,
                    onDismissError = onboardingViewModel::onDismissError
                )
            }

            val profileCallbacks = remember(profileViewModel) {
                ProfileCallbacks(
                    onStartEditing = profileViewModel::onStartEditing,
                    onCancelEditing = profileViewModel::onCancelEditing,
                    onDisplayNameChanged = profileViewModel::onDisplayNameChanged,
                    onEducationStageSelected = profileViewModel::onEducationStageSelected,
                    onGradeLevelSelected = profileViewModel::onGradeLevelSelected,
                    onStudyFieldChanged = profileViewModel::onStudyFieldChanged,
                    onSchoolNameChanged = profileViewModel::onSchoolNameChanged,
                    onAcademicYearChanged = profileViewModel::onAcademicYearChanged,
                    onDailyTargetTextChanged = profileViewModel::onDailyTargetTextChanged,
                    onDailyTargetUnitChanged = profileViewModel::onDailyTargetUnitChanged,
                    onDailyTargetPresetSelected = profileViewModel::onDailyTargetPresetSelected,
                    onPreferredStudyStartChanged = profileViewModel::onPreferredStudyStartChanged,
                    onPreferredStudyEndChanged = profileViewModel::onPreferredStudyEndChanged,
                    onSchoolTimeZoneChanged = profileViewModel::onSchoolTimeZoneChanged,
                    onSaveChanges = profileViewModel::onSaveChanges,
                    onDismissFeedback = profileViewModel::onDismissFeedback,
                    onRetryRecovery = profileViewModel::onRetryRecovery
                )
            }

            val subjectsCallbacks = remember(subjectViewModel) {
                SubjectsCallbacks(
                    onFilterSelected = subjectViewModel::onFilterSelected,
                    onSearchQueryChanged = subjectViewModel::onSearchQueryChanged,
                    onClearSearch = subjectViewModel::onClearSearch,
                    onSortOptionSelected = subjectViewModel::onSortOptionSelected,
                    onOpenSubjectDetail = subjectViewModel::onOpenSubjectDetail,
                    onCloseSubjectDetail = subjectViewModel::onCloseSubjectDetail,
                    onStartCreateSubject = subjectViewModel::onStartCreateSubject,
                    onStartEditSubject = subjectViewModel::onStartEditSubject,
                    onCancelEditor = subjectViewModel::onCancelEditor,
                    onTitleChanged = subjectViewModel::onTitleChanged,
                    onColorSelected = subjectViewModel::onColorSelected,
                    onTeacherNameChanged = subjectViewModel::onTeacherNameChanged,
                    onImportanceWeightSelected = subjectViewModel::onImportanceWeightSelected,
                    onDifficultyLevelSelected = subjectViewModel::onDifficultyLevelSelected,
                    onSaveSubject = subjectViewModel::onSaveSubject,
                    onArchiveSubject = subjectViewModel::onArchiveSubject,
                    onUnarchiveSubject = subjectViewModel::onUnarchiveSubject,
                    onDismissFeedback = subjectViewModel::onDismissFeedback,
                    onRetryLoad = subjectViewModel::onRetryLoad
                )
            }

            val useDarkTheme = when (themeMode) {
                AppThemeMode.SYSTEM -> isSystemInDarkTheme()
                AppThemeMode.LIGHT -> false
                AppThemeMode.DARK -> true
            }

            HadafmandTheme(darkTheme = useDarkTheme, forceRtl = true) {
                HadafmandRoot(
                    onboardingUiState = onboardingUiState,
                    onboardingCallbacks = onboardingCallbacks,
                    themeMode = themeMode,
                    onThemeModeChange = { newMode ->
                        coroutineScope.launch {
                            themeRepository.setThemeMode(newMode)
                        }
                    },
                    profileUiState = profileUiState,
                    profileCallbacks = profileCallbacks,
                    subjectsUiState = subjectsUiState,
                    subjectsCallbacks = subjectsCallbacks,
                    weeklyScheduleViewModelFactory = weeklyScheduleViewModelFactory,
                    homeDashboardViewModelFactory = homeDashboardViewModelFactory,
                    calendarViewModelFactory = calendarViewModelFactory,
                    assignmentsViewModelFactory = assignmentsViewModelFactory,
                    smartHubViewModelFactory = smartHubViewModelFactory,
                    backupViewModelFactory = backupViewModelFactory,
                    localAiChatViewModelFactory = localAiChatViewModelFactory,
                    localAiModelsViewModelFactory = localAiModelsViewModelFactory
                )
            }
        }
    }
}
