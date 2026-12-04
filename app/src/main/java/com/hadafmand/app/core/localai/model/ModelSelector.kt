package com.hadafmand.app.core.localai.model

import com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.profiler.DeviceThermalLevel
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel

enum class ModelCompatibilityStatus(val labelFa: String) {
    RECOMMENDED("سازگار و پیشنهادی"),
    COMPATIBLE("سازگار"),
    COMPATIBLE_WITH_WARNINGS("سازگار با محدودیت منابع"),
    INCOMPATIBLE("ناسازگار با دستگاه")
}

data class ModelCompatibilityEvaluation(
    val spec: ModelSpec,
    val status: ModelCompatibilityStatus,
    val blockingReasonsFa: List<String>,
    val warningReasonsFa: List<String>,
    val score: Int
) {
    val isRunnable: Boolean
        get() = status != ModelCompatibilityStatus.INCOMPATIBLE
}

data class ModelSelectionDecision(
    val mode: ModelSelectionMode,
    val selectedModel: ModelSpec?,
    val evaluations: List<ModelCompatibilityEvaluation>,
    val summaryFa: String
)

/**
 * Evaluates real device compatibility for every catalog model using live available RAM,
 * memory pressure, ABI, free internal storage, runtime version, and thermal state.
 */
class ModelSelector(
    private val catalog: List<ModelSpec> = ModelCatalog.allModels
) {

    fun evaluateModel(
        spec: ModelSpec,
        report: DeviceCapabilityReport,
        isAlreadyInstalled: Boolean = false
    ): ModelCompatibilityEvaluation {
        val hw = report.hardware
        val blockers = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (hw.androidSdkInt < 24) {
            blockers += "نسخه اندروید دستگاه پایین‌تر از حداقل موردنیاز (Android 7.0 / API 24) است."
        }
        if (!hw.isArm64) {
            blockers += "پردازنده ۶۴ بیتی ARM64 (arm64-v8a) برای اجرای LiteRT-LM لازم است."
        }
        if (!isRuntimeVersionSufficient(hw.runtimeVersion, spec.requiredRuntimeVersion)) {
            blockers += "نسخه موتور محلی (${hw.runtimeVersion}) پایین‌تر از نسخه لازم (${spec.requiredRuntimeVersion}) است."
        }
        if (hw.memoryPressure == MemoryPressureLevel.CRITICAL) {
            blockers += "فشار حافظه رم دستگاه در وضعیت بحرانی است؛ ابتدا برنامه‌های پس‌زمینه را ببندید."
        }
        if (hw.totalRamBytes < spec.minTotalRamBytes) {
            blockers += "حافظه رم کل دستگاه کمتر از حداقل موردنیاز این مدل (${formatMb(spec.minTotalRamBytes)}) است."
        }
        if (hw.availableRamBytes < spec.minAvailableRamBytes) {
            blockers += "رم آزاد فعلی (${formatMb(hw.availableRamBytes)}) کمتر از نیاز تخمینی اجرا (${formatMb(spec.minAvailableRamBytes)}) است."
        }
        if (!isAlreadyInstalled && hw.freeInternalStorageBytes < spec.minFreeStorageBytes) {
            blockers += "فضای آزاد حافظه داخلی (${formatMb(hw.freeInternalStorageBytes)}) کمتر از فضای لازم (${formatMb(spec.minFreeStorageBytes)}) است."
        }

        if (hw.memoryPressure == MemoryPressureLevel.HIGH && blockers.isEmpty()) {
            warnings += "فشار حافظه رم بالاست؛ ممکن است سرعت تولید پاسخ کاهش یابد."
        }
        if (hw.thermalStatus == DeviceThermalLevel.SEVERE || hw.thermalStatus == DeviceThermalLevel.CRITICAL) {
            warnings += "دمای دستگاه بالاست؛ برای جلوگیری از داغ شدن، اجرای مدل سنگین توصیه نمی‌شود."
        }
        if (spec.artifactPinStatus == ArtifactPinStatus.PENDING_EXACT_ARTIFACT_PIN && !isAlreadyInstalled) {
            warnings += "دانلود مستقیم HTTPS این مدل هنوز قفل نشده است؛ فقط از طریق وارد کردن فایل محلی SAF قابل نصب است."
        }

        val status = when {
            blockers.isNotEmpty() -> ModelCompatibilityStatus.INCOMPATIBLE
            warnings.isNotEmpty() -> ModelCompatibilityStatus.COMPATIBLE_WITH_WARNINGS
            else -> ModelCompatibilityStatus.COMPATIBLE
        }

        val score = computeSuitabilityScore(spec, report, status, isAlreadyInstalled)
        return ModelCompatibilityEvaluation(
            spec = spec,
            status = status,
            blockingReasonsFa = blockers,
            warningReasonsFa = warnings,
            score = score
        )
    }

    fun selectModel(
        report: DeviceCapabilityReport,
        mode: ModelSelectionMode,
        manualModelId: String?,
        installedModelIds: Set<String> = emptySet(),
        preferVisionWhenSupported: Boolean = false
    ): ModelSelectionDecision {
        val rawEvaluations = catalog.map { spec ->
            evaluateModel(
                spec = spec,
                report = report,
                isAlreadyInstalled = spec.id in installedModelIds
            )
        }

        val runnable = rawEvaluations.filter { it.isRunnable }
        val autoBest = pickBestAutomatic(runnable, report.tier, installedModelIds, preferVisionWhenSupported)

        val finalEvaluations = rawEvaluations.map { eval ->
            if (autoBest != null && eval.spec.id == autoBest.spec.id && eval.status == ModelCompatibilityStatus.COMPATIBLE) {
                eval.copy(status = ModelCompatibilityStatus.RECOMMENDED)
            } else {
                eval
            }
        }.sortedByDescending { it.score }

        if (mode == ModelSelectionMode.MANUAL && !manualModelId.isNullOrBlank()) {
            val manualEval = finalEvaluations.firstOrNull { it.spec.id == manualModelId }
            if (manualEval != null && manualEval.isRunnable) {
                return ModelSelectionDecision(
                    mode = ModelSelectionMode.MANUAL,
                    selectedModel = manualEval.spec,
                    evaluations = finalEvaluations,
                    summaryFa = "مدل «${manualEval.spec.displayNameFa}» به صورت دستی انتخاب شده و با دستگاه شما سازگار است."
                )
            }
            val reason = manualEval?.blockingReasonsFa?.firstOrNull()
                ?: "مدل انتخابی در کاتالوگ موجود نیست."
            return ModelSelectionDecision(
                mode = ModelSelectionMode.MANUAL,
                selectedModel = null,
                evaluations = finalEvaluations,
                summaryFa = "مدل انتخابی با وضعیت فعلی گوشی سازگار نیست: $reason"
            )
        }

        val recommended = finalEvaluations.firstOrNull { it.spec.id == autoBest?.spec?.id }?.spec
        val summary = if (recommended != null) {
            "بر اساس ارزیابی واقعی دستگاه (رده ${report.tier.labelFa})، مدل «${recommended.displayNameFa}» پیشنهاد می‌شود."
        } else {
            "در وضعیت فعلی حافظه یا فضای ذخیره‌سازی، هیچ‌یک از مدل‌های محلی با گوشی سازگار نیستند."
        }
        return ModelSelectionDecision(
            mode = ModelSelectionMode.AUTOMATIC,
            selectedModel = recommended,
            evaluations = finalEvaluations,
            summaryFa = summary
        )
    }

    private fun pickBestAutomatic(
        runnable: List<ModelCompatibilityEvaluation>,
        tier: DeviceCapabilityTier,
        installedModelIds: Set<String>,
        preferVision: Boolean
    ): ModelCompatibilityEvaluation? {
        if (runnable.isEmpty()) return null
        // Prefer directly downloadable or already-installed models for automatic recommendation
        val candidates = runnable.filter { it.spec.canDirectDownload || it.spec.id in installedModelIds }
            .ifEmpty { runnable }

        if (preferVision && tier == DeviceCapabilityTier.ADVANCED) {
            candidates.firstOrNull { it.spec.supportsVision }?.let { return it }
        }
        // On Standard/Advanced devices prefer Qwen3-0.6B INT8 as fast reliable daily default unless user requests Vision
        if (tier >= DeviceCapabilityTier.STANDARD) {
            candidates.firstOrNull { it.spec.isRecommendedDefault }?.let { return it }
        }
        return candidates.maxByOrNull { it.score }
    }

    private fun computeSuitabilityScore(
        spec: ModelSpec,
        report: DeviceCapabilityReport,
        status: ModelCompatibilityStatus,
        isInstalled: Boolean
    ): Int {
        if (status == ModelCompatibilityStatus.INCOMPATIBLE) return -1000
        var score = 100
        if (status == ModelCompatibilityStatus.COMPATIBLE_WITH_WARNINGS) score -= 25
        if (spec.isRecommendedDefault) score += 20
        if (isInstalled) score += 15
        if (spec.canDirectDownload) score += 15
        if (report.tier == DeviceCapabilityTier.BASIC && spec.requiredTier == DeviceCapabilityTier.BASIC) {
            score += 30
        }
        if (report.tier == DeviceCapabilityTier.ADVANCED && spec.supportsVision) {
            score += 10
        }
        val measured = report.measuredPerformance
        if (measured != null && measured.modelId == spec.id) {
            val tps = measured.tokensPerSecond ?: 0.0
            if (tps >= 8.0) score += 15 else if (tps in 0.1..2.0) score -= 15
        }
        return score
    }

    private fun isRuntimeVersionSufficient(current: String, required: String): Boolean {
        val cur = current.split(".").mapNotNull { it.toIntOrNull() }
        val req = required.split(".").mapNotNull { it.toIntOrNull() }
        val len = maxOf(cur.size, req.size)
        for (i in 0 until len) {
            val c = cur.getOrElse(i) { 0 }
            val r = req.getOrElse(i) { 0 }
            if (c != r) return c > r
        }
        return true
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024L * 1024L)
        return if (mb >= 1024L) {
            String.format("%.1f گیگابایت", mb / 1024.0)
        } else {
            "$mb مگابایت"
        }
    }
}
