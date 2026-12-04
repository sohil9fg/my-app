package com.hadafmand.app.core.localai.model

import android.content.Context
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.security.EncryptedStoreHealth
import com.hadafmand.app.core.localai.security.LocalAiAtomicFileIo
import com.hadafmand.app.core.localai.security.LocalAiCryptoErrorCode
import com.hadafmand.app.core.localai.security.LocalAiCryptoException
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class ModelInstallSource {
    HTTPS_CATALOG,
    SAF_IMPORT
}

data class InstalledModelRecord(
    val modelId: String,
    val displayNameFa: String,
    val version: String,
    val fileName: String,
    val relativeFilePath: String,
    val fileSizeBytes: Long,
    val sha256Hex: String,
    val supportsVision: Boolean,
    val source: ModelInstallSource,
    val installedAtUtcMillis: Long
)

data class ModelDeletionResult(
    val modelId: String,
    val filePhysicallyDeleted: Boolean,
    val freedBytes: Long,
    val messageFa: String
)

data class ResumablePartialDownload(
    val spec: ModelSpec,
    val partFile: File,
    val bytesDownloaded: Long
)

/**
 * Manages app-private storage for `.litertlm` model binaries and the encrypted installed-models registry.
 * Never places large model files in Room, DataStore, or APK assets.
 */
class ModelStorageManager(
    rootDir: File,
    private val cryptoProvider: LocalAiCryptoProvider
) {
    constructor(context: Context, cryptoProvider: LocalAiCryptoProvider) : this(
        rootDir = File(context.applicationContext.filesDir, "local_ai"),
        cryptoProvider = cryptoProvider
    )

    val modelsDir: File = File(rootDir, "models").apply { mkdirs() }
    val stagingDir: File = File(rootDir, "staging").apply { mkdirs() }
    val registryFile: File = File(rootDir, "installed_models_v1.enc")

    private val mutex = Mutex()
    private val _installedModels = MutableStateFlow<List<InstalledModelRecord>>(emptyList())
    val installedModelsFlow: StateFlow<List<InstalledModelRecord>> = _installedModels.asStateFlow()

    private val _storeHealth = MutableStateFlow<EncryptedStoreHealth>(EncryptedStoreHealth.Healthy)
    val storeHealthFlow: StateFlow<EncryptedStoreHealth> = _storeHealth.asStateFlow()

    suspend fun refreshRegistry(): List<InstalledModelRecord> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val loaded = try {
                readRegistryOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                return@withContext _installedModels.value
            }
            _storeHealth.value = EncryptedStoreHealth.Healthy
            val verified = loaded.filter { record ->
                val f = resolveModelFile(record)
                f != null && f.exists() && f.isFile && f.length() == record.fileSizeBytes
            }
            if (verified.size != loaded.size) {
                writeRegistryLocked(verified)
            }
            _installedModels.value = verified
            verified
        }
    }

    suspend fun getInstalledModel(modelId: String): InstalledModelRecord? {
        val current = _installedModels.value
        val existing = current.firstOrNull { it.modelId == modelId }
        if (existing != null) {
            val f = resolveModelFile(existing)
            if (f != null && f.exists() && f.length() == existing.fileSizeBytes) return existing
        }
        return refreshRegistry().firstOrNull { it.modelId == modelId }
    }

    fun resolveModelFile(record: InstalledModelRecord): File? {
        return resolveSafePathInside(modelsDir, record.relativeFilePath)
    }

    fun targetModelFile(modelId: String, fileName: String): File {
        val safeId = sanitizeSegment(modelId)
        val safeName = sanitizeSegment(fileName)
        val modelSubDir = File(modelsDir, safeId).apply { mkdirs() }
        val candidate = File(modelSubDir, safeName)
        require(candidate.canonicalPath.startsWith(modelsDir.canonicalPath + File.separator)) {
            "Rejected unsafe model target path"
        }
        return candidate
    }

    fun stagingPartFile(modelId: String): File {
        val safeId = sanitizeSegment(modelId)
        if (!stagingDir.exists()) stagingDir.mkdirs()
        return File(stagingDir, "$safeId.litertlm.part")
    }

    /**
     * Removes a corrupted staging artifact so retries never deadlock on bad bytes.
     * Falls back to quarantining under a `.corrupt_*.tmp` name if deletion is blocked by OS.
     */
    fun discardCorruptedStagingFile(stagedFile: File, modelId: String, reasonCode: String): Boolean {
        if (!stagedFile.exists()) return true
        val bytes = stagedFile.length()
        val deleted = LocalAiAtomicFileIo.deleteAndVerify(stagedFile)
        val cleared = if (deleted) {
            true
        } else {
            val quarantineFile = File(
                stagingDir,
                "${stagedFile.name}.corrupt_${System.currentTimeMillis()}.tmp"
            )
            stagedFile.renameTo(quarantineFile) && !stagedFile.exists()
        }
        LocalAiSafeLogger.warn(
            component = "ModelStorageManager",
            event = "corrupted_staging_discarded",
            metadata = mapOf(
                "modelId" to modelId,
                "reasonCode" to reasonCode,
                "bytes" to bytes,
                "deleted" to deleted,
                "cleared" to cleared
            )
        )
        return cleared
    }

    suspend fun registerInstalledModel(record: InstalledModelRecord) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val existing = try {
                readRegistryOrThrowLocked().filterNot { it.modelId == record.modelId }
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                // NEVER silently overwrite an unreadable encrypted registry file.
                throw e
            }
            val updated = existing + record
            writeRegistryLocked(updated)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _installedModels.value = updated
            LocalAiSafeLogger.info(
                component = "ModelStorageManager",
                event = "model_registered",
                metadata = mapOf(
                    "modelId" to record.modelId,
                    "bytes" to record.fileSizeBytes,
                    "vision" to record.supportsVision,
                    "source" to record.source.name
                )
            )
        }
    }

    suspend fun deleteModel(modelId: String): ModelDeletionResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val records = try {
                readRegistryOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                return@withContext ModelDeletionResult(
                    modelId = modelId,
                    filePhysicallyDeleted = false,
                    freedBytes = 0L,
                    messageFa = e.message ?: "فهرست رمزنگاری‌شده مدل‌ها قابل خواندن نیست."
                )
            }
            val target = records.firstOrNull { it.modelId == modelId }
            val safeDir = File(modelsDir, sanitizeSegment(modelId))
            var freedBytes = 0L
            var physicallyDeleted = true

            if (target != null) {
                val file = resolveModelFile(target)
                if (file != null && file.exists()) {
                    freedBytes += file.length()
                    physicallyDeleted = LocalAiAtomicFileIo.deleteAndVerify(file)
                }
            }
            if (safeDir.exists() && safeDir.isDirectory) {
                safeDir.listFiles()?.forEach { child ->
                    if (child.isFile) {
                        freedBytes += child.length()
                        if (!LocalAiAtomicFileIo.deleteAndVerify(child)) {
                            physicallyDeleted = false
                        }
                    }
                }
                safeDir.delete()
            }
            val partFile = stagingPartFile(modelId)
            if (partFile.exists()) {
                freedBytes += partFile.length()
                LocalAiAtomicFileIo.deleteAndVerify(partFile)
            }

            if (physicallyDeleted) {
                val remaining = records.filterNot { it.modelId == modelId }
                writeRegistryLocked(remaining)
                _storeHealth.value = EncryptedStoreHealth.Healthy
                _installedModels.value = remaining
            }

            LocalAiSafeLogger.info(
                component = "ModelStorageManager",
                event = "model_deleted",
                metadata = mapOf(
                    "modelId" to modelId,
                    "deleted" to physicallyDeleted,
                    "freedBytes" to freedBytes
                )
            )

            ModelDeletionResult(
                modelId = modelId,
                filePhysicallyDeleted = physicallyDeleted,
                freedBytes = freedBytes,
                messageFa = if (physicallyDeleted) {
                    "مدل با موفقیت حذف شد و فضای ذخیره‌سازی آزاد گردید."
                } else {
                    "حذف فیزیکی فایل مدل کامل نشد؛ لطفاً دوباره تلاش کنید."
                }
            )
        }
    }

    /**
     * Sweeps truly orphaned staging files (`.tmp`, `.incoming`, empty/oversized/unknown `.part`,
     * or `.part` belonging to an already-installed model) while strictly PRESERVING active
     * downloads and valid resumable partial downloads across navigation and app restarts.
     */
    suspend fun sweepOrphanStagingFiles(
        activeDownloadModelIds: Set<String> = emptySet(),
        installedModelIds: Set<String> = _installedModels.value.map { it.modelId }.toSet(),
        knownCatalogSpecs: List<ModelSpec> = ModelCatalog.allModels
    ): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val activeSafeIds = activeDownloadModelIds.map { sanitizeSegment(it) }.toSet()
            val installedSafeIds = installedModelIds.map { sanitizeSegment(it) }.toSet()
            val specsBySafeId = knownCatalogSpecs.associateBy { sanitizeSegment(it.id) }
            var count = 0
            stagingDir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                val isTmpIncoming = file.name.endsWith(".tmp") || file.name.endsWith(".incoming")
                if (isTmpIncoming) {
                    if (LocalAiAtomicFileIo.deleteAndVerify(file)) count++
                    return@forEach
                }
                if (file.name.endsWith(".litertlm.part")) {
                    val safeId = file.name.removeSuffix(".litertlm.part")
                    if (safeId in activeSafeIds) {
                        return@forEach
                    }
                    val length = file.length()
                    val matchedSpec = specsBySafeId[safeId]
                    val isAlreadyInstalled = safeId in installedSafeIds
                    val isEmpty = length <= 0L
                    val isOversized = matchedSpec != null &&
                        matchedSpec.fileSizeBytes > 0L &&
                        length > matchedSpec.fileSizeBytes
                    val isUnknownOrphan = knownCatalogSpecs.isNotEmpty() && matchedSpec == null
                    if (isAlreadyInstalled || isEmpty || isOversized || isUnknownOrphan) {
                        if (LocalAiAtomicFileIo.deleteAndVerify(file)) count++
                    }
                } else if (file.name.endsWith(".part")) {
                    val isActive = activeSafeIds.any { file.name.startsWith(it) }
                    if (!isActive && LocalAiAtomicFileIo.deleteAndVerify(file)) count++
                }
            }
            count
        }
    }

    /**
     * Discovers valid partial downloads left on disk after pause or process termination
     * so the download controller can restore resumable state automatically.
     */
    suspend fun discoverResumablePartials(
        catalogSpecs: List<ModelSpec> = ModelCatalog.allModels,
        installedModelIds: Set<String> = _installedModels.value.map { it.modelId }.toSet(),
        activeDownloadModelIds: Set<String> = emptySet()
    ): List<ResumablePartialDownload> = mutex.withLock {
        withContext(Dispatchers.IO) {
            buildList {
                catalogSpecs.forEach { spec ->
                    if (spec.id in installedModelIds || spec.id in activeDownloadModelIds) return@forEach
                    val partFile = stagingPartFile(spec.id)
                    if (!partFile.exists() || !partFile.isFile) return@forEach
                    val length = partFile.length()
                    if (length in 1L..spec.fileSizeBytes) {
                        add(
                            ResumablePartialDownload(
                                spec = spec,
                                partFile = partFile,
                                bytesDownloaded = length
                            )
                        )
                    }
                }
            }
        }
    }

    fun relativePathFor(file: File): String {
        val base = modelsDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
        val canonical = file.canonicalPath
        require(canonical.startsWith(base)) { "File must reside inside models directory" }
        return canonical.removePrefix(base).replace(File.separatorChar, '/')
    }

    fun migrationTargets(): List<Pair<File, ByteArray>> = listOf(registryFile to REGISTRY_AAD)

    private fun resolveSafePathInside(baseDir: File, relativePath: String): File? {
        if (relativePath.isBlank() || relativePath.contains("..") || relativePath.startsWith("/") || relativePath.contains('\\')) {
            return null
        }
        val candidate = File(baseDir, relativePath)
        val baseCanonical = baseDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
        return if (candidate.canonicalPath.startsWith(baseCanonical)) candidate else null
    }

    private fun readRegistryOrThrowLocked(): List<InstalledModelRecord> {
        val plain = LocalAiAtomicFileIo.readEncryptedOrNull(
            targetFile = registryFile,
            associatedData = REGISTRY_AAD,
            cryptoProvider = cryptoProvider
        ) ?: return emptyList()

        return try {
            val root = JSONObject(String(plain, Charsets.UTF_8))
            val arr = root.optJSONArray("models") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        InstalledModelRecord(
                            modelId = obj.getString("modelId"),
                            displayNameFa = obj.getString("displayNameFa"),
                            version = obj.getString("version"),
                            fileName = obj.getString("fileName"),
                            relativeFilePath = obj.getString("relativeFilePath"),
                            fileSizeBytes = obj.getLong("fileSizeBytes"),
                            sha256Hex = obj.getString("sha256Hex"),
                            supportsVision = obj.optBoolean("supportsVision", false),
                            source = runCatching {
                                ModelInstallSource.valueOf(obj.optString("source", ModelInstallSource.HTTPS_CATALOG.name))
                            }.getOrDefault(ModelInstallSource.HTTPS_CATALOG),
                            installedAtUtcMillis = obj.getLong("installedAtUtcMillis")
                        )
                    )
                }
            }
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ModelStorageManager", "registry_json_corrupted", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                message = "ساختار فهرست مدل‌های نصب‌شده آسیب دیده است و برای جلوگیری از بازنویسی، دست‌نخورده حفظ شد.",
                cause = e
            )
        }
    }

    private fun writeRegistryLocked(records: List<InstalledModelRecord>) {
        val arr = JSONArray()
        records.forEach { rec ->
            arr.put(
                JSONObject().apply {
                    put("modelId", rec.modelId)
                    put("displayNameFa", rec.displayNameFa)
                    put("version", rec.version)
                    put("fileName", rec.fileName)
                    put("relativeFilePath", rec.relativeFilePath)
                    put("fileSizeBytes", rec.fileSizeBytes)
                    put("sha256Hex", rec.sha256Hex)
                    put("supportsVision", rec.supportsVision)
                    put("source", rec.source.name)
                    put("installedAtUtcMillis", rec.installedAtUtcMillis)
                }
            )
        }
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("models", arr)
        }.toString().toByteArray(Charsets.UTF_8)

        LocalAiAtomicFileIo.writeEncryptedAtomically(
            targetFile = registryFile,
            plaintext = payload,
            associatedData = REGISTRY_AAD,
            cryptoProvider = cryptoProvider
        )
    }

    private fun recordCryptoError(error: LocalAiCryptoException) {
        LocalAiSafeLogger.error("ModelStorageManager", "registry_crypto_error", error)
        _storeHealth.value = when (error.code) {
            LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE ->
                EncryptedStoreHealth.KeystoreUnavailable(error.message ?: "AndroidKeyStore در دسترس نیست.")
            else ->
                EncryptedStoreHealth.UnrecoverableData(error.message ?: "فهرست رمزنگاری‌شده مدل‌ها قابل بازیابی نیست.")
        }
    }

    private fun sanitizeSegment(input: String): String {
        val cleaned = input.replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(cleaned.isNotBlank() && !cleaned.contains("..") && cleaned != ".") {
            "Unsafe path segment"
        }
        return cleaned.take(120)
    }

    companion object {
        val REGISTRY_AAD: ByteArray = "hadafmand_local_ai_model_registry_v1".toByteArray(Charsets.UTF_8)
    }
}
