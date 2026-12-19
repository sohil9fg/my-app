package com.hadafmand.app.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.assignments.AssignmentsViewModel
import com.hadafmand.app.ui.calendar.CalendarViewModel
import com.hadafmand.app.ui.home.HomeDashboardViewModel
import com.hadafmand.app.ui.localai.LocalAiChatCallbacks
import com.hadafmand.app.ui.localai.LocalAiChatViewModel
import com.hadafmand.app.ui.localai.LocalAiModelsCallbacks
import com.hadafmand.app.ui.localai.LocalAiModelsScreen
import com.hadafmand.app.ui.localai.LocalAiModelsViewModel
import com.hadafmand.app.ui.onboarding.OnboardingCallbacks
import com.hadafmand.app.ui.onboarding.OnboardingGateStatus
import com.hadafmand.app.ui.onboarding.OnboardingLoadingScreen
import com.hadafmand.app.ui.onboarding.OnboardingScreen
import com.hadafmand.app.ui.onboarding.OnboardingUiState
import com.hadafmand.app.ui.profile.BackupCallbacks
import com.hadafmand.app.ui.profile.BackupViewModel
import com.hadafmand.app.ui.profile.ProfileUiState
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewModel
import com.hadafmand.app.ui.screens.AssignmentsCallbacks
import com.hadafmand.app.ui.screens.AssignmentsScreen
import com.hadafmand.app.ui.screens.CalendarCallbacks
import com.hadafmand.app.ui.screens.CalendarScreen
import com.hadafmand.app.ui.screens.HomeScreen
import com.hadafmand.app.ui.screens.ProfileCallbacks
import com.hadafmand.app.ui.screens.ProfileScreen
import com.hadafmand.app.ui.screens.SmartHubCallbacks
import com.hadafmand.app.ui.screens.SmartScreen
import com.hadafmand.app.ui.screens.SubjectsCallbacks
import com.hadafmand.app.ui.screens.SubjectsScreen
import com.hadafmand.app.ui.screens.WeeklyScheduleCallbacks
import com.hadafmand.app.ui.screens.WeeklyScheduleScreen
import com.hadafmand.app.ui.smart.SmartHubViewModel
import com.hadafmand.app.ui.subjects.SubjectsUiState

const val ROUTE_SUBJECTS: String = "subjects"
const val ROUTE_WEEKLY_SCHEDULE: String = "weekly_schedule"
const val ROUTE_LOCAL_AI_MODELS: String = "local_ai_models"
private const val ARG_ORIGIN_TAB: String = "origin"
private const val ROUTE_WEEKLY_SCHEDULE_PATTERN: String =
    "$ROUTE_WEEKLY_SCHEDULE?$ARG_ORIGIN_TAB={$ARG_ORIGIN_TAB}"

fun weeklyScheduleRoute(origin: HadafmandDestination): String =
    "$ROUTE_WEEKLY_SCHEDULE?$ARG_ORIGIN_TAB=${origin.route}"

enum class HadafmandDestination(
    val route: String,
    @StringRes val labelResId: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val navTestTag: String
) {
    HOME(
        route = "home",
        labelResId = R.string.nav_home,
        selectedIcon = Icons.Filled.Home,
        unselectedIcon = Icons.Outlined.Home,
        navTestTag = "nav_item_home"
    ),
    CALENDAR(
        route = "calendar",
        labelResId = R.string.nav_calendar,
        selectedIcon = Icons.Filled.CalendarMonth,
        unselectedIcon = Icons.Outlined.CalendarMonth,
        navTestTag = "nav_item_calendar"
    ),
    ASSIGNMENTS(
        route = "assignments",
        labelResId = R.string.nav_assignments,
        selectedIcon = Icons.Filled.TaskAlt,
        unselectedIcon = Icons.Outlined.TaskAlt,
        navTestTag = "nav_item_assignments"
    ),
    SMART(
        route = "smart",
        labelResId = R.string.nav_smart,
        selectedIcon = Icons.Filled.AutoAwesome,
        unselectedIcon = Icons.Outlined.AutoAwesome,
        navTestTag = "nav_item_smart"
    ),
    PROFILE(
        route = "profile",
        labelResId = R.string.nav_profile,
        selectedIcon = Icons.Filled.Person,
        unselectedIcon = Icons.Outlined.Person,
        navTestTag = "nav_item_profile"
    )
}

/**
 * Top-level root gate deciding cleanly between [OnboardingLoadingScreen], [OnboardingScreen],
 * and the 5-tab [HadafmandAppShell] without flashing the wrong destination while Room loads.
 */
@Composable
fun HadafmandRoot(
    onboardingUiState: OnboardingUiState,
    onboardingCallbacks: OnboardingCallbacks,
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    profileUiState: ProfileUiState? = null,
    profileCallbacks: ProfileCallbacks? = null,
    subjectsUiState: SubjectsUiState? = null,
    subjectsCallbacks: SubjectsCallbacks? = null,
    weeklyScheduleViewModelFactory: ViewModelProvider.Factory? = null,
    homeDashboardViewModelFactory: ViewModelProvider.Factory? = null,
    calendarViewModelFactory: ViewModelProvider.Factory? = null,
    assignmentsViewModelFactory: ViewModelProvider.Factory? = null,
    smartHubViewModelFactory: ViewModelProvider.Factory? = null,
    backupViewModelFactory: ViewModelProvider.Factory? = null,
    localAiChatViewModelFactory: ViewModelProvider.Factory? = null,
    localAiModelsViewModelFactory: ViewModelProvider.Factory? = null,
    navController: NavHostController = rememberNavController()
) {
    when (onboardingUiState.status) {
        OnboardingGateStatus.Loading -> {
            OnboardingLoadingScreen()
        }

        OnboardingGateStatus.OnboardingRequired,
        OnboardingGateStatus.OnboardingInProgress,
        OnboardingGateStatus.Saving,
        is OnboardingGateStatus.Error -> {
            OnboardingScreen(
                uiState = onboardingUiState,
                callbacks = onboardingCallbacks
            )
        }

        OnboardingGateStatus.Completed -> {
            HadafmandAppShell(
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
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
                localAiModelsViewModelFactory = localAiModelsViewModelFactory,
                navController = navController
            )
        }
    }
}

@Composable
fun HadafmandAppShell(
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    profileUiState: ProfileUiState? = null,
    profileCallbacks: ProfileCallbacks? = null,
    subjectsUiState: SubjectsUiState? = null,
    subjectsCallbacks: SubjectsCallbacks? = null,
    weeklyScheduleViewModelFactory: ViewModelProvider.Factory? = null,
    homeDashboardViewModelFactory: ViewModelProvider.Factory? = null,
    calendarViewModelFactory: ViewModelProvider.Factory? = null,
    assignmentsViewModelFactory: ViewModelProvider.Factory? = null,
    smartHubViewModelFactory: ViewModelProvider.Factory? = null,
    backupViewModelFactory: ViewModelProvider.Factory? = null,
    localAiChatViewModelFactory: ViewModelProvider.Factory? = null,
    localAiModelsViewModelFactory: ViewModelProvider.Factory? = null,
    navController: NavHostController = rememberNavController()
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: HadafmandDestination.HOME.route
    val isOnWeeklySchedule = currentRoute.startsWith(ROUTE_WEEKLY_SCHEDULE)
    val weeklyScheduleOriginRoute = navBackStackEntry?.arguments?.getString(ARG_ORIGIN_TAB)
        ?: HadafmandDestination.CALENDAR.route

    val isDestinationSelected: (HadafmandDestination) -> Boolean = { destination ->
        currentRoute == destination.route ||
            (destination == HadafmandDestination.PROFILE && currentRoute == ROUTE_SUBJECTS) ||
            (destination == HadafmandDestination.SMART && currentRoute == ROUTE_LOCAL_AI_MODELS) ||
            (isOnWeeklySchedule && destination.route == weeklyScheduleOriginRoute)
    }

    val navigateToDestination: (HadafmandDestination) -> Unit = { destination ->
        when {
            destination == HadafmandDestination.PROFILE && currentRoute == ROUTE_SUBJECTS -> {
                navController.popBackStack(HadafmandDestination.PROFILE.route, inclusive = false)
            }

            isOnWeeklySchedule && destination.route == weeklyScheduleOriginRoute -> {
                navController.popBackStack(weeklyScheduleOriginRoute, inclusive = false)
            }

            else -> {
                navController.navigate(destination.route) {
                    popUpTo(navController.graph.findStartDestination().id) {
                        saveState = true
                    }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        if (useNavigationRail) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    modifier = Modifier.testTag("hadafmand_navigation_rail"),
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    HadafmandDestination.entries.forEach { destination ->
                        val selected = isDestinationSelected(destination)
                        val label = stringResource(destination.labelResId)
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigateToDestination(destination) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                                    contentDescription = label
                                )
                            },
                            label = {
                                Text(
                                    text = label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.testTag(destination.navTestTag)
                        )
                    }
                }
                Scaffold(
                    modifier = Modifier.weight(1f),
                    contentWindowInsets = WindowInsets.safeDrawing,
                    containerColor = MaterialTheme.colorScheme.background
                ) { innerPadding ->
                    HadafmandNavHost(
                        navController = navController,
                        themeMode = themeMode,
                        onThemeModeChange = onThemeModeChange,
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
                        localAiModelsViewModelFactory = localAiModelsViewModelFactory,
                        onNavigateToTab = navigateToDestination,
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        } else {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                contentWindowInsets = WindowInsets.safeDrawing,
                containerColor = MaterialTheme.colorScheme.background,
                bottomBar = {
                    NavigationBar(
                        modifier = Modifier.testTag("hadafmand_bottom_nav"),
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 3.dp,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        HadafmandDestination.entries.forEach { destination ->
                            val selected = isDestinationSelected(destination)
                            val label = stringResource(destination.labelResId)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToDestination(destination) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(destination.navTestTag)
                            )
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    HadafmandNavHost(
                        navController = navController,
                        themeMode = themeMode,
                        onThemeModeChange = onThemeModeChange,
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
                        localAiModelsViewModelFactory = localAiModelsViewModelFactory,
                        onNavigateToTab = navigateToDestination
                    )
                }
            }
        }
    }
}

@Composable
private fun HadafmandNavHost(
    navController: NavHostController,
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    profileUiState: ProfileUiState?,
    profileCallbacks: ProfileCallbacks?,
    subjectsUiState: SubjectsUiState?,
    subjectsCallbacks: SubjectsCallbacks?,
    weeklyScheduleViewModelFactory: ViewModelProvider.Factory?,
    homeDashboardViewModelFactory: ViewModelProvider.Factory?,
    calendarViewModelFactory: ViewModelProvider.Factory?,
    assignmentsViewModelFactory: ViewModelProvider.Factory?,
    smartHubViewModelFactory: ViewModelProvider.Factory?,
    backupViewModelFactory: ViewModelProvider.Factory?,
    localAiChatViewModelFactory: ViewModelProvider.Factory?,
    localAiModelsViewModelFactory: ViewModelProvider.Factory?,
    onNavigateToTab: (HadafmandDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    NavHost(
        navController = navController,
        startDestination = HadafmandDestination.HOME.route,
        modifier = modifier.fillMaxSize()
    ) {
        composable(HadafmandDestination.HOME.route) { backStackEntry ->
            val dashboardState = if (homeDashboardViewModelFactory != null) {
                val vm: HomeDashboardViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = homeDashboardViewModelFactory
                )
                vm.uiState.collectAsStateWithLifecycle().value
            } else {
                null
            }
            HomeScreen(
                onNavigateToTab = onNavigateToTab,
                dashboardState = dashboardState
            )
        }
        composable(HadafmandDestination.CALENDAR.route) { backStackEntry ->
            val openWeeklyScheduleAction: (() -> Unit)? = if (weeklyScheduleViewModelFactory != null) {
                {
                    navController.navigate(weeklyScheduleRoute(HadafmandDestination.CALENDAR)) {
                        launchSingleTop = true
                    }
                }
            } else {
                null
            }
            val (calState, calCallbacks) = if (calendarViewModelFactory != null) {
                val vm: CalendarViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = calendarViewModelFactory
                )
                val state by vm.uiState.collectAsStateWithLifecycle()
                val cb = remember(vm, context) {
                    CalendarCallbacks(
                        onSelectViewMode = vm::setViewMode,
                        onSelectDate = vm::selectDate,
                        onNavigateMonth = vm::navigateMonth,
                        onJumpToToday = vm::jumpToToday,
                        onAddOverlay = vm::addOverlayForSelectedDay,
                        onRemoveOverlay = vm::removeOverlay,
                        onSetMonthlyCheckEnabled = vm::setMonthlyCheckEnabled,
                        onPreviewHolidayPackUri = { uri -> vm.previewOfficialHolidayPackFromUri(context, uri) },
                        onApprovePendingHolidayPack = vm::approvePendingHolidayPack,
                        onDismissPendingHolidayPack = vm::dismissPendingHolidayPack,
                        onSelectPrayerCity = vm::selectPrayerCity,
                        onSyncPrayerTimesApi = vm::syncDisplayedMonthPrayerTimesFromApi,
                        onDismissMessages = vm::dismissMessages
                    )
                }
                state to cb
            } else {
                null to null
            }
            CalendarScreen(
                activeSchoolTimeZoneId = profileUiState?.persistedProfile?.schoolTimeZoneId
                    ?: SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
                onOpenWeeklySchedule = openWeeklyScheduleAction,
                calendarUiState = calState,
                calendarCallbacks = calCallbacks
            )
        }
        composable(HadafmandDestination.ASSIGNMENTS.route) { backStackEntry ->
            if (assignmentsViewModelFactory != null) {
                val vm: AssignmentsViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = assignmentsViewModelFactory
                )
                val state by vm.uiState.collectAsStateWithLifecycle()
                val cb = remember(vm, context) {
                    AssignmentsCallbacks(
                        onSelectFilter = vm::selectFilter,
                        onSearchQueryChanged = vm::updateSearchQuery,
                        onSaveAssignment = vm::saveAssignment,
                        onToggleAssignmentCompleted = vm::toggleAssignmentCompleted,
                        onUpdateAssignmentActualMinutes = vm::recordAssignmentActualMinutes,
                        onDeleteAssignment = vm::deleteAssignment,
                        onSaveExam = vm::saveExam,
                        onRecordExamScore = vm::recordExamScore,
                        onClearExamScore = vm::clearExamScore,
                        onDeleteExam = vm::deleteExam,
                        onAttachFileUri = { uri, asgId, exmId ->
                            vm.attachFileFromUri(context, uri, asgId, exmId)
                        },
                        onDeleteAttachment = vm::deleteAttachment,
                        onScheduleReminder = vm::scheduleReminder,
                        onCancelReminder = vm::cancelReminder,
                        onDismissMessages = vm::dismissMessages
                    )
                }
                AssignmentsScreen(uiState = state, callbacks = cb)
            } else {
                AssignmentsScreen()
            }
        }
        composable(HadafmandDestination.SMART.route) { backStackEntry ->
            if (smartHubViewModelFactory != null) {
                val vm: SmartHubViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = smartHubViewModelFactory
                )
                val state by vm.uiState.collectAsStateWithLifecycle()
                val cb = remember(vm, context) {
                    SmartHubCallbacks(
                        onSelectSection = vm::selectSection,
                        onShiftPlanDate = vm::shiftPlanDate,
                        onJumpPlanToToday = vm::jumpPlanToToday,
                        onGenerateDailyPlan = vm::generateOrRescheduleDailyPlan,
                        onGenerateWeeklyPlan = vm::generateWeeklyPlan,
                        onUpdatePlanItemStatus = vm::updatePlanItemStatus,
                        onActivatePlanVersion = vm::activatePlanVersion,
                        onLogStudySession = vm::logStudySession,
                        onSubmitAssistantPrompt = vm::submitAssistantPrompt,
                        onConfirmPendingAction = vm::confirmPendingAssistantAction,
                        onCancelPendingAction = vm::cancelPendingAssistantAction,
                        onUndoAssistantAction = vm::undoAssistantAction,
                        onCreateResearchProposal = vm::createResearchProposal,
                        onDecideResearchApproval = vm::decideResearchApproval,
                        onAddResearchSource = vm::addResearchSource,
                        onAddResearchFinding = vm::addResearchFinding,
                            onAddResearchUncertainty = vm::addResearchUncertainty,
                        onFinalizeResearchReport = vm::finalizeResearchReport,
                        onDeleteResearchProject = vm::deleteResearchProject,
                        onExportResearchPack = { pid, uri -> vm.exportResearchPackToUri(context, pid, uri) },
                        onImportResearchPack = { uri -> vm.importResearchPackFromUri(context, uri) },
                        onDismissMessages = vm::dismissMessages
                    )
                }
                val (localAiState, localAiCb) = if (localAiChatViewModelFactory != null) {
                    val chatVm: LocalAiChatViewModel = viewModel(
                        viewModelStoreOwner = backStackEntry,
                        factory = localAiChatViewModelFactory
                    )
                    val chatState by chatVm.uiState.collectAsStateWithLifecycle()
                    val chatCb = remember(chatVm, context, navController) {
                        LocalAiChatCallbacks(
                            onSendMessage = chatVm::sendMessage,
                            onDownloadStarterModel = chatVm::downloadStarterModel,
                            onDismissStarterOffer = chatVm::dismissStarterOffer,
                            onPauseStarterDownload = chatVm::pauseStarterDownload,
                            onCancelStarterDownload = chatVm::cancelStarterDownload,
                            onConsumePreservedDraft = chatVm::consumePreservedDraft,
                            onStopGeneration = chatVm::stopGeneration,
                            onRetryLastMessage = chatVm::retryLastMessage,
                            onNewConversation = chatVm::startNewConversation,
                            onSelectConversation = chatVm::selectConversation,
                            onRenameConversation = chatVm::renameConversation,
                            onDeleteConversation = chatVm::deleteConversation,
                            onAttachDocumentUri = { uri -> chatVm.attachDocumentUri(context, uri) },
                            onAttachVisionImageUri = { uri -> chatVm.attachVisionImageUri(context, uri) },
                            onClearAttachmentDraft = chatVm::clearAttachmentDraft,
                            onConfirmToolAction = chatVm::confirmPendingToolAction,
                            onCancelToolAction = chatVm::cancelPendingToolAction,
                            onUndoToolAction = chatVm::undoLastToolAction,
                            onDismissNotices = chatVm::dismissNotices,
                            onOpenModelManager = {
                                navController.navigate(ROUTE_LOCAL_AI_MODELS) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }
                    chatState to chatCb
                } else {
                    null to null
                }
                SmartScreen(
                    uiState = state,
                    callbacks = cb,
                    localAiChatUiState = localAiState,
                    localAiChatCallbacks = localAiCb
                )
            } else {
                SmartScreen()
            }
        }
        composable(HadafmandDestination.PROFILE.route) { backStackEntry ->
            val openSubjectsAction: (() -> Unit)? = if (subjectsUiState != null && subjectsCallbacks != null) {
                {
                    navController.navigate(ROUTE_SUBJECTS) {
                        launchSingleTop = true
                    }
                }
            } else {
                null
            }
            val openWeeklyScheduleAction: (() -> Unit)? = if (weeklyScheduleViewModelFactory != null) {
                {
                    navController.navigate(weeklyScheduleRoute(HadafmandDestination.PROFILE)) {
                        launchSingleTop = true
                    }
                }
            } else {
                null
            }
            val (backupState, backupCb) = if (backupViewModelFactory != null) {
                val vm: BackupViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = backupViewModelFactory
                )
                val state by vm.uiState.collectAsStateWithLifecycle()
                val cb = remember(vm, context) {
                    BackupCallbacks(
                        onExportBackupToUri = { uri, pass -> vm.exportBackupToUri(context, uri, pass) },
                        onInspectBackupFromUri = { uri, pass -> vm.inspectBackupFromUri(context, uri, pass) },
                        onConfirmRestore = vm::confirmAndExecuteRestore,
                        onCancelRestore = vm::cancelPendingRestore,
                        onRunHealthCheck = vm::runStorageAndReminderHealthCheck,
                        onDismissMessages = vm::dismissMessages
                    )
                }
                state to cb
            } else {
                null to null
            }
            val openLocalAiModelsAction: (() -> Unit)? = if (localAiModelsViewModelFactory != null) {
                {
                    navController.navigate(ROUTE_LOCAL_AI_MODELS) {
                        launchSingleTop = true
                    }
                }
            } else {
                null
            }
            ProfileScreen(
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
                profileUiState = profileUiState,
                profileCallbacks = profileCallbacks,
                activeSubjectsCount = subjectsUiState?.activeCount,
                onOpenSubjects = openSubjectsAction,
                onOpenWeeklySchedule = openWeeklyScheduleAction,
                onOpenLocalAiModels = openLocalAiModelsAction,
                backupUiState = backupState,
                backupCallbacks = backupCb
            )
        }
        composable(ROUTE_SUBJECTS) {
            if (subjectsUiState != null && subjectsCallbacks != null) {
                SubjectsScreen(
                    uiState = subjectsUiState,
                    callbacks = subjectsCallbacks,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
        }
        composable(ROUTE_LOCAL_AI_MODELS) { backStackEntry ->
            if (localAiModelsViewModelFactory != null) {
                val modelsVm: LocalAiModelsViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = localAiModelsViewModelFactory
                )
                val modelsState by modelsVm.uiState.collectAsStateWithLifecycle()
                val modelsCb = remember(modelsVm, context) {
                    LocalAiModelsCallbacks(
                        onSetSelectionMode = modelsVm::setSelectionMode,
                        onSetAccelerator = modelsVm::setAcceleratorPreference,
                        onSetWifiOnlyDownloads = modelsVm::setWifiOnlyDownloads,
                        onSetDownloadSource = modelsVm::setDownloadSource,
                        onSetMirrorDownloadsEnabled = modelsVm::setMirrorDownloadsEnabled,
                        onStartDownload = modelsVm::startDownload,
                        onPauseDownload = modelsVm::pauseDownload,
                        onCancelDownload = modelsVm::cancelDownload,
                        onImportSafUri = { uri, spec -> modelsVm.importLocalModelUri(context, uri, spec) },
                        onActivateModel = modelsVm::activateInstalledModel,
                        onDeleteModel = modelsVm::deleteInstalledModel,
                        onSetSaveHistory = modelsVm::setSaveConversationHistory,
                        onClearAllHistory = modelsVm::clearAllConversationHistory,
                        onSetAiMemoryEnabled = modelsVm::setAiMemoryEnabled,
                        onAddMemoryFact = modelsVm::addMemoryFact,
                        onDeleteMemoryFact = modelsVm::deleteMemoryFact,
                        onClearAllAiMemory = modelsVm::clearAllAiMemory,
                        onSetAttachmentPolicy = modelsVm::setAttachmentRetentionPolicy,
                        onClearAllAttachments = modelsVm::clearAllAttachments,
                        onDismissMessages = modelsVm::dismissMessages
                    )
                }
                LocalAiModelsScreen(
                    uiState = modelsState,
                    callbacks = modelsCb,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
        }
        composable(
            route = ROUTE_WEEKLY_SCHEDULE_PATTERN,
            arguments = listOf(
                navArgument(ARG_ORIGIN_TAB) {
                    type = NavType.StringType
                    defaultValue = HadafmandDestination.CALENDAR.route
                }
            )
        ) { backStackEntry ->
            if (weeklyScheduleViewModelFactory != null) {
                val weeklyScheduleViewModel: WeeklyScheduleViewModel = viewModel(
                    viewModelStoreOwner = backStackEntry,
                    factory = weeklyScheduleViewModelFactory
                )
                val weeklyScheduleUiState by weeklyScheduleViewModel.uiState.collectAsStateWithLifecycle()
                val weeklyScheduleCallbacks = remember(weeklyScheduleViewModel) {
                    WeeklyScheduleCallbacks(
                        onViewModeSelected = weeklyScheduleViewModel::onViewModeSelected,
                        onSelectWeekday = weeklyScheduleViewModel::onSelectWeekday,
                        onPreviousWeek = weeklyScheduleViewModel::onPreviousWeek,
                        onNextWeek = weeklyScheduleViewModel::onNextWeek,
                        onJumpToCurrentWeek = weeklyScheduleViewModel::onJumpToCurrentWeek,
                        onStartCreateSession = weeklyScheduleViewModel::onStartCreateSession,
                        onStartEditSession = weeklyScheduleViewModel::onStartEditSession,
                        onCancelEditor = weeklyScheduleViewModel::onCancelEditor,
                        onEditorSubjectSelected = weeklyScheduleViewModel::onEditorSubjectSelected,
                        onEditorModeChanged = weeklyScheduleViewModel::onEditorModeChanged,
                        onEditorWeekdaySelected = weeklyScheduleViewModel::onEditorWeekdaySelected,
                        onEditorSpecificDateChanged = weeklyScheduleViewModel::onEditorSpecificDateChanged,
                        onEditorStartTimeChanged = weeklyScheduleViewModel::onEditorStartTimeChanged,
                        onEditorEndTimeChanged = weeklyScheduleViewModel::onEditorEndTimeChanged,
                        onStepStartTime = weeklyScheduleViewModel::onStepStartTime,
                        onStepEndTime = weeklyScheduleViewModel::onStepEndTime,
                        onEditorLocationChanged = weeklyScheduleViewModel::onEditorLocationChanged,
                        onSaveSession = weeklyScheduleViewModel::onSaveSession,
                        onRequestDeleteSession = weeklyScheduleViewModel::onRequestDeleteSession,
                        onCancelDeleteSession = weeklyScheduleViewModel::onCancelDeleteSession,
                        onConfirmDeleteSession = weeklyScheduleViewModel::onConfirmDeleteSession,
                        onTimetableImagePicked = weeklyScheduleViewModel::onTimetableImagePicked,
                        onCancelPendingImagePreview = weeklyScheduleViewModel::onCancelPendingImagePreview,
                        onConfirmSaveTimetableImage = weeklyScheduleViewModel::onConfirmSaveTimetableImage,
                        onRequestRemoveTimetableImage = weeklyScheduleViewModel::onRequestRemoveTimetableImage,
                        onCancelRemoveTimetableImage = weeklyScheduleViewModel::onCancelRemoveTimetableImage,
                        onConfirmRemoveTimetableImage = weeklyScheduleViewModel::onConfirmRemoveTimetableImage,
                        onTimetableImageDecodeError = weeklyScheduleViewModel::onTimetableImageDecodeError,
                        onTimetableImageDecodeSuccess = weeklyScheduleViewModel::onTimetableImageDecodeSuccess,
                        onDismissFeedback = weeklyScheduleViewModel::onDismissFeedback,
                        onRetryLoad = weeklyScheduleViewModel::onRetryLoad
                    )
                }
                val openSubjectsFromSchedule: (() -> Unit)? =
                    if (subjectsUiState != null && subjectsCallbacks != null) {
                        {
                            navController.navigate(ROUTE_SUBJECTS) {
                                launchSingleTop = true
                            }
                        }
                    } else {
                        null
                    }
                WeeklyScheduleScreen(
                    uiState = weeklyScheduleUiState,
                    callbacks = weeklyScheduleCallbacks,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenSubjects = openSubjectsFromSchedule
                )
            }
        }
    }
}
