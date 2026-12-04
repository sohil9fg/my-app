package com.hadafmand.app.core.localai.model

import android.content.Context
import android.net.Uri
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.security.LocalAiAtomicFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

sealed class ModelInstallResult {
    data class Success(val record: InstalledModelRecord) : ModelInstallResult()
    data class Failure(val code: String, val messageFa: String) : ModelInstallResult()
}

/**
 * Atomic installer for downloaded `.litertlm` files and SAF-imported local models.
 * Preserves the previous working model file if validation or installation fails at any step.
 */
class ModelInstaller(
    private val storageManager: ModelStorageManager,
    private val validator: ModelValidator,
    private val clockUtcMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val installMutex = Mutex()

    suspend fun installDownloadedArtifact(
        spec: ModelSpec,
        stagedPartFile: File
    ): ModelInstallResult = installMutex.withLock {
        withContext(Dispatchers.IO) {
            val validation = validator.validateArtifact(
                file = stagedPartFile,
                expectedSizeBytes = spec.fileSizeBytes,
                expectedSha256Hex = spec.sha256
            )
            when (validation) {
                is ModelValidationResult.Invalid -> {
                    storageManager.discardCorruptedStagingFile(stagedPartFile, spec.id, validation.code)
                    LocalAiSafeLogger.warn(
                        component = "ModelInstaller",
                        event = "download_validation_failed",
                        metadata = mapOf("modelId" to spec.id, "code" to validation.code)
                    )
                    ModelInstallResult.Failure(validation.code, validation.reasonFa)
                }
                is ModelValidationResult.Valid -> {
                    promoteAtomically(
                        spec = spec,
                        sourceFile = stagedPartFile,
                        validation = validation,
                        sourceType = ModelInstallSource.HTTPS_CATALOG
                    )
                }
            }
        }
    }

    /**
     * Imports a user-selected local `.litertlm` file via SAF stream.
     * Validates binary format, size bounds, and SHA-256 (matching catalog if known) before atomic activation.
     */
    suspend fun importFromStream(
        inputStream: InputStream,
        targetSpec: ModelSpec?,
        displayFileName: String
    ): ModelInstallResult = installMutex.withLock {
        withContext(Dispatchers.IO) {
            val stagedFile = File(storageManager.stagingDir, "saf_import_${clockUtcMillis()}.incoming")
            try {
                FileOutputStream(stagedFile).use { fos ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = inputStream.read(buffer)
                        if (read <= 0) break
                        copied += read
                        if (copied > ModelValidator.DEFAULT_MAX_MODEL_BYTES) {
                            throw IllegalArgumentException("حجم فایل انتخاب‌شده از سقف مجاز بیشتر است.")
                        }
                        fos.write(buffer, 0, read)
                    }
                    fos.flush()
                    fos.fd.sync()
                }

                val expectedSha = targetSpec?.sha256
                val expectedSize = if (targetSpec != null && targetSpec.artifactPinStatus == ArtifactPinStatus.VERIFIED_PINNED) {
                    targetSpec.fileSizeBytes
                } else {
                    null
                }

                val validation = validator.validateArtifact(
                    file = stagedFile,
                    expectedSizeBytes = expectedSize,
                    expectedSha256Hex = expectedSha
                )

                when (validation) {
                    is ModelValidationResult.Invalid -> {
                        LocalAiAtomicFileIo.deleteAndVerify(stagedFile)
                        ModelInstallResult.Failure(validation.code, validation.reasonFa)
                    }
                    is ModelValidationResult.Valid -> {
                        val matchedCatalog = when {
                            targetSpec != null -> {
                                val shaVerified = !targetSpec.sha256.isNullOrBlank() &&
                                    targetSpec.sha256.equals(validation.sha256Hex, ignoreCase = true)
                                if (targetSpec.supportsVision && !shaVerified) {
                                    LocalAiAtomicFileIo.deleteAndVerify(stagedFile)
                                    return@withContext ModelInstallResult.Failure(
                                        code = "UNVERIFIED_VISION_MODEL",
                                        messageFa = "فعال‌سازی قابلیت تحلیل تصویر (Vision) بدون تطابق دقیق هش SHA-256 مدل معتبر مجاز نیست."
                                    )
                                }
                                if (shaVerified) {
                                    targetSpec
                                } else {
                                    // Unpinned text-only target (e.g., PENDING_EXACT_ARTIFACT_PIN):
                                    // never grant vision capability without verified SHA-256 identity.
                                    targetSpec.copy(
                                        supportsVision = false,
                                        supportedTasks = targetSpec.supportedTasks - ModelTask.VISION_IMAGE_ANALYSIS,
                                        verifiedInputFormats = setOf("text/plain")
                                    )
                                }
                            }
                            else -> {
                                // Strict P1-1 security gate: NEVER trust filename for catalog identity or vision.
                                // Match catalog ONLY by verified cryptographic SHA-256.
                                ModelCatalog.findBySha256(validation.sha256Hex)
                            }
                        }

                        val resolvedSpec = matchedCatalog ?: ModelSpec(
                            id = "custom-${validation.sha256Hex.take(12)}",
                            displayName = "Imported LiteRT-LM Model",
                            displayNameFa = "مدل محلی واردشده (فقط متنی)",
                            version = "saf-${validation.sha256Hex.take(8)}",
                            repository = "local-saf-import",
                            immutableRevision = validation.sha256Hex.take(12),
                            fileName = displayFileName.ifBlank { "imported_model.litertlm" },
                            downloadUrl = null,
                            fileSizeBytes = validation.fileSizeBytes,
                            sha256 = validation.sha256Hex,
                            license = "User-Provided Local Artifact",
                            licenseUrl = "",
                            supportedTasks = setOf(ModelTask.TEXT_CHAT, ModelTask.DOCUMENT_QA),
                            supportsVision = false, // Never assume vision for unverified custom SAF artifacts
                            requiredRuntimeVersion = "0.18.0",
                            minTotalRamBytes = 2_600L * 1024L * 1024L,
                            minAvailableRamBytes = 1_100L * 1024L * 1024L,
                            minFreeStorageBytes = validation.fileSizeBytes + (256L * 1024L * 1024L),
                            contextLengthTokens = 4096,
                            verifiedInputFormats = setOf("text/plain"),
                            requiredTier = com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier.BASIC,
                            limitationsFa = listOf(
                                "مدل به‌صورت دستی از طریق SAF وارد شده است؛ قابلیت تحلیل تصویر برای مدل‌های غیرتأییدشده غیرفعال می‌ماند."
                            ),
                            artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
                        )

                        promoteAtomically(
                            spec = resolvedSpec,
                            sourceFile = stagedFile,
                            validation = validation,
                            sourceType = ModelInstallSource.SAF_IMPORT
                        )
                    }
                }
            } catch (e: Exception) {
                LocalAiAtomicFileIo.deleteAndVerify(stagedFile)
                LocalAiSafeLogger.error("ModelInstaller", "saf_import_failed", e)
                ModelInstallResult.Failure(
                    code = "IMPORT_IO_ERROR",
                    messageFa = e.message ?: "خطا در خواندن فایل مدل از حافظه دستگاه."
                )
            }
        }
    }

    suspend fun importFromSafUri(
        context: Context,
        uri: Uri,
        targetSpec: ModelSpec? = null,
        displayFileName: String = "model.litertlm"
    ): ModelInstallResult {
        val stream = context.contentResolver.openInputStream(uri)
            ?: return ModelInstallResult.Failure("URI_UNREADABLE", "امکان باز کردن فایل انتخاب‌شده وجود ندارد.")
        return stream.use { input ->
            importFromStream(
                inputStream = input,
                targetSpec = targetSpec,
                displayFileName = displayFileName
            )
        }
    }

    private suspend fun promoteAtomically(
        spec: ModelSpec,
        sourceFile: File,
        validation: ModelValidationResult.Valid,
        sourceType: ModelInstallSource
    ): ModelInstallResult {
        val activeFile = storageManager.targetModelFile(spec.id, spec.fileName)
        val backupFile = File(activeFile.parentFile, "${activeFile.name}.prev_backup")
        var movedPreviousToBackup = false

        try {
            if (backupFile.exists()) LocalAiAtomicFileIo.deleteAndVerify(backupFile)
            if (activeFile.exists()) {
                check(activeFile.renameTo(backupFile)) { "Could not preserve previous working model" }
                movedPreviousToBackup = true
            }

            if (!sourceFile.renameTo(activeFile)) {
                sourceFile.copyTo(activeFile, overwrite = true)
                FileOutputStream(activeFile, true).use { it.fd.sync() }
                LocalAiAtomicFileIo.deleteAndVerify(sourceFile)
            }

            val record = InstalledModelRecord(
                modelId = spec.id,
                displayNameFa = spec.displayNameFa,
                version = spec.version,
                fileName = activeFile.name,
                relativeFilePath = storageManager.relativePathFor(activeFile),
                fileSizeBytes = validation.fileSizeBytes,
                sha256Hex = validation.sha256Hex,
                supportsVision = spec.supportsVision,
                source = sourceType,
                installedAtUtcMillis = clockUtcMillis()
            )
            storageManager.registerInstalledModel(record)

            if (movedPreviousToBackup && backupFile.exists()) {
                LocalAiAtomicFileIo.deleteAndVerify(backupFile)
            }
            return ModelInstallResult.Success(record)
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ModelInstaller", "atomic_install_failed_rolling_back", e, mapOf("modelId" to spec.id))
            // Rollback: preserve the previous healthy model
            if (activeFile.exists()) LocalAiAtomicFileIo.deleteAndVerify(activeFile)
            if (movedPreviousToBackup && backupFile.exists()) {
                backupFile.renameTo(activeFile)
            }
            return ModelInstallResult.Failure(
                code = "ATOMIC_INSTALL_FAILED",
                messageFa = "نصب اتمیک مدل ناموفق بود؛ در صورت وجود مدل سالم قبلی، بدون تغییر حفظ شد."
            )
        }
    }
}
