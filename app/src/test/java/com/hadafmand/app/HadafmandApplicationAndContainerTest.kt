package com.hadafmand.app

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 Sub-phase A verification tests for HadafmandApplication, AppContainer,
 * MainActivity container binding, and Room runtime availability.
 *
 * Uses [createAndroidComposeRule] so MainActivity's Compose Recomposer and frame clock
 * lifecycle are properly synchronized and torn down within Robolectric's shared sandbox.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HadafmandApplicationAndContainerTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun applicationContext_isHadafmandApplicationWithInitializedContainer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(
            "Expected HadafmandApplication registered in AndroidManifest.xml",
            context is HadafmandApplication
        )

        val app = context as HadafmandApplication
        assertNotNull(app.container)
        assertSame(app.applicationContext, app.container.applicationContext)

        val firstRepoRef = app.container.themePreferencesRepository
        val secondRepoRef = app.container.themePreferencesRepository
        assertNotNull(firstRepoRef)
        assertSame(firstRepoRef, secondRepoRef)
    }

    @Test
    fun mainActivity_createsSuccessfullyUsingHadafmandApplicationContainer() {
        composeTestRule.waitForIdle()

        val activity = composeTestRule.activity
        assertNotNull(activity)
        assertTrue(activity.application is HadafmandApplication)
        val container = (activity.application as HadafmandApplication).container
        assertNotNull(container.themePreferencesRepository)
        assertNotNull(container.studyPreferencesRepository)
        assertNotNull(container.completeOnboardingUseCase)

        // Phase 3 Sub-phase B: On fresh launch with no persisted student profile,
        // MainActivity must gate directly into Onboarding (never flashing Home).
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                composeTestRule.onNodeWithTag("screen_onboarding").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeTestRule.onNodeWithTag("screen_onboarding").assertIsDisplayed()
    }

    @Test
    fun roomRuntime_isAvailableOnClasspath() {
        assertNotNull(Room::class.java)
    }
}
