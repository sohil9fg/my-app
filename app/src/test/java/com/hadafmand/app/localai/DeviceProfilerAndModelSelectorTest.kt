package com.hadafmand.app.localai

import com.hadafmand.app.core.localai.model.ModelCatalog
import com.hadafmand.app.core.localai.model.ModelCompatibilityStatus
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelSelector
import com.hadafmand.app.core.localai.profiler.CapabilitySupportStatus
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.profiler.DeviceHardwareSnapshot
import com.hadafmand.app.core.localai.profiler.DeviceTelemetryProvider
import com.hadafmand.app.core.localai.profiler.DeviceThermalLevel
import com.hadafmand.app.core.localai.profiler.MeasuredPerformanceSnapshot
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfilerAndModelSelectorTest {

    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    private fun fakeHardware(
        totalRamBytes: Long = 6L * gb,
        availableRamBytes: Long = 2_800L * mb,
        freeStorageBytes: Long = 6L * gb,
        isArm64: Boolean = true,
        sdkInt: Int = 34,
        memoryPressure: MemoryPressureLevel = MemoryPressureLevel.LOW,
        thermal: DeviceThermalLevel = DeviceThermalLevel.NONE,
        runtimeVersion: String = DeviceHardwareSnapshot.RUNTIME_VERSION
    ): DeviceHardwareSnapshot = DeviceHardwareSnapshot(
        totalRamBytes = totalRamBytes,
        availableRamBytes = availableRamBytes,
        lowMemoryThresholdBytes = 512L * mb,
        isSystemLowMemory = memoryPressure == MemoryPressureLevel.CRITICAL,
        memoryPressure = memoryPressure,
        supportedAbis = if (isArm64) listOf("arm64-v8a", "armeabi-v7a") else listOf("armeabi-v7a"),
        isArm64 = isArm64,
        cpuCoreCount = 8,
        socModel = "TestSoC",
        freeInternalStorageBytes = freeStorageBytes,
        totalInternalStorageBytes = 64L * gb,
        androidSdkInt = sdkInt,
        thermalStatus = thermal,
        hasGpuAccelerationCandidate = isArm64,
        runtimeVersion = runtimeVersion
    )

    @Test
    fun lowRamDevice_isUnsupported_andBlocksAllModels() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 2L * gb,
            availableRamBytes = 650L * mb,
            memoryPressure = MemoryPressureLevel.CRITICAL
        )
        val profiler = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw })
        val report = profiler.profileDevice()

        assertEquals(DeviceCapabilityTier.UNSUPPORTED, report.tier)
        assertEquals(CapabilitySupportStatus.UNSUPPORTED, report.featureMatrix.textChat)
        assertEquals(CapabilitySupportStatus.UNSUPPORTED, report.featureMatrix.imageAnalysis)

        val decision = ModelSelector().selectModel(
            report = report,
            mode = ModelSelectionMode.AUTOMATIC,
            manualModelId = null
        )
        assertNull(decision.selectedModel)
        assertTrue(decision.evaluations.all { it.status == ModelCompatibilityStatus.INCOMPATIBLE })
    }

    @Test
    fun thirtyTwoBitAbiDevice_isUnsupported_evenWithHighRam() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 8L * gb,
            availableRamBytes = 4L * gb,
            isArm64 = false
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        assertEquals(DeviceCapabilityTier.UNSUPPORTED, report.tier)

        val eval = ModelSelector().evaluateModel(ModelCatalog.QWEN3_0_6B_INT8, report)
        assertFalse(eval.isRunnable)
        assertTrue(eval.blockingReasonsFa.any { it.contains("ARM64") })
    }

    @Test
    fun insufficientStorage_blocksModelDownload_butAllowsAlreadyInstalledEvaluation() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 6L * gb,
            availableRamBytes = 2_400L * mb,
            freeStorageBytes = 400L * mb
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        assertEquals(DeviceCapabilityTier.UNSUPPORTED, report.tier)

        val selector = ModelSelector()
        val notInstalled = selector.evaluateModel(ModelCatalog.QWEN3_0_6B_INT8, report, isAlreadyInstalled = false)
        assertFalse(notInstalled.isRunnable)
        assertTrue(notInstalled.blockingReasonsFa.any { it.contains("فضای آزاد") })

        val alreadyInstalled = selector.evaluateModel(ModelCatalog.QWEN3_0_6B_INT8, report, isAlreadyInstalled = true)
        assertTrue(alreadyInstalled.isRunnable)
    }

    @Test
    fun basicTierDeviceBelowStarterPolicy_blocksEvenCompactInt4_andHeavyVisionModel() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 3_000L * mb,
            availableRamBytes = 1_250L * mb,
            freeStorageBytes = 1_300L * mb,
            memoryPressure = MemoryPressureLevel.HIGH
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        assertEquals(DeviceCapabilityTier.BASIC, report.tier)
        assertEquals(CapabilitySupportStatus.UNSUPPORTED, report.featureMatrix.imageAnalysis)

        val decision = ModelSelector().selectModel(
            report = report,
            mode = ModelSelectionMode.AUTOMATIC,
            manualModelId = null
        )
        assertNull("A basic device below the starter RAM policy must not load even INT4", decision.selectedModel)
        assertEquals(ModelCompatibilityStatus.INCOMPATIBLE,
            decision.evaluations.first { it.spec.id == ModelCatalog.QWEN3_0_6B_INT4.id }.status)
        val gemmaEval = decision.evaluations.first { it.spec.id == ModelCatalog.GEMMA4_E2B_IT.id }
        assertEquals(ModelCompatibilityStatus.INCOMPATIBLE, gemmaEval.status)
    }

    @Test
    fun standardTierDevice_recommendsLightweightQwen3Int4() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 4_200L * mb,
            availableRamBytes = 2_800L * mb,
            freeStorageBytes = 3_000L * mb,
            memoryPressure = MemoryPressureLevel.MODERATE
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        assertEquals(DeviceCapabilityTier.STANDARD, report.tier)

        val decision = ModelSelector().selectModel(
            report = report,
            mode = ModelSelectionMode.AUTOMATIC,
            manualModelId = null
        )
        assertEquals(ModelCatalog.QWEN3_0_6B_INT4.id, decision.selectedModel?.id)
    }

    @Test
    fun manualSelectionCannotBypassRamRequirementsForAnInstalledModel() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 4_200L * mb,
            availableRamBytes = 2_000L * mb,
            freeStorageBytes = 3_000L * mb,
            memoryPressure = MemoryPressureLevel.LOW
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        val decision = ModelSelector().selectModel(
            report = report,
            mode = ModelSelectionMode.MANUAL,
            manualModelId = ModelCatalog.QWEN3_0_6B_INT4.id,
            installedModelIds = setOf(ModelCatalog.QWEN3_0_6B_INT4.id)
        )

        assertNull(decision.selectedModel)
        val evaluation = decision.evaluations.first { it.spec.id == ModelCatalog.QWEN3_0_6B_INT4.id }
        assertEquals(ModelCompatibilityStatus.INCOMPATIBLE, evaluation.status)
        assertTrue(evaluation.blockingReasonsFa.any { it.contains("رم آزاد") })
    }

    @Test
    fun advancedTierDevice_supportsVision_andAllowsManualVisionSelection() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 8L * gb,
            availableRamBytes = 4_200L * mb,
            freeStorageBytes = 12L * gb,
            memoryPressure = MemoryPressureLevel.LOW,
            thermal = DeviceThermalLevel.NONE
        )
        val profiler = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw })
        val reportBefore = profiler.profileDevice()
        assertEquals(DeviceCapabilityTier.ADVANCED, reportBefore.tier)
        assertEquals(CapabilitySupportStatus.SUPPORTED, reportBefore.featureMatrix.imageAnalysis)
        assertNull(reportBefore.measuredPerformance)

        // Record actual measured performance separately from hardware facts
        profiler.recordMeasuredPerformance(
            MeasuredPerformanceSnapshot(
                modelId = ModelCatalog.GEMMA4_E2B_IT.id,
                backendUsed = "GPU",
                modelLoadTimeMs = 1850L,
                timeToFirstTokenMs = 420L,
                tokensPerSecond = 11.4,
                peakHeapDeltaBytes = 120L * mb,
                measuredAtUtcMillis = 1_750_000_000_000L
            )
        )
        val reportAfter = profiler.profileDevice()
        assertNotNull(reportAfter.measuredPerformance)
        assertEquals(1850L, reportAfter.measuredPerformance?.modelLoadTimeMs)

        val manualDecision = ModelSelector().selectModel(
            report = reportAfter,
            mode = ModelSelectionMode.MANUAL,
            manualModelId = ModelCatalog.GEMMA4_E2B_IT.id
        )
        assertEquals(ModelCatalog.GEMMA4_E2B_IT.id, manualDecision.selectedModel?.id)
    }

    @Test
    fun severeThermalState_downgradesAdvancedToStandardAndAddsWarning() = runTest {
        val hw = fakeHardware(
            totalRamBytes = 8L * gb,
            availableRamBytes = 4_200L * mb,
            freeStorageBytes = 12L * gb,
            memoryPressure = MemoryPressureLevel.LOW,
            thermal = DeviceThermalLevel.SEVERE
        )
        val report = DeviceCapabilityProfiler(DeviceTelemetryProvider { hw }).profileDevice()
        assertEquals(DeviceCapabilityTier.STANDARD, report.tier)

        val eval = ModelSelector().evaluateModel(ModelCatalog.QWEN3_0_6B_INT8, report)
        assertEquals(ModelCompatibilityStatus.COMPATIBLE_WITH_WARNINGS, eval.status)
        assertTrue(eval.warningReasonsFa.any { it.contains("دمای دستگاه") })
    }
}
