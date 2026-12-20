package com.hadafmand.app.localai

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import com.hadafmand.app.core.localai.model.LocalAiModelState
import com.hadafmand.app.core.localai.model.ModelCatalog
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelSelector
import com.hadafmand.app.core.localai.preferences.LocalAiPreferences
import com.hadafmand.app.core.localai.profiler.CapabilityFeatureMatrix
import com.hadafmand.app.core.localai.profiler.CapabilitySupportStatus
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.profiler.DeviceHardwareSnapshot
import com.hadafmand.app.core.localai.profiler.DeviceThermalLevel
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.localai.LocalAiChatCallbacks
import com.hadafmand.app.ui.localai.LocalAiChatUiState
import com.hadafmand.app.ui.localai.LocalAiModelsCallbacks
import com.hadafmand.app.ui.localai.LocalAiModelsScreen
import com.hadafmand.app.ui.localai.LocalAiModelsUiState
import com.hadafmand.app.ui.navigation.HadafmandAppShell
import com.hadafmand.app.ui.navigation.HadafmandDestination
import com.hadafmand.app.ui.screens.SmartHubCallbacks
import com.hadafmand.app.ui.screens.SmartScreen
import com.hadafmand.app.ui.smart.SmartHubSection
import com.hadafmand.app.ui.smart.SmartHubUiState
import com.hadafmand.app.ui.theme.HadafmandTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalAiUiAndNavigationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun appShell_preservesExactlyFivePrimaryNavigationTabs() {
        assertEquals(5, HadafmandDestination.entries.size)
        composeTestRule.setContent {
            HadafmandTheme(darkTheme = false, forceRtl = true) {
                HadafmandAppShell(
                    themeMode = AppThemeMode.LIGHT,
                    onThemeModeChange = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("nav_item_home").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_calendar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_assignments").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_smart").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_profile").assertIsDisplayed()
    }

    @Test
    fun smartScreen_displaysLocalAiSegment_andOpensModelManagerCallback() {
        var openedModels = false
        var selectedSection = SmartHubSection.LOCAL_AI

        val smartCallbacks = SmartHubCallbacks(
            onSelectSection = { selectedSection = it },
            onShiftPlanDate = {},
            onJumpPlanToToday = {},
            onGenerateDailyPlan = {},
            onGenerateWeeklyPlan = {},
            onUpdatePlanItemStatus = { _, _, _ -> },
            onActivatePlanVersion = {},
            onLogStudySession = { _, _, _, _, _ -> },
            onSubmitAssistantPrompt = {},
            onConfirmPendingAction = {},
            onCancelPendingAction = {},
            onUndoAssistantAction = {},
            onCreateResearchProposal = { _, _, _ -> },
            onDecideResearchApproval = { _, _ -> },
            onAddResearchSource = { _, _, _, _ -> },
            onAddResearchFinding = { _, _, _, _ -> },
            onFinalizeResearchReport = {},
            onDeleteResearchProject = {},
            onExportResearchPack = { _, _ -> },
            onImportResearchPack = {},
            onDismissMessages = {}
        )
        val chatCallbacks = LocalAiChatCallbacks(
            onSendMessage = {},
            onStopGeneration = {},
            onRetryLastMessage = {},
            onNewConversation = {},
            onSelectConversation = {},
            onRenameConversation = { _, _ -> },
            onDeleteConversation = {},
            onAttachDocumentUri = {},
            onAttachVisionImageUri = {},
            onClearAttachmentDraft = {},
            onConfirmToolAction = {},
            onCancelToolAction = {},
            onUndoToolAction = {},
            onDismissNotices = {},
            onOpenModelManager = { openedModels = true }
        )

        composeTestRule.setContent {
            HadafmandTheme(darkTheme = false, forceRtl = true) {
                SmartScreen(
                    uiState = SmartHubUiState(selectedSection = selectedSection),
                    callbacks = smartCallbacks,
                    localAiChatUiState = LocalAiChatUiState(),
                    localAiChatCallbacks = chatCallbacks
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("smart_tab_planner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("smart_tab_local_ai").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_chat_section").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_image_generation_card").assertIsDisplayed()
        composeTestRule.onNodeWithText("تولید تصویر آفلاین").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_open_models_button").performClick()
        assertTrue(openedModels)
    }

    @Test
    fun localAiModelsScreen_rendersProfilerCatalogAndPrivacyControls() {
        val hw = DeviceHardwareSnapshot(
            totalRamBytes = 6L * 1024 * 1024 * 1024,
            availableRamBytes = 2_800L * 1024 * 1024,
            lowMemoryThresholdBytes = 512L * 1024 * 1024,
            isSystemLowMemory = false,
            memoryPressure = MemoryPressureLevel.LOW,
            supportedAbis = listOf("arm64-v8a"),
            isArm64 = true,
            cpuCoreCount = 8,
            socModel = "TestSoC",
            freeInternalStorageBytes = 8L * 1024 * 1024 * 1024,
            totalInternalStorageBytes = 64L * 1024 * 1024 * 1024,
            androidSdkInt = 34,
            thermalStatus = DeviceThermalLevel.NONE,
            hasGpuAccelerationCandidate = true
        )
        val report = DeviceCapabilityReport(
            hardware = hw,
            tier = DeviceCapabilityTier.STANDARD,
            featureMatrix = CapabilityFeatureMatrix(
                textChat = CapabilitySupportStatus.SUPPORTED,
                imageAnalysis = CapabilitySupportStatus.UNSUPPORTED,
                fileTextExtraction = CapabilitySupportStatus.SUPPORTED,
                largeMultimodalModel = CapabilitySupportStatus.LIMITED
            ),
            measuredPerformance = null,
            lightweightProbeDurationMs = null,
            assessmentTimestampUtcMillis = 1000L,
            disclaimersFa = listOf("تست")
        )
        val decision = ModelSelector().selectModel(report, ModelSelectionMode.AUTOMATIC, null)
        val modelState = LocalAiModelState(
            capabilityReport = report,
            preferences = LocalAiPreferences(),
            selectionDecision = decision,
            installedModels = emptyList(),
            activeInstalledModel = null,
            downloadProgressByModelId = emptyMap()
        )
        val callbacks = LocalAiModelsCallbacks(
            onSetSelectionMode = {},
            onSetAccelerator = {},
            onStartDownload = {},
            onPauseDownload = {},
            onCancelDownload = {},
            onImportSafUri = { _, _ -> },
            onActivateModel = {},
            onDeleteModel = {},
            onSetSaveHistory = {},
            onClearAllHistory = {},
            onSetAiMemoryEnabled = {},
            onAddMemoryFact = { _, _ -> },
            onDeleteMemoryFact = {},
            onClearAllAiMemory = {},
            onSetAttachmentPolicy = {},
            onClearAllAttachments = {},
            onDismissMessages = {}
        )

        composeTestRule.setContent {
            HadafmandTheme(darkTheme = false, forceRtl = true) {
                LocalAiModelsScreen(
                    uiState = LocalAiModelsUiState(modelState = modelState),
                    callbacks = callbacks,
                    onNavigateBack = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("screen_local_ai_models").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_profiler_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_models_list")
            .performScrollToNode(hasTestTag("local_ai_import_saf_button"))
        composeTestRule.onNodeWithTag("local_ai_import_saf_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_models_list")
            .performScrollToNode(hasTestTag("model_card_${ModelCatalog.QWEN3_0_6B_INT8.id}"))
        composeTestRule.onNodeWithTag("model_card_${ModelCatalog.QWEN3_0_6B_INT8.id}").assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_ai_models_list")
            .performScrollToNode(hasTestTag("local_ai_privacy_card"))
        composeTestRule.onNodeWithTag("local_ai_privacy_card").assertIsDisplayed()
    }
}
