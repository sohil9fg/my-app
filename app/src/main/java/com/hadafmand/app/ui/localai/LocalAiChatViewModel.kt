package com.hadafmand.app.ui.localai

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.localai.files.LocalFileExtractionResult
import com.hadafmand.app.core.localai.files.LocalFileProcessor
import com.hadafmand.app.core.localai.model.LocalAiModelState
import com.hadafmand.app.core.localai.model.ModelManager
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
    val isPreparingAttachment: Boolean = false
)

class LocalAiChatViewModel(
    private val orchestrator: LocalAIOrchestrator,
    private val modelManager: ModelManager,
    private val runtime: LocalModelRuntime,
    private val conversationRepository: ConversationRepository,
    private val fileProcessor: LocalFileProcessor,
    private val visionProcessor: VisionProcessor
) : ViewModel() {

    private val attachmentDraftFlow = MutableStateFlow(PendingAttachmentDraft())
    private val attachmentStatusFlow = MutableStateFlow<String?>(null)
    private val attachmentErrorFlow = MutableStateFlow<String?>(null)
    private val isPreparingAttachmentFlow = MutableStateFlow(false)

    private val attachmentBundleFlow = combine(
        attachmentDraftFlow,
        attachmentStatusFlow,
        attachmentErrorFlow,
        isPreparingAttachmentFlow
    ) { draft, status, err, preparing ->
        AttachmentDraftBundle(draft, status, err, preparing)
    }

    val uiState: StateFlow<LocalAiChatUiState> = combine(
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
            isPreparingAttachment = att.preparing
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = LocalAiChatUiState()
    )

    init {
        viewModelScope.launch {
            orchestrator.initializeSession()
        }
    }

    fun sendMessage(userText: String) {
        val currentDraft = attachmentDraftFlow.value
        attachmentDraftFlow.value = PendingAttachmentDraft()
        attachmentStatusFlow.value = null
        attachmentErrorFlow.value = null
        viewModelScope.launch {
            orchestrator.sendMessage(userText, currentDraft)
        }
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
        val currentModelState = uiState.value.modelState
        val supportsVision = currentModelState?.activeModelSupportsVision == true
        val highMemPressure = currentModelState?.capabilityReport?.hardware?.memoryPressure == MemoryPressureLevel.HIGH ||
            currentModelState?.capabilityReport?.hardware?.memoryPressure == MemoryPressureLevel.CRITICAL

        viewModelScope.launch {
            isPreparingAttachmentFlow.value = true
            attachmentErrorFlow.value = null
            attachmentStatusFlow.value = "در حال آماده‌سازی تصویر برای تحلیل محلی…"
            try {
                when (
                    val result = visionProcessor.prepareFromUri(
                        context = context,
                        uri = uri,
                        activeModelSupportsVision = supportsVision,
                        highMemoryPressure = highMemPressure
                    )
                ) {
                    is VisionPrepareResult.Ready -> {
                        attachmentDraftFlow.value = attachmentDraftFlow.value.copy(
                            visionImage = result.image
                        )
                        attachmentStatusFlow.value =
                            "تصویر «${result.image.displayName}» (${result.image.widthPx}×${result.image.heightPx}) آماده تحلیل توسط مدل چندوجهی است."
                    }
                    is VisionPrepareResult.Rejected -> {
                        attachmentStatusFlow.value = null
                        attachmentErrorFlow.value = result.reasonFa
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
    }

    private data class AttachmentDraftBundle(
        val draft: PendingAttachmentDraft,
        val status: String?,
        val error: String?,
        val preparing: Boolean
    )

    companion object {
        fun factory(
            orchestrator: LocalAIOrchestrator,
            modelManager: ModelManager,
            runtime: LocalModelRuntime,
            conversationRepository: ConversationRepository,
            fileProcessor: LocalFileProcessor,
            visionProcessor: VisionProcessor
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LocalAiChatViewModel(
                    orchestrator = orchestrator,
                    modelManager = modelManager,
                    runtime = runtime,
                    conversationRepository = conversationRepository,
                    fileProcessor = fileProcessor,
                    visionProcessor = visionProcessor
                ) as T
            }
        }
    }
}
