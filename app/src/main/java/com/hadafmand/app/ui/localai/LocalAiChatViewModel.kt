package com.hadafmand.app.ui.localai

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.localai.files.LocalFileExtractionResult
import com.hadafmand.app.core.localai.files.LocalFileProcessor
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationAvailability
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationCoordinator
import com.hadafmand.app.core.localai.model.LocalAiModelState
import com.hadafmand.app.core.localai.model.ModelManager
import com.hadafmand.app.core.localai.model.ModelTask
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.LocalRuntimeState
import com.hadafmand.app.core.localai.storage.AiConversationSummary
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.vision.VisionPrepareResult
import com.hadafmand.app.core.localai.vision.VisionProcessor
import com.hadafmand.app.domain.localai.LocalAIOrchestrator
import com.hadafmand.app.domain.localai.LocalAiChatSessionState
import com.hadafmand.app.domain.localai.PendingAttachmentDraft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LocalAiChatUiState(
    val session: LocalAiChatSessionState = LocalAiChatSessionState(),
    val runtime: LocalRuntimeState = LocalRuntimeState(),
    val modelState: LocalAiModelState? = null,
    val conversationSummaries: List<AiConversationSummary> = emptyList(),
    val attachmentDraft: PendingAttachmentDraft = PendingAttachmentDraft(),
    val attachmentStatusFa: String? = null,
    val attachmentErrorFa: String? = null,
    val isPreparingAttachment: Boolean = false,
    val showVisionModelManagementPrompt: Boolean = false,
    val imageGenerationAvailability: OfflineImageGenerationAvailability =
        OfflineImageGenerationAvailability.noPinnedModel()
)

class LocalAiChatViewModel(
    private val orchestrator: LocalAIOrchestrator,
    private val modelManager: ModelManager,
    private val runtime: LocalModelRuntime,
    private val conversationRepository: ConversationRepository,
    private val fileProcessor: LocalFileProcessor,
    private val visionProcessor: VisionProcessor,
    private val imageGenerationCoordinator: OfflineImageGenerationCoordinator? = null
) : ViewModel() {

    private val attachmentDraftFlow = MutableStateFlow(PendingAttachmentDraft())
    private val attachmentStatusFlow = MutableStateFlow<String?>(null)
    private val attachmentErrorFlow = MutableStateFlow<String?>(null)
    private val isPreparingAttachmentFlow = MutableStateFlow(false)
    private val showVisionModelManagementPromptFlow = MutableStateFlow(false)
    private val imageGenerationAvailabilityFlow = MutableStateFlow(
        OfflineImageGenerationAvailability.noPinnedModel()
    )

    private val attachmentBundleFlow = combine(
        attachmentDraftFlow,
        attachmentStatusFlow,
        attachmentErrorFlow,
        isPreparingAttachmentFlow,
        showVisionModelManagementPromptFlow
    ) { draft, status, err, preparing, showVisionPrompt ->
        AttachmentDraftBundle(draft, status, err, preparing, showVisionPrompt)
    }

    private val baseUiState: StateFlow<LocalAiChatUiState> = combine(
        orchestrator.sessionStateFlow,
        runtime.stateFlow,
        modelManager.observeModelState(),
        conversationRepository.summariesFlow,
        attachmentBundleFlow
    ) { session, rt, modelState, summaries, att ->
        LocalAiChatUiState(
            session = session,
            runtime = rt,
            modelState = modelState,
            conversationSummaries = summaries,
            attachmentDraft = att.draft,
            attachmentStatusFa = att.status,
            attachmentErrorFa = att.error,
            isPreparingAttachment = att.preparing,
            showVisionModelManagementPrompt = att.showVisionPrompt
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LocalAiChatUiState()
    )

    val uiState: StateFlow<LocalAiChatUiState> = combine(
        baseUiState,
        imageGenerationAvailabilityFlow
    ) { state, availability ->
        state.copy(imageGenerationAvailability = availability)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LocalAiChatUiState()
    )

    init {
        viewModelScope.launch {
            orchestrator.initializeSession()
        }
        refreshImageGenerationAvailability()
    }

    fun refreshImageGenerationAvailability() {
        val coordinator = imageGenerationCoordinator ?: return
        viewModelScope.launch {
            imageGenerationAvailabilityFlow.value = coordinator.checkAvailability()
        }
    }

    fun downloadStarterModel() {
        val task = modelManager.startDownloadInBackground(com.hadafmand.app.core.localai.model.ModelCatalog.QWEN3_0_6B_INT4)
        viewModelScope.launch {
            try {
                val result = task.await()
                if (result is com.hadafmand.app.core.localai.model.ModelInstallResult.Failure) attachmentErrorFlow.value = result.messageFa
            } catch (ce: kotlinx.coroutines.CancellationException) { throw ce }
            catch (_: Exception) { attachmentErrorFlow.value = "دریافت مدل آغازین ناموفق بود؛ از مدیریت مدل‌ها ادامه دهید." }
        }
    }

    fun dismissStarterOffer() { viewModelScope.launch { modelManager.dismissStarterOffer() } }
    fun pauseStarterDownload() = modelManager.pauseDownload(com.hadafmand.app.core.localai.model.ModelCatalog.QWEN3_0_6B_INT4.id)
    fun cancelStarterDownload() = modelManager.cancelDownload(com.hadafmand.app.core.localai.model.ModelCatalog.QWEN3_0_6B_INT4.id)

    fun sendMessage(userText: String) {
        val currentDraft = attachmentDraftFlow.value
        val previousStatus = attachmentStatusFlow.value
        attachmentDraftFlow.value = PendingAttachmentDraft()
        attachmentStatusFlow.value = null
        attachmentErrorFlow.value = null
        showVisionModelManagementPromptFlow.value = false
        viewModelScope.launch {
            orchestrator.sendMessage(userText, currentDraft)
            val preservedAttachment = orchestrator.sessionStateFlow.value.preservedAttachmentDraft
            if (preservedAttachment != null && attachmentDraftFlow.value.isEmpty) {
                attachmentDraftFlow.value = preservedAttachment
                attachmentStatusFlow.value = previousStatus
            }
        }
    }

    fun consumePreservedDraft() {
        orchestrator.consumePreservedDraft()
    }

    fun stopGeneration() {
        orchestrator.stopActiveGeneration()
    }

    fun retryLastMessage() {
        viewModelScope.launch {
            orchestrator.retryLastUserMessage()
        }
    }

    fun startNewConversation() {
        clearAttachmentDraft()
        viewModelScope.launch {
            orchestrator.startNewConversation()
        }
    }

    fun selectConversation(conversationId: String) {
        clearAttachmentDraft()
        viewModelScope.launch {
            orchestrator.selectConversation(conversationId)
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        viewModelScope.launch {
            orchestrator.renameConversation(conversationId, newTitle)
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            orchestrator.deleteConversation(conversationId)
        }
    }

    fun attachDocumentUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            isPreparingAttachmentFlow.value = true
            attachmentErrorFlow.value = null
            attachmentStatusFlow.value = "در حال استخراج آفلاین متن فایل…"
            try {
                when (val result = fileProcessor.extractFromSafUri(context, uri)) {
                    is LocalFileExtractionResult.Success -> {
                        attachmentDraftFlow.value = attachmentDraftFlow.value.copy(
                            extractedFile = result.document
                        )
                        val truncInfo = if (result.document.wasTruncated) " (کوتاه‌شده برای پنجره زمینه)" else ""
                        attachmentStatusFlow.value =
                            "متن فایل «${result.document.displayName}» استخراج شد (${result.document.extractedText.length} کاراکتر$truncInfo). آماده تحلیل هوشمند."
                    }
                    is LocalFileExtractionResult.Rejected -> {
                        attachmentStatusFlow.value = null
                        attachmentErrorFlow.value = result.reasonFa
                    }
                }
            } finally {
                isPreparingAttachmentFlow.value = false
            }
        }
    }

    fun attachVisionImageUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            isPreparingAttachmentFlow.value = true
            attachmentErrorFlow.value = null
            showVisionModelManagementPromptFlow.value = false
            attachmentStatusFlow.value = "در حال آماده‌سازی تصویر برای تحلیل محلی…"
            try {
                val resolution = modelManager.resolveModelForTask(ModelTask.VISION_IMAGE_ANALYSIS)
                val visionModel = resolution.getOrNull()?.first
                if (visionModel == null) {
                    attachmentStatusFlow.value = null
                    attachmentErrorFlow.value = resolution.exceptionOrNull()?.message
                        ?: "مدل Vision سازگار نصب نشده است؛ از مدیریت مدل‌ها یک مدل چندوجهی Pin‌شده نصب کنید."
                    showVisionModelManagementPromptFlow.value = true
                    return@launch
                }

                val memoryPressure = uiState.value.modelState?.capabilityReport?.hardware?.memoryPressure
                val highMemPressure = memoryPressure == MemoryPressureLevel.HIGH ||
                    memoryPressure == MemoryPressureLevel.CRITICAL
                when (
                    val result = visionProcessor.prepareFromUri(
                        context = context,
                        uri = uri,
                        activeModelSupportsVision = visionModel.supportsVision,
                        highMemoryPressure = highMemPressure
                    )
                ) {
                    is VisionPrepareResult.Ready -> {
                        attachmentDraftFlow.value = attachmentDraftFlow.value.copy(
                            visionImage = result.image
                        )
                        attachmentStatusFlow.value =
                            "تصویر «${result.image.displayName}» (${result.image.widthPx}×${result.image.heightPx}) آماده تحلیل با مدل «${visionModel.displayNameFa}» است."
                    }
                    is VisionPrepareResult.Rejected -> {
                        attachmentStatusFlow.value = null
                        attachmentErrorFlow.value = result.reasonFa
                        showVisionModelManagementPromptFlow.value =
                            result.code == "VISION_NOT_SUPPORTED_BY_MODEL"
                    }
                }
            } finally {
                isPreparingAttachmentFlow.value = false
            }
        }
    }

    fun clearAttachmentDraft() {
        attachmentDraftFlow.value = PendingAttachmentDraft()
        attachmentStatusFlow.value = null
        attachmentErrorFlow.value = null
        showVisionModelManagementPromptFlow.value = false
    }

    fun confirmPendingToolAction() {
        viewModelScope.launch {
            orchestrator.confirmPendingToolAction()
        }
    }

    fun cancelPendingToolAction() {
        orchestrator.cancelPendingToolAction()
    }

    fun undoLastToolAction() {
        viewModelScope.launch {
            orchestrator.undoLastToolAction()
        }
    }

    fun dismissNotices() {
        orchestrator.clearNotice()
        orchestrator.dismissToolBanner()
        attachmentErrorFlow.value = null
        showVisionModelManagementPromptFlow.value = false
    }

    private data class AttachmentDraftBundle(
        val draft: PendingAttachmentDraft,
        val status: String?,
        val error: String?,
        val preparing: Boolean,
        val showVisionPrompt: Boolean
    )

    companion object {
        /**
         * Cold-start lazy factory (MEDIUM-04): defers evaluating `AppContainer` Local AI providers
         * until the user actually navigates to the Local AI chat screen.
         */
        fun lazyFactory(
            orchestratorProvider: () -> LocalAIOrchestrator,
            modelManagerProvider: () -> ModelManager,
            runtimeProvider: () -> LocalModelRuntime,
            conversationRepositoryProvider: () -> ConversationRepository,
            fileProcessorProvider: () -> LocalFileProcessor,
            visionProcessorProvider: () -> VisionProcessor,
            imageGenerationCoordinatorProvider: (() -> OfflineImageGenerationCoordinator)? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LocalAiChatViewModel(
                    orchestrator = orchestratorProvider(),
                    modelManager = modelManagerProvider(),
                    runtime = runtimeProvider(),
                    conversationRepository = conversationRepositoryProvider(),
                    fileProcessor = fileProcessorProvider(),
                    visionProcessor = visionProcessorProvider(),
                    imageGenerationCoordinator = imageGenerationCoordinatorProvider?.invoke()
                ) as T
            }
        }

        fun factory(
            orchestrator: LocalAIOrchestrator,
            modelManager: ModelManager,
            runtime: LocalModelRuntime,
            conversationRepository: ConversationRepository,
            fileProcessor: LocalFileProcessor,
            visionProcessor: VisionProcessor,
            imageGenerationCoordinator: OfflineImageGenerationCoordinator? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LocalAiChatViewModel(
                    orchestrator = orchestrator,
                    modelManager = modelManager,
                    runtime = runtime,
                    conversationRepository = conversationRepository,
                    fileProcessor = fileProcessor,
                    visionProcessor = visionProcessor,
                    imageGenerationCoordinator = imageGenerationCoordinator
                ) as T
            }
        }
    }
}
