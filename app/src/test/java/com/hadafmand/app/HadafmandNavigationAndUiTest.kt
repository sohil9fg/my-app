package com.hadafmand.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.navigation.HadafmandAppShell
import com.hadafmand.app.ui.theme.HadafmandTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric + Jetpack Compose UI & Navigation tests for Hadafmand Phase 1.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HadafmandNavigationAndUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun appResourcesAndWorkManager_areConfiguredCorrectlyForPhaseOne() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("هدفمند", context.getString(R.string.app_name))
        assertEquals("com.hadafmand.app", context.packageName)

        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val workManager = WorkManager.getInstance(context)
        assertNotNull(workManager)
    }

    @Test
    fun theme_enforcesRtlLayoutDirection() {
        var resolvedDirection: LayoutDirection? = null

        composeTestRule.setContent {
            HadafmandTheme(darkTheme = false, forceRtl = true) {
                resolvedDirection = LocalLayoutDirection.current
            }
        }
        composeTestRule.waitForIdle()

        assertEquals(LayoutDirection.Rtl, resolvedDirection)
    }

    @Test
    fun fiveTabNavigationBar_navigatesAcrossAllFiveScreensAndBackToHome() {
        composeTestRule.setContent {
            HadafmandTheme(darkTheme = false, forceRtl = true) {
                HadafmandAppShell(
                    themeMode = AppThemeMode.LIGHT,
                    onThemeModeChange = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        // Initial route is Home
        composeTestRule.onNodeWithTag("screen_home").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_home").assertIsSelected()

        // Navigate to Calendar (تقویم)
        composeTestRule.onNodeWithTag("nav_item_calendar").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_calendar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_calendar").assertIsSelected()

        // Navigate to Assignments (تکالیف)
        composeTestRule.onNodeWithTag("nav_item_assignments").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_assignments").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_assignments").assertIsSelected()

        // Navigate to Smart (هوشمند)
        composeTestRule.onNodeWithTag("nav_item_smart").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_smart").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_smart").assertIsSelected()

        // Navigate to Profile (پروفایل)
        composeTestRule.onNodeWithTag("nav_item_profile").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_profile").assertIsSelected()

        // Navigate back to Home (خانه)
        composeTestRule.onNodeWithTag("nav_item_home").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_home").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_home").assertIsSelected()
    }

    @Test
    fun profileThemeSwitcher_togglesBetweenLightAndDarkThemes() {
        var currentThemeMode by mutableStateOf(AppThemeMode.LIGHT)

        composeTestRule.setContent {
            HadafmandTheme(
                darkTheme = currentThemeMode == AppThemeMode.DARK,
                forceRtl = true
            ) {
                HadafmandAppShell(
                    themeMode = currentThemeMode,
                    onThemeModeChange = { currentThemeMode = it }
                )
            }
        }
        composeTestRule.waitForIdle()

        // Open Profile tab
        composeTestRule.onNodeWithTag("nav_item_profile").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("screen_profile").assertIsDisplayed()

        // Switch to Dark theme
        composeTestRule.onNodeWithTag("theme_option_dark").performClick()
        composeTestRule.waitForIdle()
        assertEquals(AppThemeMode.DARK, currentThemeMode)

        // Switch to System theme
        composeTestRule.onNodeWithTag("theme_option_system").performClick()
        composeTestRule.waitForIdle()
        assertEquals(AppThemeMode.SYSTEM, currentThemeMode)
    }
}
