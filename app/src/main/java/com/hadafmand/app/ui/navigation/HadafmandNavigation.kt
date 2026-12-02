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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.hadafmand.app.R
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.onboarding.OnboardingCallbacks
import com.hadafmand.app.ui.onboarding.OnboardingGateStatus
import com.hadafmand.app.ui.onboarding.OnboardingLoadingScreen
import com.hadafmand.app.ui.onboarding.OnboardingScreen
import com.hadafmand.app.ui.onboarding.OnboardingUiState
import com.hadafmand.app.ui.profile.ProfileUiState
import com.hadafmand.app.ui.screens.AssignmentsScreen
import com.hadafmand.app.ui.screens.CalendarScreen
import com.hadafmand.app.ui.screens.HomeScreen
import com.hadafmand.app.ui.screens.ProfileCallbacks
import com.hadafmand.app.ui.screens.ProfileScreen
import com.hadafmand.app.ui.screens.SmartScreen
import com.hadafmand.app.ui.screens.SubjectsCallbacks
import com.hadafmand.app.ui.screens.SubjectsScreen
import com.hadafmand.app.ui.subjects.SubjectsUiState

const val ROUTE_SUBJECTS: String = "subjects"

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
    navController: NavHostController = rememberNavController()
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: HadafmandDestination.HOME.route

    val navigateToDestination: (HadafmandDestination) -> Unit = { destination ->
        if (destination == HadafmandDestination.PROFILE && currentRoute == ROUTE_SUBJECTS) {
            navController.popBackStack(HadafmandDestination.PROFILE.route, inclusive = false)
        } else {
            navController.navigate(destination.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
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
                        val selected = currentRoute == destination.route ||
                            (destination == HadafmandDestination.PROFILE && currentRoute == ROUTE_SUBJECTS)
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
                            val selected = currentRoute == destination.route ||
                                (destination == HadafmandDestination.PROFILE && currentRoute == ROUTE_SUBJECTS)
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
    onNavigateToTab: (HadafmandDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    NavHost(
        navController = navController,
        startDestination = HadafmandDestination.HOME.route,
        modifier = modifier.fillMaxSize()
    ) {
        composable(HadafmandDestination.HOME.route) {
            HomeScreen(onNavigateToTab = onNavigateToTab)
        }
        composable(HadafmandDestination.CALENDAR.route) {
            CalendarScreen()
        }
        composable(HadafmandDestination.ASSIGNMENTS.route) {
            AssignmentsScreen()
        }
        composable(HadafmandDestination.SMART.route) {
            SmartScreen()
        }
        composable(HadafmandDestination.PROFILE.route) {
            val openSubjectsAction: (() -> Unit)? = if (subjectsUiState != null && subjectsCallbacks != null) {
                {
                    navController.navigate(ROUTE_SUBJECTS) {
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
                onOpenSubjects = openSubjectsAction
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
    }
}
