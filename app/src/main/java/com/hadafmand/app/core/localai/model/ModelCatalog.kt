package com.hadafmand.app.core.localai.model

import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier

enum class ModelTask(val labelFa: String) {
    TEXT_CHAT("گفت‌وگوی متنی"),
    PERSIAN_STUDY_HELP("کمک‌درسی فارسی"),
    DOCUMENT_QA("تحلیل متن استخراج‌شده فایل"),
    VISION_IMAGE_ANALYSIS("تحلیل تصویر (Vision)")
}

enum class ArtifactPinStatus(val labelFa: String) {
    VERIFIED_PINNED("تأییدشده با شناسه و SHA-256"),
    PENDING_EXACT_ARTIFACT_PIN("در انتظار تأیید نهایی هش (قابل ورود با SAF)")
}

enum class ModelSelectionMode(val labelFa: String) {
    AUTOMATIC("انتخاب خودکار (پیشنهادی)"),
    MANUAL("انتخاب دستی")
}

enum class AcceleratorPreference(val labelFa: String) {
    AUTO("خودکار (پیش‌فرض پایدار CPU)"),
    CPU_ONLY("فقط CPU"),
    GPU_PREFERRED("ترجیح GPU (آزمایشی — بازگشت خودکار به CPU)")
}

/**
 * Authoritative metadata specification for a local LiteRT-LM model artifact.
 */
data class ModelSpec(
    val id: String,
    val displayName: String,
    val displayNameFa: String,
    val version: String,
    val repository: String,
    val immutableRevision: String?,
    val fileName: String,
    val downloadUrl: String?,
    val fileSizeBytes: Long,
    val sha256: String?,
    val license: String,
    val licenseUrl: String,
    val supportedTasks: Set<ModelTask>,
    val supportsVision: Boolean,
    val requiredRuntimeVersion: String,
    val minTotalRamBytes: Long,
    val minAvailableRamBytes: Long,
    val minFreeStorageBytes: Long,
    val contextLengthTokens: Int,
    val verifiedInputFormats: Set<String>,
    val requiredTier: DeviceCapabilityTier,
    val limitationsFa: List<String>,
    val artifactPinStatus: ArtifactPinStatus,
    val isRecommendedDefault: Boolean = false
) {
    val canDirectDownload: Boolean
        get() = artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED &&
            fileSizeBytes > 0L &&
            !downloadUrl.isNullOrBlank() &&
            !sha256.isNullOrBlank() &&
            sha256.matches(SHA256_HEX_REGEX) &&
            !immutableRevision.isNullOrBlank() &&
            immutableRevision.matches(FULL_COMMIT_SHA_REGEX) &&
            downloadUrl.contains("/resolve/$immutableRevision/")

    companion object {
        val FULL_COMMIT_SHA_REGEX = Regex("^[0-9a-fA-F]{40}$")
        val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

/**
 * Curated catalog of open-license (Apache 2.0), ungated LiteRT-LM `.litertlm` models.
 * No model advertises capabilities that are unverified, and no unverified SHA-256 or
 * abbreviated commit hash is ever enabled for remote HTTPS downloads.
 */
object ModelCatalog {

    private const val MB = 1024L * 1024L

    /**
     * Full verified 40-character Git commit SHA on `litert-community/Qwen3-0.6B`
     * (tokenizer.json alignment update; replaces abbreviated `e668717`).
     */
    const val QWEN3_0_6B_VERIFIED_COMMIT_SHA = "e6687177e00897731e7716267eebd4eba0dde7c2"

    val QWEN3_0_6B_INT4 = ModelSpec(
        id = "qwen3-0.6b-int4",
        displayName = "Qwen3 0.6B (INT4 Compact)",
        displayNameFa = "Qwen3 0.6B سبک (مناسب گوشی‌های پایه — ورود با SAF)",
        version = "2026.01-wi4b32",
        repository = "litert-community/Qwen3-0.6B",
        immutableRevision = QWEN3_0_6B_VERIFIED_COMMIT_SHA,
        fileName = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
        downloadUrl = null,
        fileSizeBytes = 344_671_744L,
        sha256 = null,
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(
            ModelTask.TEXT_CHAT,
            ModelTask.PERSIAN_STUDY_HELP,
            ModelTask.DOCUMENT_QA
        ),
        supportsVision = false,
        requiredRuntimeVersion = "0.19.0",
        minTotalRamBytes = 2_600L * MB,
        minAvailableRamBytes = 1_100L * MB,
        minFreeStorageBytes = 1_000L * MB,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain"),
        requiredTier = DeviceCapabilityTier.BASIC,
        limitationsFa = listOf(
            "فقط متنی — قابلیت تحلیل تصویر (Vision) ندارد.",
            "دانلود مستقیم HTTPS این نسخه تا تطبیق نهایی هش SHA-256 دقیق روی شناسه کامیت غیرفعال است؛ می‌توانید فایل معتبر .litertlm را با SAF وارد کنید.",
            "پنجره زمینه حداکثر ۴۰۹۶ توکن است."
        ),
        artifactPinStatus = ArtifactPinStatus.PENDING_EXACT_ARTIFACT_PIN
    )

    val QWEN3_0_6B_INT8 = ModelSpec(
        id = "qwen3-0.6b-int8",
        displayName = "Qwen3 0.6B (INT8 Balanced)",
        displayNameFa = "Qwen3 0.6B متعادل (پیشنهادی گفت‌وگوی متنی)",
        version = "2026.01-int8",
        repository = "litert-community/Qwen3-0.6B",
        immutableRevision = QWEN3_0_6B_VERIFIED_COMMIT_SHA,
        fileName = "Qwen3-0.6B.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/$QWEN3_0_6B_VERIFIED_COMMIT_SHA/Qwen3-0.6B.litertlm",
        fileSizeBytes = 613_722_264L,
        sha256 = "c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108",
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(
            ModelTask.TEXT_CHAT,
            ModelTask.PERSIAN_STUDY_HELP,
            ModelTask.DOCUMENT_QA
        ),
        supportsVision = false,
        requiredRuntimeVersion = "0.18.0",
        minTotalRamBytes = 3_600L * MB,
        minAvailableRamBytes = 1_600L * MB,
        minFreeStorageBytes = 1_500L * MB,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain"),
        requiredTier = DeviceCapabilityTier.STANDARD,
        limitationsFa = listOf(
            "فقط متنی — قابلیت تحلیل تصویر (Vision) ندارد.",
            "پنجره زمینه حداکثر ۴۰۹۶ توکن است."
        ),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED,
        isRecommendedDefault = true
    )

    val QWEN2_5_1_5B_Q8 = ModelSpec(
        id = "qwen2.5-1.5b-q8",
        displayName = "Qwen2.5 1.5B Instruct (Q8)",
        displayNameFa = "Qwen2.5 1.5B پیشرفته متنی (ورود محلی با SAF)",
        version = "q8-ekv4096",
        repository = "litert-community/Qwen2.5-1.5B-Instruct",
        immutableRevision = null,
        fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        downloadUrl = null,
        fileSizeBytes = 1_650L * MB,
        sha256 = null,
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(
            ModelTask.TEXT_CHAT,
            ModelTask.PERSIAN_STUDY_HELP,
            ModelTask.DOCUMENT_QA
        ),
        supportsVision = false,
        requiredRuntimeVersion = "0.18.0",
        minTotalRamBytes = 5_400L * MB,
        minAvailableRamBytes = 2_600L * MB,
        minFreeStorageBytes = 3_500L * MB,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain"),
        requiredTier = DeviceCapabilityTier.STANDARD,
        limitationsFa = listOf(
            "فقط متنی — قابلیت تحلیل تصویر ندارد.",
            "دانلود مستقیم HTTPS تا تأیید نهایی هش SHA-256 فایل .litertlm غیرفعال است؛ می‌توانید فایل معتبر .litertlm را از طریق SAF وارد کنید."
        ),
        artifactPinStatus = ArtifactPinStatus.PENDING_EXACT_ARTIFACT_PIN
    )

    val GEMMA4_E2B_IT = ModelSpec(
        id = "gemma4-e2b-it",
        displayName = "Gemma 4 E2B IT (Multimodal)",
        displayNameFa = "Gemma 4 E2B چندوجهی (متن + تحلیل تصویر)",
        version = "b3ca0d2f",
        repository = "litert-community/gemma-4-E2B-it-litert-lm",
        immutableRevision = "b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1",
        fileName = "gemma-4-E2B-it.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1/gemma-4-E2B-it.litertlm",
        fileSizeBytes = 2_588_147_712L,
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(
            ModelTask.TEXT_CHAT,
            ModelTask.PERSIAN_STUDY_HELP,
            ModelTask.DOCUMENT_QA,
            ModelTask.VISION_IMAGE_ANALYSIS
        ),
        supportsVision = true,
        requiredRuntimeVersion = "0.18.0",
        minTotalRamBytes = 7_200L * MB,
        minAvailableRamBytes = 3_200L * MB,
        minFreeStorageBytes = 5_500L * MB,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain", "image/jpeg", "image/png", "image/webp"),
        requiredTier = DeviceCapabilityTier.ADVANCED,
        limitationsFa = listOf(
            "حجم بالا (~2.59 گیگابایت) — نیازمند گوشی رده پیشرفته با حداقل ۸ گیگابایت رم کل و ۵.۵ گیگابایت فضای آزاد.",
            "سرعت واقعی تحلیل تصویر بسته به پردازنده و GPU گوشی متفاوت است."
        ),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    val allModels: List<ModelSpec> = listOf(
        QWEN3_0_6B_INT8,
        QWEN3_0_6B_INT4,
        GEMMA4_E2B_IT,
        QWEN2_5_1_5B_Q8
    )

    fun findById(id: String?): ModelSpec? = allModels.firstOrNull { it.id == id }

    fun findBySha256(sha256Hex: String): ModelSpec? =
        allModels.firstOrNull {
            it.artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED &&
                !it.sha256.isNullOrBlank() &&
                it.sha256.equals(sha256Hex, ignoreCase = true)
        }
}
