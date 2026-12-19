package com.hadafmand.app.core.localai.model

import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier

enum class ModelTask(val labelFa: String) {
    TEXT_CHAT("گفت‌وگوی متنی"), PERSIAN_STUDY_HELP("کمک‌درسی فارسی"),
    DOCUMENT_QA("تحلیل متن استخراج‌شده فایل"), VISION_IMAGE_ANALYSIS("تحلیل تصویر (Vision)")
}
enum class ArtifactPinStatus(val labelFa: String) {
    VERIFIED_PINNED("هویت فایل دارای SHA-256 معتبر"),
    PENDING_EXACT_ARTIFACT_PIN("در انتظار تأیید هش؛ فقط ورود با SAF")
}
enum class ModelSelectionMode(val labelFa: String) {
    AUTOMATIC("انتخاب خودکار (پیشنهادی)"), MANUAL("انتخاب دستی")
}
enum class AcceleratorPreference(val labelFa: String) {
    AUTO("خودکار (پیش‌فرض پایدار CPU)"), CPU_ONLY("فقط CPU"),
    GPU_PREFERRED("ترجیح GPU (آزمایشی — بازگشت خودکار به CPU)")
}

data class ModelSpec(
    val id: String, val displayName: String, val displayNameFa: String, val version: String,
    val repository: String, val immutableRevision: String?, val fileName: String, val downloadUrl: String?,
    val fileSizeBytes: Long, val sha256: String?, val license: String, val licenseUrl: String,
    val supportedTasks: Set<ModelTask>, val supportsVision: Boolean, val requiredRuntimeVersion: String,
    val minTotalRamBytes: Long, val minAvailableRamBytes: Long, val minFreeStorageBytes: Long,
    val contextLengthTokens: Int, val verifiedInputFormats: Set<String>, val requiredTier: DeviceCapabilityTier,
    val limitationsFa: List<String>, val artifactPinStatus: ArtifactPinStatus,
    val isRecommendedDefault: Boolean = false,
    val initialContextLengthTokens: Int = contextLengthTokens,
    val maxOutputTokens: Int = 1024,
    val maxImagesPerSession: Int = 4
) {
    val canDirectDownload: Boolean get() = artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED &&
        fileSizeBytes > 0L && !downloadUrl.isNullOrBlank() && !sha256.isNullOrBlank() &&
        sha256.matches(SHA256_HEX_REGEX) && !immutableRevision.isNullOrBlank() &&
        immutableRevision.matches(FULL_COMMIT_SHA_REGEX) && downloadUrl.contains("/resolve/$immutableRevision/")
    companion object {
        val FULL_COMMIT_SHA_REGEX = Regex("^[0-9a-fA-F]{40}$")
        val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

/** Pins are for exact .litertlm bytes, never hashes of .task files or mutable branches.
 * Sources: HF /api/models/{repo}/revision/{40-char revision}?blobs=true (2026-12-07).
 * Hardware thresholds are conservative policies, not measurements in Hadafmand on real ARM64.
 */
object ModelCatalog {
    private const val MB = 1024L * 1024L
    const val QWEN3_0_6B_VERIFIED_COMMIT_SHA = "e6687177e00897731e7716267eebd4eba0dde7c2"
    const val SMOLVLM2_VERIFIED_COMMIT_SHA = "0243cfa30742de1eb0d43e143199439b32e99260"
    const val QWEN2_5_VERIFIED_COMMIT_SHA = "60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b"
    private val textTasks = setOf(ModelTask.TEXT_CHAT, ModelTask.PERSIAN_STUDY_HELP, ModelTask.DOCUMENT_QA)
    private val imageFormats = setOf("text/plain", "image/jpeg", "image/png", "image/webp")
    private const val LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0"
    private const val DEVICE_NOTICE = "پشتیبانی کد پیاده‌سازی شده است؛ اجرای این ترکیب در هدفمند روی گوشی واقعی ARM64 هنوز تأیید نشده است."

    val QWEN3_0_6B_INT4 = ModelSpec(
        id = "qwen3-0.6b-int4", displayName = "Qwen3 0.6B (INT4 Compact)",
        displayNameFa = "Qwen3 0.6B سبک — مدل آغازین", version = "e668717-wi4b32",
        repository = "litert-community/Qwen3-0.6B", immutableRevision = QWEN3_0_6B_VERIFIED_COMMIT_SHA,
        fileName = "Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/$QWEN3_0_6B_VERIFIED_COMMIT_SHA/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
        fileSizeBytes = 344_671_744L,
        sha256 = "03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856",
        license = "Apache 2.0", licenseUrl = LICENSE_URL, supportedTasks = textTasks,
        supportsVision = false, requiredRuntimeVersion = "0.19.0",
        minTotalRamBytes = 3_600L * MB, minAvailableRamBytes = 2_560L * MB, minFreeStorageBytes = 1_000L * MB,
        contextLengthTokens = 4096, initialContextLengthTokens = 2048, maxOutputTokens = 256,
        verifiedInputFormats = setOf("text/plain"), requiredTier = DeviceCapabilityTier.BASIC,
        limitationsFa = listOf("فقط متنی؛ زمینهٔ آغازین ۲۰۴۸ و حداکثر خروجی ۲۵۶ توکن است.",
            "RAM لازم، تخمین محافظه‌کارانه است و با حجم فایل برابر نیست.", DEVICE_NOTICE),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED, isRecommendedDefault = true
    )

    val QWEN3_0_6B_INT8 = ModelSpec(
        id = "qwen3-0.6b-int8", displayName = "Qwen3 0.6B (INT8 Balanced)",
        displayNameFa = "Qwen3 0.6B متعادل", version = "2026.01-int8",
        repository = "litert-community/Qwen3-0.6B", immutableRevision = QWEN3_0_6B_VERIFIED_COMMIT_SHA,
        fileName = "Qwen3-0.6B.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/$QWEN3_0_6B_VERIFIED_COMMIT_SHA/Qwen3-0.6B.litertlm",
        fileSizeBytes = 613_722_264L, sha256 = "c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108",
        license = "Apache 2.0", licenseUrl = LICENSE_URL, supportedTasks = textTasks, supportsVision = false,
        requiredRuntimeVersion = "0.18.0", minTotalRamBytes = 3_600L * MB,
        minAvailableRamBytes = 1_600L * MB, minFreeStorageBytes = 1_500L * MB,
        contextLengthTokens = 4096, verifiedInputFormats = setOf("text/plain"), requiredTier = DeviceCapabilityTier.STANDARD,
        limitationsFa = listOf("فقط متنی؛ پنجرهٔ زمینه حداکثر ۴۰۹۶ توکن است.", DEVICE_NOTICE),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    val SMOLVLM2_500M = ModelSpec(
        id = "smolvlm2-500m", displayName = "SmolVLM2 500M", displayNameFa = "SmolVLM2 500M تصویرخوان سبک",
        version = "0243cfa", repository = "litert-community/SmolVLM2-500M", immutableRevision = SMOLVLM2_VERIFIED_COMMIT_SHA,
        fileName = "SmolVLM2-500M.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/SmolVLM2-500M/resolve/$SMOLVLM2_VERIFIED_COMMIT_SHA/SmolVLM2-500M.litertlm",
        fileSizeBytes = 363_085_824L, sha256 = "7b432bbc0a5c54ba15ecb2f039a7711c1cfb1fe38badec01397a076b5043f74e",
        license = "Apache 2.0", licenseUrl = LICENSE_URL,
        supportedTasks = setOf(ModelTask.TEXT_CHAT, ModelTask.VISION_IMAGE_ANALYSIS), supportsVision = true,
        requiredRuntimeVersion = "0.20.0", minTotalRamBytes = 3_600L * MB,
        minAvailableRamBytes = 2_048L * MB, minFreeStorageBytes = 1_200L * MB,
        contextLengthTokens = 2048, maxOutputTokens = 256, maxImagesPerSession = 1,
        verifiedInputFormats = imageFormats, requiredTier = DeviceCapabilityTier.STANDARD,
        limitationsFa = listOf("برای هر تصویر جلسهٔ تازه ساخته می‌شود؛ کیفیت خواندن متن فارسی نیازمند آزمون است.", DEVICE_NOTICE),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    val QWEN2_5_1_5B_Q8 = ModelSpec(
        id = "qwen2.5-1.5b-q8", displayName = "Qwen2.5 1.5B Instruct (Q8)", displayNameFa = "Qwen2.5 1.5B پیشرفته متنی",
        version = "60257f9-q8-ekv4096", repository = "litert-community/Qwen2.5-1.5B-Instruct", immutableRevision = QWEN2_5_VERIFIED_COMMIT_SHA,
        fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/$QWEN2_5_VERIFIED_COMMIT_SHA/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        fileSizeBytes = 1_597_922_856L, sha256 = "c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e",
        license = "Apache 2.0", licenseUrl = LICENSE_URL, supportedTasks = textTasks, supportsVision = false,
        requiredRuntimeVersion = "0.18.0", minTotalRamBytes = 5_400L * MB,
        minAvailableRamBytes = 2_600L * MB, minFreeStorageBytes = 3_500L * MB,
        contextLengthTokens = 4096, verifiedInputFormats = setOf("text/plain"), requiredTier = DeviceCapabilityTier.ADVANCED,
        limitationsFa = listOf("فقط متنی؛ دانلود حجیم است.", DEVICE_NOTICE), artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    val GEMMA4_E2B_IT = ModelSpec(
        id = "gemma4-e2b-it", displayName = "Gemma 4 E2B IT (Multimodal)", displayNameFa = "Gemma 4 E2B چندوجهی",
        version = "b3ca0d2f", repository = "litert-community/gemma-4-E2B-it-litert-lm",
        immutableRevision = "b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1", fileName = "gemma-4-E2B-it.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/b3ca0d2f076785a8f4b2219ddbd2bdb99954eae1/gemma-4-E2B-it.litertlm",
        fileSizeBytes = 2_588_147_712L, sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        license = "Apache 2.0", licenseUrl = LICENSE_URL, supportedTasks = textTasks + ModelTask.VISION_IMAGE_ANALYSIS,
        supportsVision = true, requiredRuntimeVersion = "0.18.0", minTotalRamBytes = 7_200L * MB,
        minAvailableRamBytes = 3_200L * MB, minFreeStorageBytes = 5_500L * MB,
        contextLengthTokens = 4096, verifiedInputFormats = imageFormats, requiredTier = DeviceCapabilityTier.ADVANCED,
        limitationsFa = listOf("مدل حجیم برای گوشی پیشرفته؛ سرعت واقعی به CPU و GPU بستگی دارد.", DEVICE_NOTICE),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    val allModels = listOf(QWEN3_0_6B_INT8, QWEN3_0_6B_INT4, SMOLVLM2_500M, GEMMA4_E2B_IT, QWEN2_5_1_5B_Q8)
    fun findById(id: String?): ModelSpec? = allModels.firstOrNull { it.id == id }
    fun findBySha256(sha256Hex: String): ModelSpec? = allModels.firstOrNull {
        it.artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED && it.sha256?.equals(sha256Hex, true) == true
    }
}
