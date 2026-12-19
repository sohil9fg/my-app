package com.hadafmand.app.ui.localai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.LocalAiModelState
import com.hadafmand.app.core.localai.model.ModelInstallResult
import com.hadafmand.app.core.localai.model.ModelManager
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelSpec
import com.hadafmand.app.core.localai.model.ModelStorageManager
import com.hadafmand.app.core.localai.preferences.AttachmentRetentionPolicy
import com.hadafmand.app.core.localai.preferences.LocalAiPreferencesRepository
import com.hadafmand.app.core.localai.security.EncryptedStoreHealth
import com.hadafmand.app.core.localai.security.LocalAiCryptoException
import com.hadafmand.app.core.localai.storage.AiMemoryFact
import com.hadafmand.app.core.localai.storage.ConversationMemoryStore
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import com.hadafmand.app.domain.localai.LocalAIOrchestrator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LocalAiModelsUiState(
    val modelState: LocalAiModelState? = null,
    val memoryFacts: List<AiMemoryFact> = emptyList(),
    val storedAttachmentCount: Int = 0,
    val isBusy: Boolean = false,
    val statusMessageFa: String? = null,
    val errorMessageFa: String? = null,
    val cryptoHealthWarningFa: String? = null
)

class LocalAiModelsViewModel(
    private val modelManager: ModelManager,
    private val preferencesRepository: LocalAiPreferencesRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryStore: ConversationMemoryStore,
    private val attachmentVault: LocalAiAttachmentVault,
    private val orchestrator: LocalAIOrchestrator? = null,
    private val modelStorageManager: ModelStorageManager? = null
) : ViewModel() {

    private val isBusyFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)
    private val attachmentCountFlow = MutableStateFlow(0)

    private val cryptoWarningFlow = combine(
        conversationRepository.storeHealthFlow,
        memoryStore.storeHealthFlow,
        modelStorageManager?.storeHealthFlow ?: MutableStateFlow<EncryptedStoreHealth>(EncryptedStoreHealth.Healthy)
    ) { convHealth, memHealth, regHealth ->
        listOf(convHealth, memHealth, regHealth)
            .mapNotNull { health ->
                when (health) {
                    EncryptedStoreHealth.Healthy -> null
                    is EncryptedStoreHealth.KeystoreUnavailable -> health.messageFa
                    is EncryptedStoreHealth.UnrecoverableData -> health.messageFa
                }
            }
            .firstOrNull()
    }

    val uiState: StateFlow<LocalAiModelsUiState> = combine(
        modelManager.observeModelState(),
        memoryStore.factsFlow,
        attachmentCountFlow,
        isBusyFlow,
        combine(statusMessageFlow, errorMessageFlow, cryptoWarningFlow) { s, e, w -> Triple(s, e, w) }
    ) { modelState, facts, attCount, busy, (status, err, cryptoWarn) ->
        LocalAiModelsUiState(
            modelState = modelState,
            memoryFacts = facts,
            storedAttachmentCount = attCount,
            isBusy = busy,
            statusMessageFa = status,
            errorMessageFa = err,
            cryptoHealthWarningFa = cryptoWarn
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LocalAiModelsUiState()
    )

    init {
        viewModelScope.launch {
            modelManager.initialize()
            memoryStore.loadFacts()
            attachmentCountFlow.value = attachmentVault.countStoredAttachments()
        }
    }

    fun setSelectionMode(mode: ModelSelectionMode) {
        viewModelScope.launch {
            try {
                modelManager.setSelectionMode(mode)
                statusMessageFlow.value = "حالت انتخاب مدل به «${mode.labelFa}» تغییر یافت."
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (error: Exception) {
                errorMessageFlow.value = error.message ?: "تغییر حالت انتخاب مدل ناموفق بود."
            }
        }
    }

    fun setAcceleratorPreference(pref: AcceleratorPreference) {
        viewModelScope.launch {
            preferencesRepository.setAcceleratorPreference(pref)
            statusMessageFlow.value = "تنظیم شتاب‌دهنده پردازش به «${pref.labelFa}» تغییر یافت و در پاسخ بعدی اعمال می‌شود."
        }
    }

    fun setDownloadSource(source: com.hadafmand.app.core.localai.model.ModelDownloadSourceId) {
        viewModelScope.launch { preferencesRepository.setDownloadSource(source) }
    }

    fun setMirrorDownloadsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setMirrorDownloadsEnabled(enabled) }
    }

    fun setWifiOnlyDownloads(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setWifiOnlyDownloads(enabled)
            statusMessageFlow.value = if (enabled) {
                "دانلود مدل‌های محلی فقط روی شبکه Wi-Fi (نامحدود) مجاز است."
            } else {
                "دانلود مدل‌های محلی روی اینترنت همراه (داده موبایل) نیز مجاز شد."
            }
        }
    }

    /**
     * P0-1: Launches the download inside app-scoped [ModelManager.startDownloadInBackground]
     * so navigating away or clearing this ViewModel does NOT cancel or lose the download.
     * Awaiting the returned Deferred inside viewModelScope only observes the outcome while
     * this screen remains open.
     */
    fun startDownload(spec: ModelSpec) {
        statusMessageFlow.value = null
        errorMessageFlow.value = null
        val downloadTask = modelManager.startDownloadInBackground(spec)
        viewModelScope.launch {
            when (val res = downloadTask.await()) {
                is ModelInstallResult.Success -> {
                    statusMessageFlow.value = "مدل «${res.record.displayNameFa}» با موفقیت دانلود، راستی‌آزمایی و فعال شد."
                }
                is ModelInstallResult.Failure -> {
                    if (res.code == "DOWNLOAD_PAUSED") {
                        statusMessageFlow.value = res.messageFa
                    } else {
                        errorMessageFlow.value = res.messageFa
                    }
                }
            }
        }
    }

    fun pauseDownload(modelId: String) {
        modelManager.pauseDownload(modelId)
    }

    fun cancelDownload(modelId: String) {
        modelManager.cancelDownload(modelId)
        statusMessageFlow.value = "درخواست لغو ثبت شد؛ نتیجهٔ حذف فایل موقت در وضعیت دانلود نمایش داده می‌شود."
    }

    fun importLocalModelUri(context: Context, uri: Uri, targetSpec: ModelSpec? = null) {
        viewModelScope.launch {
            isBusyFlow.value = true
            statusMessageFlow.value = null
            errorMessageFlow.value = null
            try {
                val fileName = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { queryFileName(context, uri) }
                when (val res = modelManager.importLocalModelFromSaf(context, uri, targetSpec, fileName)) {
                    is ModelInstallResult.Success -> {
                        statusMessageFlow.value = "مدل محلی «${res.record.displayNameFa}» راستی‌آزمایی و نصب شد."
                    }
                    is ModelInstallResult.Failure -> {
                        errorMessageFlow.value = res.messageFa
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (_: Exception) { errorMessageFlow.value = "خواندن یا نصب فایل انتخاب‌شده ممکن نشد؛ فایل قبلی حفظ شد." }
            finally { isBusyFlow.value = false }
        }
    }

    fun activateInstalledModel(modelId: String) {
        viewModelScope.launch {
            statusMessageFlow.value = null
            errorMessageFlow.value = null
            modelManager.setActiveInstalledModel(modelId)
                .onSuccess { rec ->
                    statusMessageFlow.value = "مدل «${rec.displayNameFa}» به عنوان مدل فعال انتخاب شد."
                }
                .onFailure { err ->
                    errorMessageFlow.value = err.message ?: "فعال‌سازی مدل ناموفق بود."
                }
        }
    }

    fun deleteInstalledModel(modelId: String) {
        viewModelScope.launch {
            isBusyFlow.value = true
            try {
                val res = modelManager.deleteInstalledModel(modelId)
                if (res.filePhysicallyDeleted) {
                    statusMessageFlow.value = res.messageFa
                } else {
                    errorMessageFlow.value = res.messageFa
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (error: Exception) {
                errorMessageFlow.value = error.message ?: "حذف مدل ناموفق بود؛ مدل بارگذاری‌شده آزاد نشد."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    // --- Setting A: Conversation History ---
    fun setSaveConversationHistory(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setSaveConversationHistory(enabled)
            statusMessageFlow.value = if (enabled) {
                "ذخیره رمزنگاری‌شده تاریخچه مکالمات فعال شد."
            } else {
                "حالت گفت‌وگوی موقت فعال شد (مکالمات جدید روی دیسک ذخیره نمی‌شوند)."
            }
        }
    }

    fun clearAllConversationHistory() {
        viewModelScope.launch {
            val deleted = if (orchestrator != null) {
                orchestrator.clearAllConversationHistory()
            } else {
                val prefs = preferencesRepository.currentPreferences()
                conversationRepository.clearAllConversationHistory(prefs.attachmentRetentionPolicy)
            }
            attachmentCountFlow.value = attachmentVault.countStoredAttachments()
            statusMessageFlow.value = "تاریخچه تمام مکالمات و حافظه جلسه فعال پاک شد ($deleted مکالمه حذف گردید)."
        }
    }

    // --- Setting B: AI Conversational Memory ---
    fun setAiMemoryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setAiConversationalMemoryEnabled(enabled)
            orchestrator?.onMemoryConfigurationChanged()
            statusMessageFlow.value = if (enabled) {
                "حافظه گفت‌وگوی هوشمند (مستقل از تاریخچه) فعال شد."
            } else {
                "حافظه گفت‌وگوی هوشمند غیرفعال شد و جلسه فعال بازنشانی گردید."
            }
        }
    }

    fun addMemoryFact(categoryFa: String, factText: String) {
        viewModelScope.launch {
            try {
                val added = memoryStore.addFact(categoryFa, factText)
                if (added != null) {
                    orchestrator?.onMemoryConfigurationChanged()
                    statusMessageFlow.value = "مورد جدید به حافظه محلی اضافه شد."
                }
            } catch (e: LocalAiCryptoException) {
                errorMessageFlow.value = e.message ?: "ذخیره‌سازی امن حافظه ناموفق بود."
            }
        }
    }

    fun deleteMemoryFact(factId: String) {
        viewModelScope.launch {
            try {
                if (memoryStore.deleteFact(factId)) {
                    orchestrator?.onMemoryConfigurationChanged()
                }
            } catch (e: LocalAiCryptoException) {
                errorMessageFlow.value = e.message ?: "به‌روزرسانی حافظه رمزنگاری‌شده ناموفق بود."
            }
        }
    }

    fun clearAllAiMemory() {
        viewModelScope.launch {
            memoryStore.clearAllMemory()
            orchestrator?.onMemoryConfigurationChanged()
            statusMessageFlow.value = "حافظه گفت‌وگوی هوشمند و جلسه فعال به‌طور کامل پاک‌سازی شدند."
        }
    }

    // --- Setting C: Attachment Retention ---
    fun setAttachmentRetentionPolicy(policy: AttachmentRetentionPolicy) {
        viewModelScope.launch {
            preferencesRepository.setAttachmentRetentionPolicy(policy)
            statusMessageFlow.value = "سیاست نگهداری پیوست‌ها به «${policy.labelFa}» تغییر یافت."
        }
    }

    fun clearAllAttachments() {
        viewModelScope.launch {
            val count = attachmentVault.deleteAllAttachments()
            attachmentCountFlow.value = attachmentVault.countStoredAttachments()
            statusMessageFlow.value = "تمام پیوست‌های ذخیره‌شده پاک شدند ($count فایل حذف فیزیکی شد)."
        }
    }

    fun dismissMessages() {
        statusMessageFlow.value = null
        errorMessageFlow.value = null
    }

    private fun queryFileName(context: Context, uri: Uri): String {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "imported_model.litertlm"
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        return name
    }

    companion object {
        /**
         * Cold-start lazy factory (MEDIUM-04): defers evaluating `AppContainer` Local AI providers
         * until the user actually navigates to the Local AI models screen.
         */
        fun lazyFactory(
            modelManagerProvider: () -> ModelManager,
            preferencesRepositoryProvider: () -> LocalAiPreferencesRepository,
            conversationRepositoryProvider: () -> ConversationRepository,
            memoryStoreProvider: () -> ConversationMemoryStore,
            attachmentVaultProvider: () -> LocalAiAttachmentVault,
            orchestratorProvider: () -> LocalAIOrchestrator? = { null },
            modelStorageManagerProvider: () -> ModelStorageManager? = { null }
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LocalAiModelsViewModel(
                    modelManager = modelManagerProvider(),
                    preferencesRepository = preferencesRepositoryProvider(),
                    conversationRepository = conversationRepositoryProvider(),
                    memoryStore = memoryStoreProvider(),
                    attachmentVault = attachmentVaultProvider(),
                    orchestrator = orchestratorProvider(),
                    modelStorageManager = modelStorageManagerProvider()
                ) as T
            }
        }

        fun factory(
            modelManager: ModelManager,
            preferencesRepository: LocalAiPreferencesRepository,
            conversationRepository: ConversationRepository,
            memoryStore: ConversationMemoryStore,
            attachmentVault: LocalAiAttachmentVault,
            orchestrator: LocalAIOrchestrator? = null,
            modelStorageManager: ModelStorageManager? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LocalAiModelsViewModel(
                    modelManager = modelManager,
                    preferencesRepository = preferencesRepository,
                    conversationRepository = conversationRepository,
                    memoryStore = memoryStore,
                    attachmentVault = attachmentVault,
                    orchestrator = orchestrator,
                    modelStorageManager = modelStorageManager
                ) as T
            }
        }
    }
}
