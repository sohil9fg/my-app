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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    @Volatile private var liveDownloadPreferences = LocalAiPreferences()
    init { downloadScope.launch { preferencesRepository.preferencesFlow.collect { liveDownloadPreferences = it } } }

    fun activeDownloadModelIds(): Set<String> {
        val fromTasks = activeDownloadTasks.entries
            .filter { it.value.isActive }
            .map { it.key }
        return (fromTasks + directActiveDownloadIds).toSet()
    }

    private val cachedReportFlow = kotlinx.coroutines.flow.MutableStateFlow<com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport?>(null)

    suspend fun refreshDeviceProfile(): com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport {
        val fresh = profiler.profileDevice()
        cachedReportFlow.value = fresh
        return fresh
    }

    private suspend fun getOrComputeCachedReport(): com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport {
        return cachedReportFlow.value ?: refreshDeviceProfile()
    }

    /**
     * Decouples device capability profiling from high-frequency download progress emissions (MEDIUM-02):
     * `profileDevice()` is computed lazily once and refreshed on explicit events (initialize, mode switch,
     * model resolution), never thousands of times during a large model download.
     */
    fun observeModelState(): Flow<LocalAiModelState> {
        val baseStateFlow = combine(
            preferencesRepository.preferencesFlow,
            storageManager.installedModelsFlow,
            cachedReportFlow
        ) { prefs, installed, cachedReport ->
            val report = cachedReport ?: getOrComputeCachedReport()
            val installedIds = installed.map { it.modelId }.toSet()
            val decision = selector.selectModel(
                report = report,
                mode = prefs.selectionMode,
                manualModelId = prefs.manualModelId,
                installedModelIds = installedIds
            )
            val activeRecord = resolveActiveInstalledRecord(prefs, installed, decision, report)
            LocalAiModelState(
                capabilityReport = report,
                preferences = prefs,
                selectionDecision = decision,
                installedModels = installed,
                activeInstalledModel = activeRecord,
                downloadProgressByModelId = emptyMap()
            )
        }
        return combine(baseStateFlow, downloader.progressFlow) { base, downloads ->
            base.copy(downloadProgressByModelId = downloads)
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
            updateActiveModelId(installed.firstOrNull()?.modelId)
        }
        return installed
    }

    suspend fun resolveActiveModelFile(): Pair<InstalledModelRecord, File>? {
        val installed = storageManager.refreshRegistry()
        if (installed.isEmpty()) return null
        val prefs = preferencesRepository.currentPreferences()
        val report = refreshDeviceProfile()
        val decision = selector.selectModel(
            report = report,
            mode = prefs.selectionMode,
            manualModelId = prefs.manualModelId,
            installedModelIds = installed.map { it.modelId }.toSet()
        )
        val active = resolveActiveInstalledRecord(prefs, installed, decision, report) ?: return null
        val file = storageManager.resolveModelFile(active) ?: return null
        if (!file.exists() || !file.isFile || !isInstalledRecordCompatible(active, report)) return null
        return active to file
    }

    suspend fun resolveModelForTask(task: ModelTask): Result<Pair<InstalledModelRecord, File>> {
        try {
            val installed = storageManager.refreshRegistry()
            val prefs = preferencesRepository.currentPreferences()
            val report = refreshDeviceProfile()
            val installedIds = installed.map { it.modelId }.toSet()
            val decision = selector.selectModel(
                report = report,
                mode = prefs.selectionMode,
                manualModelId = prefs.manualModelId,
                installedModelIds = installedIds
            )
            val active = resolveActiveInstalledRecord(prefs, installed, decision, report)
            val catalogSpecs = catalogSpecsProvider()
            val candidate = when (task) {
                ModelTask.VISION_IMAGE_ANALYSIS -> {
                    active?.takeIf { record ->
                        val spec = catalogSpecs.firstOrNull { it.id == record.modelId }
                        record.supportsVision &&
                            spec?.supportsVision == true &&
                            spec.canDirectDownload &&
                            ModelTask.VISION_IMAGE_ANALYSIS in spec.supportedTasks &&
                            isInstalledRecordCompatible(record, report)
                    } ?: installed
                        .asSequence()
                        .filter { record -> record.supportsVision }
                        .filter { record ->
                            val spec = catalogSpecs.firstOrNull { it.id == record.modelId }
                            spec != null &&
                                spec.canDirectDownload &&
                                ModelTask.VISION_IMAGE_ANALYSIS in spec.supportedTasks &&
                                isInstalledRecordCompatible(record, report)
                        }
                        .minByOrNull { record ->
                            catalogSpecs.firstOrNull { it.id == record.modelId }?.fileSizeBytes ?: Long.MAX_VALUE
                        }
                }
                else -> active
            }

            if (candidate == null) {
                val message = when (task) {
                    ModelTask.VISION_IMAGE_ANALYSIS -> {
                        val installedVision = installed.filter { it.supportsVision }
                        val blocker = installedVision.asSequence()
                            .mapNotNull { record ->
                                catalogSpecs.firstOrNull { it.id == record.modelId }?.let {
                                    selector.evaluateModel(it, report, isAlreadyInstalled = true)
                                        .blockingReasonsFa.firstOrNull()
                                }
                            }
                            .firstOrNull()
                        if (installedVision.isEmpty()) {
                            "برای تحلیل تصویر، مدل Vision دارای Pin مانند SmolVLM2 500M یا Gemma 4 E2B را از بخش مدیریت مدل‌ها نصب کنید."
                        } else {
                            "هیچ‌یک از مدل‌های Vision نصب‌شده با وضعیت فعلی RAM و دستگاه سازگار نیستند. " +
                                (blocker ?: decision.summaryFa)
                        }
                    }
                    else -> if (installed.isEmpty()) {
                        "هیچ مدل محلی نصب نشده است. برای ادامه، یک مدل سازگار را از بخش مدیریت مدل‌ها نصب کنید."
                    } else {
                        val selectedId = prefs.manualModelId ?: prefs.activeModelId
                        val blocker = catalogSpecs.firstOrNull { it.id == selectedId }
                            ?.let { selector.evaluateModel(it, report, isAlreadyInstalled = true).blockingReasonsFa.firstOrNull() }
                        "مدل انتخاب‌شده در وضعیت فعلی دستگاه قابل اجرا نیست. ${blocker ?: decision.summaryFa}"
                    }
                }
                return Result.failure(IllegalStateException(message))
            }

            val spec = catalogSpecs.firstOrNull { it.id == candidate.modelId }
            if (task == ModelTask.VISION_IMAGE_ANALYSIS &&
                (spec?.supportsVision != true ||
                    !candidate.supportsVision ||
                    !spec.canDirectDownload ||
                    ModelTask.VISION_IMAGE_ANALYSIS !in spec.supportedTasks)
            ) {
                return Result.failure(
                    IllegalStateException("قابلیت Vision فقط برای مدل نصب‌شده با هویت Pin‌شده و معتبر قابل استفاده است.")
                )
            }
            if (spec != null && task !in spec.supportedTasks) {
                return Result.failure(IllegalStateException("مدل انتخاب‌شده از این نوع درخواست پشتیبانی نمی‌کند."))
            }
            if (!isInstalledRecordCompatible(candidate, report)) {
                val reason = spec?.let {
                    selector.evaluateModel(it, report, isAlreadyInstalled = true).blockingReasonsFa.firstOrNull()
                } ?: "سازگاری و هویت مدل نصب‌شده تأیید نشد."
                return Result.failure(IllegalStateException(reason))
            }

            val file = storageManager.resolveModelFile(candidate)
                ?: return Result.failure(IllegalStateException("فایل مدل نصب‌شده در دسترس نیست."))
            if (!file.exists() || !file.isFile || file.length() != candidate.fileSizeBytes) {
                return Result.failure(IllegalStateException("فایل مدل نصب‌شده کامل یا معتبر نیست."))
            }
            return Result.success(candidate to file)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            LocalAiSafeLogger.error("ModelManager", "task_model_resolution_failed", error, mapOf("task" to task.name))
            return Result.failure(
                IllegalStateException("بررسی سازگاری و دسترسی به مدل ناموفق بود؛ مدل بارگذاری نشد.", error)
            )
        }
    }

    /**
     * Launches a user-consented download inside app-scoped [downloadScope] so navigating away
     * from a screen or clearing its ViewModel does NOT cancel or lose the download.
     * Deduplicates concurrent requests for the same [spec.id].
     */
    @Synchronized
    fun startDownloadInBackground(spec: ModelSpec): Deferred<ModelInstallResult> {
        activeDownloadTasks[spec.id]?.takeIf { !it.isCompleted }?.let { return it }
        val deferred = downloadScope.async(start = CoroutineStart.LAZY) {
            var result = downloadAndInstallModel(spec)
            // Keep one owner while waiting; no repeated HTTP calls while Wi-Fi-only blocks it.
            while (result is ModelInstallResult.Failure && result.code == "WIFI_ONLY_REQUIRED") {
                downloader.awaitAllowedNetwork { liveDownloadPreferences.wifiOnlyDownloads }
                result = downloadAndInstallModel(spec)
            }
            result
        }
        activeDownloadTasks[spec.id] = deferred
        deferred.invokeOnCompletion { activeDownloadTasks.remove(spec.id, deferred) }
        deferred.start()
        return deferred
    }

    /**
     * Explicit user-consented download + SHA-256 verification + atomic installation.
     * Never triggered automatically on app startup.
     */
    suspend fun downloadAndInstallModel(spec: ModelSpec): ModelInstallResult {
        if (!directActiveDownloadIds.add(spec.id)) return ModelInstallResult.Failure("ALREADY_DOWNLOADING", "دانلود این مدل فعال است.")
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

            val prefs = preferencesRepository.currentPreferences()
            liveDownloadPreferences = prefs
            val stagedResult = downloader.downloadWithRetry(
                spec = spec,
                requireUnmeteredNetwork = { liveDownloadPreferences.wifiOnlyDownloads },
                sources = ModelDownloadSources.forSpec(spec, prefs.preferredDownloadSource, prefs.mirrorDownloadsEnabled)
            )
            val stagedFile = stagedResult.getOrElse { err ->
                val code = when (err) {
                    is ModelDownloader.PausedDownloadException -> "DOWNLOAD_PAUSED"
                    is ModelDownloader.WifiOnlyRequiredException -> "WIFI_ONLY_REQUIRED"
                    is ModelDownloader.DownloadIntegrityException -> err.code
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
                    val selectionMode = preferencesRepository.currentPreferences().selectionMode
                    updateActiveModelId(installResult.record.modelId)
                    if (selectionMode == ModelSelectionMode.MANUAL) {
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

    suspend fun dismissStarterOffer() { preferencesRepository.setStarterOfferDismissed(true) }

    fun pauseDownload(modelId: String) {
        if (downloadProgressFlow.value[modelId]?.status == ModelDownloadStatus.INSTALLING) return
        downloader.requestPause(modelId)
        if (downloadProgressFlow.value[modelId]?.status == ModelDownloadStatus.PAUSED) {
            activeDownloadTasks[modelId]?.cancel()
        }
    }

    fun cancelDownload(modelId: String) {
        if (downloadProgressFlow.value[modelId]?.status == ModelDownloadStatus.INSTALLING) return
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
            updateActiveModelId(result.record.modelId)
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
            updateActiveModelId(result.record.modelId)
        }
        return result
    }

    suspend fun setActiveInstalledModel(modelId: String): Result<InstalledModelRecord> {
        val installed = storageManager.getInstalledModel(modelId)
            ?: return Result.failure(IllegalArgumentException("مدل موردنظر روی دستگاه نصب نیست."))
        val catalogSpec = catalogSpecsProvider().firstOrNull { it.id == modelId }
        val report = profiler.profileDevice()
        if (!isInstalledRecordCompatible(installed, report)) {
            val resourceSpec = catalogSpec ?: ModelCatalog.QWEN3_0_6B_INT4
            val evaluation = selector.evaluateModel(resourceSpec, report, isAlreadyInstalled = true)
            val reason = when {
                catalogSpec != null && !installed.sha256Hex.equals(catalogSpec.sha256, ignoreCase = true) ->
                    "هویت فایل نصب‌شده با پین SHA-256 کاتالوگ مطابقت ندارد."
                catalogSpec == null && installed.supportsVision ->
                    "مدل محلی تأییدنشده فقط با قابلیت متنی و پس از بررسی منابع دستگاه قابل فعال‌سازی است."
                else -> evaluation.blockingReasonsFa.firstOrNull()
                    ?: "این مدل در وضعیت فعلی دستگاه قابل اجرا نیست."
            }
            return Result.failure(IllegalStateException(reason))
        }
        try {
            updateActiveModelId(modelId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Exception) {
            return Result.failure(
                IllegalStateException(
                    "تعویض مدل انجام نشد؛ آزادسازی مطمئن مدل قبلی تأیید نشد. ${error.message.orEmpty()}",
                    error
                )
            )
        }
        preferencesRepository.setSelectionMode(ModelSelectionMode.MANUAL)
        preferencesRepository.setManualModelId(modelId)
        LocalAiSafeLogger.info("ModelManager", "active_model_switched", mapOf("modelId" to modelId))
        return Result.success(installed)
    }

    suspend fun setSelectionMode(mode: ModelSelectionMode) {
        if (mode == ModelSelectionMode.AUTOMATIC) {
            val installed = storageManager.refreshRegistry()
            val freshReport = refreshDeviceProfile()
            val decision = selector.selectModel(
                report = freshReport,
                mode = ModelSelectionMode.AUTOMATIC,
                manualModelId = null,
                installedModelIds = installed.map { it.modelId }.toSet()
            )
            val preferred = installed.firstOrNull { it.modelId == decision.selectedModel?.id }
                ?: installed.firstOrNull { isInstalledRecordCompatible(it, freshReport) }
            updateActiveModelId(preferred?.modelId)
        }
        preferencesRepository.setSelectionMode(mode)
    }

    private suspend fun updateActiveModelId(nextModelId: String?) {
        val previousModelId = preferencesRepository.currentPreferences().activeModelId
        if (previousModelId != nextModelId) {
            (previousModelId ?: nextModelId)?.let { onBeforeUnloadModel(it) }
        }
        preferencesRepository.setActiveModelId(nextModelId)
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

    private fun isInstalledRecordCompatible(
        record: InstalledModelRecord,
        report: com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport
    ): Boolean {
        val spec = catalogSpecsProvider().firstOrNull { it.id == record.modelId }
        if (spec != null) return selector.evaluateModel(spec, report, isAlreadyInstalled = true).isRunnable &&
            record.sha256Hex.equals(spec.sha256, ignoreCase = true)
        // Unknown SAF models have no certified resource profile. They retain text-only identity;
        // require the conservative starter floor rather than bypassing ABI/RAM checks.
        return !record.supportsVision && selector.evaluateModel(ModelCatalog.QWEN3_0_6B_INT4, report, isAlreadyInstalled = true).isRunnable
    }

    private fun resolveActiveInstalledRecord(
        prefs: LocalAiPreferences,
        installed: List<InstalledModelRecord>,
        decision: ModelSelectionDecision,
        currentReport: com.hadafmand.app.core.localai.profiler.DeviceCapabilityReport
    ): InstalledModelRecord? {
        val compatible = installed.filter { isInstalledRecordCompatible(it, currentReport) }
        if (compatible.isEmpty()) return null
        if (prefs.selectionMode == ModelSelectionMode.AUTOMATIC) {
            // MEDIUM-05: In AUTOMATIC mode, never blindly load a previously-stored activeModelId
            // if current RAM/hardware conditions now make it incompatible.
            decision.selectedModel?.let { recSpec ->
                compatible.firstOrNull { it.modelId == recSpec.id }?.let { return it }
            }
            if (!prefs.activeModelId.isNullOrBlank()) {
                compatible.firstOrNull { it.modelId == prefs.activeModelId }?.let { stored ->
                    if (isInstalledRecordCompatible(stored, currentReport)) {
                        return stored
                    }
                }
            }
            return compatible.firstOrNull { isInstalledRecordCompatible(it, currentReport) }
        }
        val manualModelId = prefs.manualModelId?.takeIf { it.isNotBlank() }
            ?: prefs.activeModelId?.takeIf { it.isNotBlank() }
        return manualModelId?.let { id -> compatible.firstOrNull { it.modelId == id } }
    }
}
