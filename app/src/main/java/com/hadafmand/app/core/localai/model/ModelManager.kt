package com.hadafmand.app.core.localai.model

import android.content.Context
import android.net.Uri
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.preferences.LocalAiPreferences
import com.hadafmand.app.core.localai.preferences.LocalAiPreferencesRepository
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

data class LocalAiModelState(
    val capabilityReport: DeviceCapabilityReport,
    val preferences: LocalAiPreferences,
    val selectionDecision: ModelSelectionDecision,
    val installedModels: List<InstalledModelRecord>,
    val activeInstalledModel: InstalledModelRecord?,
    val downloadProgressByModelId: Map<String, ModelDownloadProgress>
) {
    val activeModelSupportsVision: Boolean
        get() = activeInstalledModel?.supportsVision == true

    val activeModelReady: Boolean
        get() = activeInstalledModel != null
}

/**
 * Coordinates device profiling, catalog compatibility evaluation, app-scoped user-consent HTTPS
 * downloads (surviving screen navigation and recoverable after process restart), SAF imports,
 * verified deletion, and active model resolution.
 */
class ModelManager(
    private val profiler: DeviceCapabilityProfiler,
    private val selector: ModelSelector,
    private val storageManager: ModelStorageManager,
    private val downloader: ModelDownloader,
    private val installer: ModelInstaller,
    private val preferencesRepository: LocalAiPreferencesRepository,
    private val onBeforeUnloadModel: suspend (String) -> Unit = {},
    private val downloadScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val catalogSpecsProvider: () -> List<ModelSpec> = { ModelCatalog.allModels }
) {
    val installedModelsFlow: StateFlow<List<InstalledModelRecord>> = storageManager.installedModelsFlow
    val downloadProgressFlow: StateFlow<Map<String, ModelDownloadProgress>> = downloader.progressFlow

    private val activeDownloadTasks = ConcurrentHashMap<String, Deferred<ModelInstallResult>>()
    private val directActiveDownloadIds = ConcurrentHashMap.newKeySet<String>()

    fun activeDownloadModelIds(): Set<String> {
        val fromTasks = activeDownloadTasks.entries
            .filter { it.value.isActive }
            .map { it.key }
        return (fromTasks + directActiveDownloadIds).toSet()
    }

    fun observeModelState(): Flow<LocalAiModelState> {
        return combine(
            preferencesRepository.preferencesFlow,
            storageManager.installedModelsFlow,
            downloader.progressFlow
        ) { prefs, installed, downloads ->
            val report = profiler.profileDevice()
            val installedIds = installed.map { it.modelId }.toSet()
            val decision = selector.selectModel(
                report = report,
                mode = prefs.selectionMode,
                manualModelId = prefs.manualModelId,
                installedModelIds = installedIds
            )
            val activeRecord = resolveActiveInstalledRecord(prefs, installed, decision)
            LocalAiModelState(
                capabilityReport = report,
                preferences = prefs,
                selectionDecision = decision,
                installedModels = installed,
                activeInstalledModel = activeRecord,
                downloadProgressByModelId = downloads
            )
        }
    }

    suspend fun initialize(): List<InstalledModelRecord> {
        val installed = storageManager.refreshRegistry()
        val installedIds = installed.map { it.modelId }.toSet()
        val activeIds = activeDownloadModelIds()
        val catalogSpecs = catalogSpecsProvider()

        storageManager.sweepOrphanStagingFiles(
            activeDownloadModelIds = activeIds,
            installedModelIds = installedIds,
            knownCatalogSpecs = catalogSpecs
        )

        // Restore valid resumable partial downloads after navigation or process termination
        val partials = storageManager.discoverResumablePartials(
            catalogSpecs = catalogSpecs,
            installedModelIds = installedIds,
            activeDownloadModelIds = activeIds
        )
        partials.forEach { partial ->
            downloader.restoreResumableProgress(partial.spec, partial.bytesDownloaded)
        }

        val prefs = preferencesRepository.currentPreferences()
        if (prefs.activeModelId != null && installed.none { it.modelId == prefs.activeModelId }) {
            preferencesRepository.setActiveModelId(installed.firstOrNull()?.modelId)
        }
        return installed
    }

    suspend fun resolveActiveModelFile(): Pair<InstalledModelRecord, File>? {
        val installed = storageManager.refreshRegistry()
        if (installed.isEmpty()) return null
        val prefs = preferencesRepository.currentPreferences()
        val report = profiler.profileDevice()
        val decision = selector.selectModel(
            report = report,
            mode = prefs.selectionMode,
            manualModelId = prefs.manualModelId,
            installedModelIds = installed.map { it.modelId }.toSet()
        )
        val active = resolveActiveInstalledRecord(prefs, installed, decision) ?: return null
        val file = storageManager.resolveModelFile(active) ?: return null
        if (!file.exists() || !file.isFile) return null
        return active to file
    }

    /**
     * Launches a user-consented download inside app-scoped [downloadScope] so navigating away
     * from a screen or clearing its ViewModel does NOT cancel or lose the download.
     * Deduplicates concurrent requests for the same [spec.id].
     */
    fun startDownloadInBackground(spec: ModelSpec): Deferred<ModelInstallResult> {
        val existing = activeDownloadTasks[spec.id]
        if (existing != null && existing.isActive) {
            return existing
        }
        val deferred = downloadScope.async {
            try {
                downloadAndInstallModel(spec)
            } finally {
                activeDownloadTasks.remove(spec.id)
            }
        }
        activeDownloadTasks[spec.id] = deferred
        return deferred
    }

    /**
     * Explicit user-consented download + SHA-256 verification + atomic installation.
     * Never triggered automatically on app startup.
     */
    suspend fun downloadAndInstallModel(spec: ModelSpec): ModelInstallResult {
        directActiveDownloadIds.add(spec.id)
        try {
            val report = profiler.profileDevice()
            val eval = selector.evaluateModel(spec, report, isAlreadyInstalled = false)
            if (!eval.isRunnable) {
                val reason = eval.blockingReasonsFa.firstOrNull() ?: "این مدل با دستگاه شما سازگار نیست."
                downloader.updateExternalStatus(
                    ModelDownloadProgress(
                        modelId = spec.id,
                        status = ModelDownloadStatus.FAILED,
                        totalBytes = spec.fileSizeBytes,
                        messageFa = reason
                    )
                )
                return ModelInstallResult.Failure("INCOMPATIBLE_DEVICE", reason)
            }

            val requireUnmeteredNetwork = preferencesRepository.currentPreferences().wifiOnlyDownloads
            val stagedResult = downloader.downloadToStaging(
                spec = spec,
                requireUnmeteredNetwork = requireUnmeteredNetwork
            )
            val stagedFile = stagedResult.getOrElse { err ->
                val code = when (err) {
                    is ModelDownloader.PausedDownloadException -> "DOWNLOAD_PAUSED"
                    is ModelDownloader.WifiOnlyRequiredException -> "WIFI_ONLY_REQUIRED"
                    else -> "DOWNLOAD_FAILED"
                }
                return ModelInstallResult.Failure(code, err.message ?: "خطا در دریافت فایل مدل.")
            }

            downloader.updateExternalStatus(
                ModelDownloadProgress(
                    modelId = spec.id,
                    status = ModelDownloadStatus.INSTALLING,
                    bytesDownloaded = spec.fileSizeBytes,
                    totalBytes = spec.fileSizeBytes,
                    messageFa = "در حال نصب امن و اتمیک مدل…"
                )
            )

            val installResult = installer.installDownloadedArtifact(spec, stagedFile)
            when (installResult) {
                is ModelInstallResult.Success -> {
                    preferencesRepository.setActiveModelId(installResult.record.modelId)
                    if (preferencesRepository.currentPreferences().selectionMode == ModelSelectionMode.MANUAL) {
                        preferencesRepository.setManualModelId(installResult.record.modelId)
                    }
                    downloader.updateExternalStatus(
                        ModelDownloadProgress(
                            modelId = spec.id,
                            status = ModelDownloadStatus.COMPLETED,
                            bytesDownloaded = installResult.record.fileSizeBytes,
                            totalBytes = installResult.record.fileSizeBytes,
                            messageFa = "مدل با موفقیت نصب و فعال شد."
                        )
                    )
                }
                is ModelInstallResult.Failure -> {
                    downloader.updateExternalStatus(
                        ModelDownloadProgress(
                            modelId = spec.id,
                            status = ModelDownloadStatus.FAILED,
                            bytesDownloaded = 0L,
                            totalBytes = spec.fileSizeBytes,
                            messageFa = installResult.messageFa
                        )
                    )
                }
            }
            return installResult
        } finally {
            directActiveDownloadIds.remove(spec.id)
        }
    }

    fun pauseDownload(modelId: String) {
        downloader.requestPause(modelId)
    }

    fun cancelDownload(modelId: String) {
        downloader.requestCancel(modelId)
        activeDownloadTasks.remove(modelId)?.cancel()
    }

    suspend fun importLocalModelFromSaf(
        context: Context,
        uri: Uri,
        targetSpec: ModelSpec? = null,
        displayFileName: String = "model.litertlm"
    ): ModelInstallResult {
        val result = installer.importFromSafUri(context, uri, targetSpec, displayFileName)
        if (result is ModelInstallResult.Success) {
            preferencesRepository.setActiveModelId(result.record.modelId)
        }
        return result
    }

    suspend fun importLocalModelFromStream(
        inputStream: InputStream,
        targetSpec: ModelSpec? = null,
        displayFileName: String = "model.litertlm"
    ): ModelInstallResult {
        val result = installer.importFromStream(inputStream, targetSpec, displayFileName)
        if (result is ModelInstallResult.Success) {
            preferencesRepository.setActiveModelId(result.record.modelId)
        }
        return result
    }

    suspend fun setActiveInstalledModel(modelId: String): Result<InstalledModelRecord> {
        val installed = storageManager.getInstalledModel(modelId)
            ?: return Result.failure(IllegalArgumentException("مدل موردنظر روی دستگاه نصب نیست."))
        val catalogSpec = ModelCatalog.findById(modelId)
        if (catalogSpec != null) {
            val eval = selector.evaluateModel(catalogSpec, profiler.profileDevice(), isAlreadyInstalled = true)
            if (!eval.isRunnable) {
                return Result.failure(
                    IllegalStateException(eval.blockingReasonsFa.firstOrNull() ?: "این مدل در وضعیت فعلی دستگاه قابل اجرا نیست.")
                )
            }
        }
        val currentActive = preferencesRepository.currentPreferences().activeModelId
        if (currentActive != null && currentActive != modelId) {
            onBeforeUnloadModel(currentActive)
        }
        preferencesRepository.setActiveModelId(modelId)
        preferencesRepository.setSelectionMode(ModelSelectionMode.MANUAL)
        preferencesRepository.setManualModelId(modelId)
        LocalAiSafeLogger.info("ModelManager", "active_model_switched", mapOf("modelId" to modelId))
        return Result.success(installed)
    }

    suspend fun setSelectionMode(mode: ModelSelectionMode) {
        preferencesRepository.setSelectionMode(mode)
        if (mode == ModelSelectionMode.AUTOMATIC) {
            val installed = storageManager.refreshRegistry()
            val decision = selector.selectModel(
                report = profiler.profileDevice(),
                mode = ModelSelectionMode.AUTOMATIC,
                manualModelId = null,
                installedModelIds = installed.map { it.modelId }.toSet()
            )
            val preferred = installed.firstOrNull { it.modelId == decision.selectedModel?.id }
                ?: installed.firstOrNull()
            preferencesRepository.setActiveModelId(preferred?.modelId)
        }
    }

    suspend fun deleteInstalledModel(modelId: String): ModelDeletionResult {
        val prefs = preferencesRepository.currentPreferences()
        if (prefs.activeModelId == modelId) {
            onBeforeUnloadModel(modelId)
        }
        val result = storageManager.deleteModel(modelId)
        if (result.filePhysicallyDeleted) {
            val remaining = storageManager.refreshRegistry()
            if (prefs.activeModelId == modelId) {
                preferencesRepository.setActiveModelId(remaining.firstOrNull()?.modelId)
            }
            if (prefs.manualModelId == modelId) {
                preferencesRepository.setManualModelId(remaining.firstOrNull()?.modelId)
            }
        }
        return result
    }

    private fun resolveActiveInstalledRecord(
        prefs: LocalAiPreferences,
        installed: List<InstalledModelRecord>,
        decision: ModelSelectionDecision
    ): InstalledModelRecord? {
        if (installed.isEmpty()) return null
        if (!prefs.activeModelId.isNullOrBlank()) {
            installed.firstOrNull { it.modelId == prefs.activeModelId }?.let { return it }
        }
        if (prefs.selectionMode == ModelSelectionMode.MANUAL && !prefs.manualModelId.isNullOrBlank()) {
            installed.firstOrNull { it.modelId == prefs.manualModelId }?.let { return it }
        }
        decision.selectedModel?.let { recSpec ->
            installed.firstOrNull { it.modelId == recSpec.id }?.let { return it }
        }
        return installed.firstOrNull()
    }
}
