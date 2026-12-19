package com.hadafmand.app.localai

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.hadafmand.app.core.localai.model.*
import com.hadafmand.app.core.localai.preferences.LocalAiPreferences
import com.hadafmand.app.core.localai.profiler.*
import com.hadafmand.app.ui.localai.*
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage1StarterSetupTest {
    @get:Rule val compose = createComposeRule()
    private val mb = 1024L * 1024
    private fun hardware(availableMb: Long = 4096, arm64: Boolean = true) = DeviceHardwareSnapshot(
        totalRamBytes = 8192 * mb, availableRamBytes = availableMb * mb,
        lowMemoryThresholdBytes = 512 * mb, isSystemLowMemory = false, memoryPressure = MemoryPressureLevel.LOW,
        supportedAbis = if (arm64) listOf("arm64-v8a") else listOf("armeabi-v7a"), isArm64 = arm64,
        cpuCoreCount = 8, socModel = "test", freeInternalStorageBytes = 8000 * mb, totalInternalStorageBytes = 64000 * mb,
        androidSdkInt = 34, thermalStatus = DeviceThermalLevel.NONE, hasGpuAccelerationCandidate = false)

    private fun state(availableMb: Long = 4096, dismissed: Boolean = false): LocalAiModelState = runBlocking {
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hardware(availableMb) }).profileDevice()
        LocalAiModelState(report, LocalAiPreferences(starterOfferDismissed = dismissed),
            ModelSelector().selectModel(report, ModelSelectionMode.AUTOMATIC, null), emptyList(), null, emptyMap())
    }
    private fun callbacks(onDownload: () -> Unit = {}, onLater: () -> Unit = {}) = LocalAiChatCallbacks(
        onSendMessage = {}, onStopGeneration = {}, onRetryLastMessage = {}, onNewConversation = {},
        onSelectConversation = {}, onRenameConversation = { _, _ -> }, onDeleteConversation = {},
        onAttachDocumentUri = {}, onAttachVisionImageUri = {}, onClearAttachmentDraft = {},
        onConfirmToolAction = {}, onCancelToolAction = {}, onUndoToolAction = {}, onDismissNotices = {},
        onOpenModelManager = {}, onDownloadStarterModel = onDownload, onDismissStarterOffer = onLater)
    private fun show(modelState: LocalAiModelState, cb: LocalAiChatCallbacks) {
        compose.setContent { HadafmandTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalAiChatSection(LocalAiChatUiState(modelState = modelState), cb)
            }
        } }
        compose.waitForIdle()
    }

    @Test fun firstChatRequiresAnExplicitTapBeforeStartingADownload() {
        var downloads = 0
        show(state(), callbacks(onDownload = { downloads++ }))
        compose.onNodeWithTag("local_ai_starter_offer").assertExists()
        assertEquals(0, downloads)
        compose.onNodeWithTag("local_ai_starter_consent").performScrollTo().performClick()
        assertEquals(1, downloads)
    }

    @Test fun lowFreeRamBlocksStarterConsent() {
        var downloads = 0
        show(state(availableMb = 1500), callbacks(onDownload = { downloads++ }))
        compose.onNodeWithTag("local_ai_starter_consent").assertIsNotEnabled()
        assertEquals(0, downloads)
    }

    @Test fun laterPreferenceSuppressesTheOffer() {
        show(state(dismissed = true), callbacks())
        compose.onNodeWithTag("local_ai_starter_offer").assertDoesNotExist()
    }

    @Test fun starterAdmissionRejectsAbiAndRamAndDoesNotInventMeasuredResults() = runBlocking {
        val profiler = DeviceCapabilityProfiler(DeviceTelemetryProvider { hardware(4096, arm64 = false) })
        val report = profiler.profileDevice()
        assertNull(report.measuredPerformance)
        val evaluation = ModelSelector().evaluateModel(ModelCatalog.QWEN3_0_6B_INT4, report)
        assertFalse(evaluation.isRunnable)
        assertTrue(evaluation.blockingReasonsFa.any { it.contains("ARM64") })
        val lowRam = DeviceCapabilityProfiler(DeviceTelemetryProvider { hardware(2000) }).profileDevice()
        assertFalse(ModelSelector().evaluateModel(ModelCatalog.QWEN3_0_6B_INT4, lowRam).isRunnable)
        assertTrue(ModelDownloadSources.forSpec(ModelCatalog.QWEN3_0_6B_INT4,
            ModelDownloadSourceId.HF_MIRROR, mirrorEnabled = false).single().url.startsWith("https://huggingface.co/"))
    }
}
