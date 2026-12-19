package com.hadafmand.app.core.localai.profiler

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

enum class MemoryPressureLevel(val labelFa: String) {
    LOW("پایدار"),
    MODERATE("متوسط"),
    HIGH("فشار بالا"),
    CRITICAL("بحرانی (کمبود رم)")
}

enum class DeviceThermalLevel(val labelFa: String) {
    NONE("عادی"),
    LIGHT("کمی گرم"),
    MODERATE("گرم (متوسط)"),
    SEVERE("داغ — محدودیت پردازش"),
    CRITICAL("حرارت بحرانی"),
    UNKNOWN("غیرقابل خواندن در این نسخه اندروید")
}

enum class DeviceCapabilityTier(val labelFa: String, val rank: Int) {
    UNSUPPORTED("ناسازگار با مدل محلی", 0),
    BASIC("پایه (Basic)", 1),
    STANDARD("استاندارد (Standard)", 2),
    ADVANCED("پیشرفته (Advanced)", 3)
}

enum class CapabilitySupportStatus(val labelFa: String) {
    SUPPORTED("پشتیبانی‌شده"),
    LIMITED("پشتیبانی با محدودیت"),
    UNSUPPORTED("پشتیبانی‌نشده")
}

/**
 * Raw verified hardware facts read directly from Android OS APIs.
 * Unknown or restricted fields are explicitly nullable or marked UNKNOWN — never fabricated.
 */
data class DeviceHardwareSnapshot(
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val lowMemoryThresholdBytes: Long,
    val isSystemLowMemory: Boolean,
    val memoryPressure: MemoryPressureLevel,
    val supportedAbis: List<String>,
    val isArm64: Boolean,
    val cpuCoreCount: Int,
    val socModel: String?,
    val freeInternalStorageBytes: Long,
    val totalInternalStorageBytes: Long,
    val androidSdkInt: Int,
    val thermalStatus: DeviceThermalLevel,
    val hasGpuAccelerationCandidate: Boolean,
    val runtimeVersion: String = RUNTIME_VERSION
) {
    companion object {
        const val RUNTIME_VERSION = "0.20.0"
    }
}

/**
 * Inference telemetry recorded ONLY after a real model execution.
 * Clearly separates directly measured facts (load time, TTFT, total monotonic duration,
 * emitted chars/sec, native heap / PSS memory) from approximate heuristic estimates
 * (`estimatedTokensPerSecond` derived from `chars / 4`).
 * Null when no model has been executed on this device yet.
 */
data class MeasuredPerformanceSnapshot(
    val modelId: String,
    val backendUsed: String,
    val modelLoadTimeMs: Long,
    val timeToFirstTokenMs: Long?,
    /** Heuristic token speed estimate (~4 chars/token); kept for compatibility with [estimatedTokensPerSecond]. */
    val tokensPerSecond: Double?,
    val peakHeapDeltaBytes: Long?,
    val measuredAtUtcMillis: Long,
    val totalGenerationDurationMs: Long? = null,
    val emittedCharacters: Int? = null,
    val measuredCharsPerSecond: Double? = null,
    val estimatedTokensPerSecond: Double? = tokensPerSecond,
    val isTokenSpeedEstimated: Boolean = true,
    val nativeHeapBytes: Long? = null,
    val processPssBytes: Long? = null
)

data class CapabilityFeatureMatrix(
    val textChat: CapabilitySupportStatus,
    val imageAnalysis: CapabilitySupportStatus,
    val fileTextExtraction: CapabilitySupportStatus,
    val largeMultimodalModel: CapabilitySupportStatus
)

data class DeviceCapabilityReport(
    val hardware: DeviceHardwareSnapshot,
    val tier: DeviceCapabilityTier,
    val featureMatrix: CapabilityFeatureMatrix,
    val measuredPerformance: MeasuredPerformanceSnapshot?,
    val lightweightProbeDurationMs: Long?,
    val assessmentTimestampUtcMillis: Long,
    val disclaimersFa: List<String>
)

fun interface DeviceTelemetryProvider {
    fun readHardwareSnapshot(): DeviceHardwareSnapshot
}

class AndroidDeviceTelemetryProvider(
    private val context: Context
) : DeviceTelemetryProvider {

    override fun readHardwareSnapshot(): DeviceHardwareSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        if (am != null) {
            am.getMemoryInfo(memInfo)
        }
        val totalRam = memInfo.totalMem.coerceAtLeast(0L)
        val availRam = memInfo.availMem.coerceAtLeast(0L)
        val threshold = memInfo.threshold.coerceAtLeast(0L)
        val isLowMem = memInfo.lowMemory

        val pressure = computeMemoryPressure(
            totalRamBytes = totalRam,
            availableRamBytes = availRam,
            lowMemoryThresholdBytes = threshold,
            isSystemLowMemory = isLowMem
        )

        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val isArm64 = android.os.Process.is64Bit() && abis.any { it.equals("arm64-v8a", ignoreCase = true) }
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        } else {
            null
        }

        val (freeStorage, totalStorage) = readStorageBytes(context.filesDir)
        val thermal = readThermalStatus(context)
        val gpuCandidate = detectGpuAccelerationCandidate(context, isArm64)

        return DeviceHardwareSnapshot(
            totalRamBytes = totalRam,
            availableRamBytes = availRam,
            lowMemoryThresholdBytes = threshold,
            isSystemLowMemory = isLowMem,
            memoryPressure = pressure,
            supportedAbis = abis,
            isArm64 = isArm64,
            cpuCoreCount = cores,
            socModel = socModel,
            freeInternalStorageBytes = freeStorage,
            totalInternalStorageBytes = totalStorage,
            androidSdkInt = Build.VERSION.SDK_INT,
            thermalStatus = thermal,
            hasGpuAccelerationCandidate = gpuCandidate
        )
    }

    private fun readStorageBytes(dir: File): Pair<Long, Long> {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrElse { 0L to 0L }
    }

    private fun readThermalStatus(context: Context): DeviceThermalLevel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return DeviceThermalLevel.UNKNOWN
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return DeviceThermalLevel.UNKNOWN
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> DeviceThermalLevel.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> DeviceThermalLevel.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> DeviceThermalLevel.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> DeviceThermalLevel.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> DeviceThermalLevel.CRITICAL
            else -> DeviceThermalLevel.UNKNOWN
        }
    }

    private fun detectGpuAccelerationCandidate(context: Context, isArm64: Boolean): Boolean {
        if (!isArm64) return false
        val hasOpenCl = File("/vendor/lib64/libOpenCL.so").exists() ||
            File("/system/vendor/lib64/libOpenCL.so").exists() ||
            File("/system/lib64/libOpenCL.so").exists()
        val hasVulkan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        } else {
            false
        }
        return hasOpenCl || hasVulkan
    }

    companion object {
        internal fun computeMemoryPressure(
            totalRamBytes: Long,
            availableRamBytes: Long,
            lowMemoryThresholdBytes: Long,
            isSystemLowMemory: Boolean
        ): MemoryPressureLevel {
            if (isSystemLowMemory) return MemoryPressureLevel.CRITICAL
            if (lowMemoryThresholdBytes > 0L && availableRamBytes <= lowMemoryThresholdBytes) {
                return MemoryPressureLevel.CRITICAL
            }
            val availRatio = if (totalRamBytes > 0L) {
                availableRamBytes.toDouble() / totalRamBytes.toDouble()
            } else {
                0.0
            }
            return when {
                availableRamBytes < 900L * MB || availRatio < 0.14 -> MemoryPressureLevel.CRITICAL
                availableRamBytes < 1_500L * MB || availRatio < 0.22 -> MemoryPressureLevel.HIGH
                availableRamBytes < 2_400L * MB || availRatio < 0.35 -> MemoryPressureLevel.MODERATE
                else -> MemoryPressureLevel.LOW
            }
        }

        private const val MB = 1024L * 1024L
    }
}

/**
 * Evaluates real device hardware resources without relying solely on total RAM,
 * distinguishes hardware facts from estimates and measured performance,
 * and never runs prolonged benchmarks automatically.
 */
class DeviceCapabilityProfiler(
    private val telemetryProvider: DeviceTelemetryProvider,
    private val clockUtcMillis: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    private var lastMeasuredPerformance: MeasuredPerformanceSnapshot? = null

    fun recordMeasuredPerformance(snapshot: MeasuredPerformanceSnapshot) {
        lastMeasuredPerformance = snapshot
        LocalAiSafeLogger.info(
            component = "DeviceCapabilityProfiler",
            event = "measured_performance_recorded",
            metadata = mapOf(
                "modelId" to snapshot.modelId,
                "backend" to snapshot.backendUsed,
                "loadMs" to snapshot.modelLoadTimeMs,
                "tps" to snapshot.tokensPerSecond
            )
        )
    }

    fun getLastMeasuredPerformance(): MeasuredPerformanceSnapshot? = lastMeasuredPerformance

    /**
     * Produces a structured capability report.
     *
     * @param runLightweightProbe If true, runs a short, cancellable (~15-30ms) CPU micro-probe
     * without stressing memory or battery. Defaults to false for passive checks.
     */
    suspend fun profileDevice(
        runLightweightProbe: Boolean = false
    ): DeviceCapabilityReport = withContext(Dispatchers.Default) {
        val hw = telemetryProvider.readHardwareSnapshot()
        val probeMs = if (runLightweightProbe) {
            runCancellableMicroProbe()
        } else {
            null
        }

        val tier = classifyTier(hw)
        val matrix = buildFeatureMatrix(hw, tier)
        val disclaimers = buildDisclaimers(hw, tier, lastMeasuredPerformance)

        LocalAiSafeLogger.info(
            component = "DeviceCapabilityProfiler",
            event = "device_profiled",
            metadata = mapOf(
                "tier" to tier.name,
                "sdk" to hw.androidSdkInt,
                "arm64" to hw.isArm64,
                "availMb" to (hw.availableRamBytes / (1024L * 1024L)),
                "freeStorageMb" to (hw.freeInternalStorageBytes / (1024L * 1024L)),
                "pressure" to hw.memoryPressure.name
            )
        )

        DeviceCapabilityReport(
            hardware = hw,
            tier = tier,
            featureMatrix = matrix,
            measuredPerformance = lastMeasuredPerformance,
            lightweightProbeDurationMs = probeMs,
            assessmentTimestampUtcMillis = clockUtcMillis(),
            disclaimersFa = disclaimers
        )
    }

    private suspend fun runCancellableMicroProbe(): Long {
        val startNs = System.nanoTime()
        var acc = 0.0
        for (block in 0 until 8) {
            if (!coroutineContext.isActive) throw CancellationException("Device probe cancelled")
            for (i in 1..4_000) {
                acc += (i * 0.137) / (block + 1.0)
            }
        }
        if (acc.isNaN()) return 0L
        return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
    }

    private fun classifyTier(hw: DeviceHardwareSnapshot): DeviceCapabilityTier {
        if (hw.androidSdkInt < MIN_SUPPORTED_SDK || !hw.isArm64) {
            return DeviceCapabilityTier.UNSUPPORTED
        }
        if (hw.memoryPressure == MemoryPressureLevel.CRITICAL) {
            return DeviceCapabilityTier.UNSUPPORTED
        }
        if (hw.availableRamBytes < BASIC_MIN_AVAIL_RAM || hw.totalRamBytes < BASIC_MIN_TOTAL_RAM) {
            return DeviceCapabilityTier.UNSUPPORTED
        }
        if (hw.freeInternalStorageBytes < BASIC_MIN_FREE_STORAGE) {
            return DeviceCapabilityTier.UNSUPPORTED
        }

        val thermalAllowsAdvanced = hw.thermalStatus != DeviceThermalLevel.SEVERE &&
            hw.thermalStatus != DeviceThermalLevel.CRITICAL

        val meetsAdvanced = hw.totalRamBytes >= ADVANCED_MIN_TOTAL_RAM &&
            hw.availableRamBytes >= ADVANCED_MIN_AVAIL_RAM &&
            hw.freeInternalStorageBytes >= ADVANCED_MIN_FREE_STORAGE &&
            hw.memoryPressure == MemoryPressureLevel.LOW &&
            thermalAllowsAdvanced

        if (meetsAdvanced) {
            return DeviceCapabilityTier.ADVANCED
        }

        val meetsStandard = hw.totalRamBytes >= STANDARD_MIN_TOTAL_RAM &&
            hw.availableRamBytes >= STANDARD_MIN_AVAIL_RAM &&
            hw.freeInternalStorageBytes >= STANDARD_MIN_FREE_STORAGE &&
            hw.memoryPressure != MemoryPressureLevel.HIGH

        if (meetsStandard) {
            return DeviceCapabilityTier.STANDARD
        }

        return DeviceCapabilityTier.BASIC
    }

    private fun buildFeatureMatrix(
        hw: DeviceHardwareSnapshot,
        tier: DeviceCapabilityTier
    ): CapabilityFeatureMatrix {
        val textChat = when (tier) {
            DeviceCapabilityTier.UNSUPPORTED -> CapabilitySupportStatus.UNSUPPORTED
            DeviceCapabilityTier.BASIC -> CapabilitySupportStatus.LIMITED
            DeviceCapabilityTier.STANDARD,
            DeviceCapabilityTier.ADVANCED -> CapabilitySupportStatus.SUPPORTED
        }
        val imageAnalysis = when {
            tier == DeviceCapabilityTier.ADVANCED -> CapabilitySupportStatus.SUPPORTED
            else -> CapabilitySupportStatus.UNSUPPORTED
        }
        val fileExtraction = if (hw.androidSdkInt >= MIN_SUPPORTED_SDK && hw.freeInternalStorageBytes >= 50L * MB) {
            CapabilitySupportStatus.SUPPORTED
        } else {
            CapabilitySupportStatus.LIMITED
        }
        val largeMultimodal = when (tier) {
            DeviceCapabilityTier.ADVANCED -> CapabilitySupportStatus.SUPPORTED
            DeviceCapabilityTier.STANDARD -> CapabilitySupportStatus.LIMITED
            else -> CapabilitySupportStatus.UNSUPPORTED
        }
        return CapabilityFeatureMatrix(
            textChat = textChat,
            imageAnalysis = imageAnalysis,
            fileTextExtraction = fileExtraction,
            largeMultimodalModel = largeMultimodal
        )
    }

    private fun buildDisclaimers(
        hw: DeviceHardwareSnapshot,
        tier: DeviceCapabilityTier,
        measured: MeasuredPerformanceSnapshot?
    ): List<String> = buildList {
        add("حافظه رم آزاد (Available RAM) مقدار ثابتی نیست و بسته به برنامه‌های باز گوشی تغییر می‌کند.")
        if (measured == null) {
            add("سرعت واقعی تولید توکن هنوز روی این دستگاه اندازه‌گیری نشده است و پس از اولین اجرای مدل ثبت می‌شود.")
        }
        if (hw.thermalStatus == DeviceThermalLevel.UNKNOWN) {
            add("وضعیت دمای دستگاه در این نسخه اندروید قابل خواندن نیست.")
        }
        if (tier != DeviceCapabilityTier.ADVANCED) {
            add("تحلیل تصویر نیازمند مدل چندوجهی سنگین (مانند Gemma 4 E2B) و دستگاه رده پیشرفته است.")
        }
        add("شتاب‌دهنده NPU نیازمند باینری اختصاصی هر تراشه است و در کاتالوگ عمومی نسخه اول غیرفعال است.")
    }

    companion object {
        private const val MB = 1024L * 1024L
        private const val GB = 1024L * MB

        const val MIN_SUPPORTED_SDK = 24

        // Realistic Android-reported thresholds (e.g., 4 GB phone reports ~3.6 GB, 8 GB phone ~7.3 GB)
        const val BASIC_MIN_TOTAL_RAM = 2_600L * MB
        const val BASIC_MIN_AVAIL_RAM = 1_100L * MB
        const val BASIC_MIN_FREE_STORAGE = 1_000L * MB

        const val STANDARD_MIN_TOTAL_RAM = 3_600L * MB
        const val STANDARD_MIN_AVAIL_RAM = 1_600L * MB
        const val STANDARD_MIN_FREE_STORAGE = 1_800L * MB

        const val ADVANCED_MIN_TOTAL_RAM = 7_200L * MB
        const val ADVANCED_MIN_AVAIL_RAM = 3_200L * MB
        const val ADVANCED_MIN_FREE_STORAGE = 5_500L * MB
    }
}
