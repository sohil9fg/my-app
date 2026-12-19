package com.hadafmand.app.core.localai.imagegeneration

import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.profiler.DeviceHardwareSnapshot
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

data class ImageGenerationModelPin(
    val modelId: String,
    val fileSizeBytes: Long,
    val sha256Hex: String?,
    val licenseIdentifier: String?,
    val licenseVerifiedOpen: Boolean,
    val minimumAndroidSdk: Int,
    val supportedAbis: Set<String>,
    val minimumTotalRamBytes: Long,
    val minimumAvailableRamBytes: Long,
    val minimumFreeStorageBytes: Long,
    val compatibleLiteRtLmVersion: String,
    val engineId: String,
    val engineVersion: String
)

data class InstalledImageGenerationModel(
    val pin: ImageGenerationModelPin,
    val modelFile: File
)

fun interface InstalledImageGenerationModelProvider {
    suspend fun findInstalledModel(): InstalledImageGenerationModel?
}

object NoInstalledImageGenerationModelProvider : InstalledImageGenerationModelProvider {
    override suspend fun findInstalledModel(): InstalledImageGenerationModel? = null
}

data class GeneratedImageOutput(
    val bytes: ByteArray,
    val mimeType: String
)

data class StoredGeneratedImage(
    val id: String,
    val mimeType: String
)

interface SecureGeneratedImageStore {
    suspend fun store(output: GeneratedImageOutput): StoredGeneratedImage
}

interface OfflineImageGenerationEngine : Closeable {
    suspend fun generate(prompt: String): GeneratedImageOutput
}

interface OfflineImageGenerationEngineFactory {
    val engineId: String
    val engineVersion: String
    fun create(modelFile: File): OfflineImageGenerationEngine
}

enum class ImageGenerationUnavailableReason {
    MODEL_NOT_INSTALLED,
    INVALID_ARTIFACT_PIN,
    LICENSE_NOT_APPROVED,
    DEVICE_NOT_SUPPORTED,
    INSUFFICIENT_RAM,
    INSUFFICIENT_STORAGE,
    ENGINE_NOT_AVAILABLE,
    MODEL_FILE_INVALID,
    CHECK_FAILED
}

data class OfflineImageGenerationAvailability(
    val isAvailable: Boolean,
    val reason: ImageGenerationUnavailableReason?,
    val messageFa: String,
    val modelId: String? = null
) {
    companion object {
        fun noPinnedModel(): OfflineImageGenerationAvailability = unavailable(
            reason = ImageGenerationUnavailableReason.MODEL_NOT_INSTALLED,
            messageFa = NO_PINNED_MODEL_MESSAGE_FA
        )

        fun unavailable(
            reason: ImageGenerationUnavailableReason,
            messageFa: String
        ): OfflineImageGenerationAvailability = OfflineImageGenerationAvailability(
            isAvailable = false,
            reason = reason,
            messageFa = messageFa
        )

        fun ready(modelId: String): OfflineImageGenerationAvailability = OfflineImageGenerationAvailability(
            isAvailable = true,
            reason = null,
            messageFa = "مدل تولید تصویر محلی Pin‌شده و سازگار آماده است؛ اجرا بدون سرویس ابری انجام می‌شود.",
            modelId = modelId
        )

        const val NO_PINNED_MODEL_MESSAGE_FA =
            "مدل تولید تصویر آفلاینِ سازگار با هش SHA-256 و مجوز بازِ تأییدشده نصب نیست. مدل‌های Vision فعلی فقط تصویر را تحلیل می‌کنند و تصویر نمی‌سازند؛ در این وضعیت هیچ تصویری تولید یا به سرویس ابری ارسال نمی‌شود."
    }
}

class OfflineImageGenerationCoordinator(
    private val profiler: DeviceCapabilityProfiler,
    private val runtime: LocalModelRuntime,
    private val modelFilesRoot: File,
    private val modelProvider: InstalledImageGenerationModelProvider,
    private val engineFactory: OfflineImageGenerationEngineFactory?,
    private val outputStore: SecureGeneratedImageStore
) {
    suspend fun checkAvailability(): OfflineImageGenerationAvailability {
        return try {
            val model = modelProvider.findInstalledModel()
                ?: return OfflineImageGenerationAvailability.noPinnedModel()
            inspect(model)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            LocalAiSafeLogger.error(
                component = "OfflineImageGeneration",
                event = "availability_check_failed",
                throwable = error
            )
            OfflineImageGenerationAvailability.unavailable(
                reason = ImageGenerationUnavailableReason.CHECK_FAILED,
                messageFa = "بررسی ایمنی تولید تصویر محلی ناموفق بود؛ تولید تصویر انجام نمی‌شود. ${error.message.orEmpty()}"
            )
        }
    }

    suspend fun generate(prompt: String): Result<StoredGeneratedImage> {
        val normalizedPrompt = prompt.trim()
        if (normalizedPrompt.isEmpty()) {
            return Result.failure(IllegalArgumentException("برای تولید تصویر، توضیح متنی لازم است."))
        }

        val model = try {
            modelProvider.findInstalledModel()
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            return Result.failure(error)
        } ?: return Result.failure(
            IllegalStateException(OfflineImageGenerationAvailability.NO_PINNED_MODEL_MESSAGE_FA)
        )

        val initialAvailability = try {
            inspect(model)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            return Result.failure(error)
        }
        if (!initialAvailability.isAvailable) {
            return Result.failure(IllegalStateException(initialAvailability.messageFa))
        }

        val factory = engineFactory
            ?: return Result.failure(
                IllegalStateException(
                    "موتور تولید تصویر آفلاین برای این Artifact در برنامه موجود نیست؛ هیچ تصویری تولید نشد."
                )
            )

        return try {
            val storedImage = runtime.withExclusiveExternalEngine(
                reason = "offline_image_generation"
            ) {
                val currentModel = modelProvider.findInstalledModel()
                    ?: throw IllegalStateException(OfflineImageGenerationAvailability.NO_PINNED_MODEL_MESSAGE_FA)
                if (!sameInstalledArtifact(model, currentModel)) {
                    throw IllegalStateException("Artifact مدل تصویر هنگام آماده‌سازی تغییر کرد؛ تولید متوقف شد.")
                }

                val lockedAvailability = inspect(currentModel)
                if (!lockedAvailability.isAvailable) {
                    throw IllegalStateException(lockedAvailability.messageFa)
                }
                check(runtime.isFullyUnloaded) {
                    "تخلیه کامل مدل متنی/Vision تأیید نشد؛ تولید تصویر آغاز نشد."
                }

                val engine = withContext(Dispatchers.IO) {
                    factory.create(currentModel.modelFile)
                }
                try {
                    val output = withContext(Dispatchers.Default) {
                        engine.generate(normalizedPrompt)
                    }
                    validateGeneratedImage(output)
                    val postGenerationReport = profiler.profileDevice()
                    val requiredBytes = output.bytes.size.toLong() + OUTPUT_STORAGE_OVERHEAD_BYTES
                    if (postGenerationReport.hardware.freeInternalStorageBytes < requiredBytes) {
                        throw IllegalStateException(
                            "فضای داخلی آزاد برای ذخیره امن خروجی تصویر کافی نیست؛ خروجی ذخیره نشد."
                        )
                    }
                    withContext(Dispatchers.IO) {
                        outputStore.store(output)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        engine.close()
                    }
                }
            }
            Result.success(storedImage)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            LocalAiSafeLogger.error(
                component = "OfflineImageGeneration",
                event = "image_generation_failed",
                throwable = error,
                metadata = mapOf("modelId" to model.pin.modelId)
            )
            Result.failure(error)
        }
    }

    private suspend fun inspect(
        model: InstalledImageGenerationModel
    ): OfflineImageGenerationAvailability {
        val pin = model.pin
        val pinProblem = pinValidationMessage(pin)
        if (pinProblem != null) {
            val reason = if (!pin.licenseVerifiedOpen || pin.licenseIdentifier.isNullOrBlank()) {
                ImageGenerationUnavailableReason.LICENSE_NOT_APPROVED
            } else {
                ImageGenerationUnavailableReason.INVALID_ARTIFACT_PIN
            }
            return OfflineImageGenerationAvailability.unavailable(reason, pinProblem)
        }

        val factory = engineFactory
            ?: return OfflineImageGenerationAvailability.unavailable(
                ImageGenerationUnavailableReason.ENGINE_NOT_AVAILABLE,
                "وابستگی/موتور سازگار برای تولید تصویر آفلاین در این نسخه تأیید نشده است؛ تولید تصویر غیرفعال است."
            )
        if (factory.engineId != pin.engineId || factory.engineVersion != pin.engineVersion) {
            return OfflineImageGenerationAvailability.unavailable(
                ImageGenerationUnavailableReason.ENGINE_NOT_AVAILABLE,
                "نسخهٔ موتور تصویر با Artifact پین‌شده سازگار نیست؛ تولید تصویر انجام نمی‌شود."
            )
        }

        val file = model.modelFile
        if (!isInsideModelRoot(file)) {
            return invalidModelFile("فایل مدل تصویر خارج از فضای خصوصی مدل‌های برنامه قرار دارد.")
        }
        if (!file.exists() || !file.isFile || file.length() != pin.fileSizeBytes) {
            return invalidModelFile("فایل مدل تصویر نصب‌شده ناقص یا در دسترس نیست.")
        }

        val hardware = profiler.profileDevice().hardware
        if (hardware.androidSdkInt < maxOf(APP_MIN_SDK, pin.minimumAndroidSdk) ||
            !hardware.isArm64 ||
            hardware.supportedAbis.none { it in pin.supportedAbis }
        ) {
            return OfflineImageGenerationAvailability.unavailable(
                ImageGenerationUnavailableReason.DEVICE_NOT_SUPPORTED,
                "این مدل تصویر با Android 24+ و ABI سازگار دستگاه تأیید نشده است؛ تولید تصویر آغاز نشد."
            )
        }
        if (hardware.totalRamBytes < pin.minimumTotalRamBytes ||
            hardware.availableRamBytes < pin.minimumAvailableRamBytes ||
            hardware.isSystemLowMemory ||
            hardware.memoryPressure == MemoryPressureLevel.HIGH ||
            hardware.memoryPressure == MemoryPressureLevel.CRITICAL
        ) {
            return OfflineImageGenerationAvailability.unavailable(
                ImageGenerationUnavailableReason.INSUFFICIENT_RAM,
                "رم آزاد یا حافظهٔ کل برای اجرای ایمن مدل تصویر کافی نیست؛ برنامه‌های دیگر را ببندید و دوباره بررسی کنید."
            )
        }
        if (hardware.freeInternalStorageBytes < pin.minimumFreeStorageBytes) {
            return OfflineImageGenerationAvailability.unavailable(
                ImageGenerationUnavailableReason.INSUFFICIENT_STORAGE,
                "فضای داخلی آزاد برای اجرای مدل و نگهداری امن خروجی تصویر کافی نیست."
            )
        }

        val actualSha256 = withContext(Dispatchers.IO) { sha256Hex(file) }
        if (!actualSha256.equals(pin.sha256Hex, ignoreCase = true)) {
            return invalidModelFile("هش فایل مدل تصویر با Pin تأییدشده مطابقت ندارد؛ تولید تصویر مسدود شد.")
        }
        return OfflineImageGenerationAvailability.ready(pin.modelId)
    }

    private fun pinValidationMessage(pin: ImageGenerationModelPin): String? {
        if (pin.sha256Hex.isNullOrBlank() ||
            !ImageGenerationSha256Regex.matches(pin.sha256Hex) ||
            pin.fileSizeBytes <= 0L
        ) {
            return "Artifact مدل تصویر بدون اندازه و هش SHA-256 معتبر پذیرفته نمی‌شود."
        }
        if (pin.licenseIdentifier.isNullOrBlank() || !pin.licenseVerifiedOpen) {
            return "مجوز باز Artifact مدل تصویر تأیید نشده است؛ مدل پذیرفته نمی‌شود."
        }
        if (pin.modelId.isBlank() ||
            pin.minimumTotalRamBytes <= 0L ||
            pin.minimumAvailableRamBytes <= 0L ||
            pin.minimumFreeStorageBytes <= 0L ||
            pin.minimumAndroidSdk < APP_MIN_SDK ||
            "arm64-v8a" !in pin.supportedAbis
        ) {
            return "مشخصات سازگاری و منابع Artifact مدل تصویر کامل یا تأییدشده نیست."
        }
        if (pin.compatibleLiteRtLmVersion != DeviceHardwareSnapshot.RUNTIME_VERSION ||
            pin.engineId.isBlank() ||
            pin.engineVersion.isBlank()
        ) {
            return "سازگاری موتور تصویر با LiteRT-LM 0.20.0 تأیید نشده است."
        }
        return null
    }

    private fun isInsideModelRoot(file: File): Boolean {
        val root = modelFilesRoot.canonicalFile
        val candidate = file.canonicalFile
        val rootPrefix = root.path.trimEnd(File.separatorChar) + File.separator
        return candidate.path.startsWith(rootPrefix)
    }

    private fun sameInstalledArtifact(
        first: InstalledImageGenerationModel,
        second: InstalledImageGenerationModel
    ): Boolean = first.pin == second.pin &&
        first.modelFile.canonicalFile == second.modelFile.canonicalFile

    private fun invalidModelFile(messageFa: String) =
        OfflineImageGenerationAvailability.unavailable(
            ImageGenerationUnavailableReason.MODEL_FILE_INVALID,
            messageFa
        )

    private suspend fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun validateGeneratedImage(output: GeneratedImageOutput) {
        val bytes = output.bytes
        val isPng = output.mimeType == PNG_MIME_TYPE &&
            bytes.size >= PNG_SIGNATURE.size &&
            bytes.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)
        val isJpeg = output.mimeType == JPEG_MIME_TYPE &&
            bytes.size >= JPEG_SIGNATURE.size &&
            bytes.copyOfRange(0, JPEG_SIGNATURE.size).contentEquals(JPEG_SIGNATURE)
        if (!isPng && !isJpeg) {
            throw IllegalStateException("موتور محلی خروجی تصویر معتبر PNG/JPEG نداد؛ فایل ذخیره نشد.")
        }
    }

    private companion object {
        const val APP_MIN_SDK = 24
        const val HASH_BUFFER_BYTES = 64 * 1024
        const val OUTPUT_STORAGE_OVERHEAD_BYTES = 1024L * 1024L
        const val PNG_MIME_TYPE = "image/png"
        const val JPEG_MIME_TYPE = "image/jpeg"
        val ImageGenerationSha256Regex = Regex("^[0-9a-fA-F]{64}$")
        val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    }
}
