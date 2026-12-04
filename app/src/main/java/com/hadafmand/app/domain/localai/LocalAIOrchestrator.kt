package com.hadafmand.app.domain.localai

import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.files.ExtractedLocalFile
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.model.ModelManager
import com.hadafmand.app.core.localai.preferences.AttachmentRetentionPolicy
import com.hadafmand.app.core.localai.preferences.LocalAiPreferencesRepository
import com.hadafmand.app.core.localai.runtime.InferencePrompt
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.SessionCreateConfig
import com.hadafmand.app.core.localai.security.LocalAiCryptoException
import com.hadafmand.app.core.localai.storage.AiAttachmentKind
import com.hadafmand.app.core.localai.storage.AiAttachmentRef
import com.hadafmand.app.core.localai.storage.AiConversation
import com.hadafmand.app.core.localai.storage.AiMessage
import com.hadafmand.app.core.localai.storage.AiMessageRole
import com.hadafmand.app.core.localai.storage.AiMessageStatus
import com.hadafmand.app.core.localai.storage.ConversationDeletionReport
import com.hadafmand.app.core.localai.storage.ConversationMemoryStore
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import com.hadafmand.app.core.localai.vision.PreparedVisionImage
import com.hadafmand.app.domain.assistant.AssistantResponse
import com.hadafmand.app.domain.assistant.PendingAssistantAction
import com.hadafmand.app.domain.assistant.ValidatedUndoResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class PendingAttachmentDraft(
    val extractedFile: ExtractedLocalFile? = null,
    val visionImage: PreparedVisionImage? = null
) {
    val isEmpty: Boolean get() = extractedFile == null && visionImage == null
}

data class ExecutedToolBanner(
    val summaryFa: String,
    val auditEntryId: String?,
    val canUndo: Boolean
)

data class LocalAiChatSessionState(
    val activeConversation: AiConversation? = null,
    val isGenerating: Boolean = false,
    val streamingAssistantText: String = "",
    val pendingToolAction: PendingAssistantAction? = null,
    val lastExecutedToolBanner: ExecutedToolBanner? = null,
    val transientNoticeFa: String? = null
)

/**
 * Core offline orchestrator for Hadafmand Local AI.
 *
 * Security invariant: ZERO network imports or calls. All inference, conversation storage,
 * file text analysis, vision analysis, and tool confirmations run 100% locally.
 */
class LocalAIOrchestrator(
    private val modelManager: ModelManager,
    private val runtime: LocalModelRuntime,
    private val conversationRepository: ConversationRepository,
    private val memoryStore: ConversationMemoryStore,
    private val attachmentVault: LocalAiAttachmentVault,
    private val preferencesRepository: LocalAiPreferencesRepository,
    private val promptBuilder: PromptContextBuilder = PromptContextBuilder(),
    private val toolBridge: AuthorizedToolBridge? = null,
    private val clockUtcMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val _sessionState = MutableStateFlow(LocalAiChatSessionState())
    val sessionStateFlow: StateFlow<LocalAiChatSessionState> = _sessionState.asStateFlow()

    suspend fun initializeSession() {
        modelManager.initialize()
        val summaries = conversationRepository.loadSummaries()
        memoryStore.loadFacts()
        if (_sessionState.value.activeConversation == null) {
            val latest = summaries.firstOrNull()?.let { conversationRepository.getConversation(it.id) }
            if (latest != null) {
                _sessionState.value = _sessionState.value.copy(activeConversation = latest)
            } else {
                startNewConversation()
            }
        }
    }

    suspend fun startNewConversation(title: String = ConversationRepository.DEFAULT_TITLE_FA): AiConversation {
        runtime.resetConversationSession()
        val prefs = preferencesRepository.currentPreferences()
        val created = try {
            conversationRepository.createConversation(
                title = title,
                activeModelId = prefs.activeModelId,
                persistToDisk = prefs.saveConversationHistory
            )
        } catch (cryptoErr: LocalAiCryptoException) {
            // Preserve unreadable disk history untouched; start an ephemeral session and report honestly.
            val ephemeral = conversationRepository.createConversation(
                title = title,
                activeModelId = prefs.activeModelId,
                persistToDisk = false
            )
            _sessionState.value = LocalAiChatSessionState(
                activeConversation = ephemeral,
                transientNoticeFa = cryptoErr.message
                    ?: "تاریخچه رمزنگاری‌شده قبلی قابل خواندن نیست و بدون تأیید شما بازنویسی نشد."
            )
            return ephemeral
        }
        _sessionState.value = LocalAiChatSessionState(activeConversation = created)
        return created
    }

    suspend fun selectConversation(conversationId: String): AiConversation? {
        runtime.resetConversationSession()
        val loaded = conversationRepository.getConversation(conversationId) ?: return null
        _sessionState.value = LocalAiChatSessionState(activeConversation = loaded)
        return loaded
    }

    suspend fun renameConversation(conversationId: String, newTitle: String): AiConversation? {
        val updated = conversationRepository.renameConversation(conversationId, newTitle) ?: return null
        if (_sessionState.value.activeConversation?.id == conversationId) {
            _sessionState.value = _sessionState.value.copy(activeConversation = updated)
        }
        return updated
    }

    suspend fun deleteConversation(conversationId: String): ConversationDeletionReport {
        val prefs = preferencesRepository.currentPreferences()
        val report = conversationRepository.deleteConversation(
            conversationId = conversationId,
            attachmentPolicy = prefs.attachmentRetentionPolicy
        )
        if (_sessionState.value.activeConversation?.id == conversationId) {
            runtime.resetConversationSession()
            val next = conversationRepository.loadSummaries().firstOrNull()
                ?.let { conversationRepository.getConversation(it.id) }
            if (next != null) {
                _sessionState.value = LocalAiChatSessionState(activeConversation = next)
            } else {
                startNewConversation()
            }
        }
        return report
    }

    /**
     * Synchronized full history wipe (P1-3):
     * 1. Cancels any active generation and resets the live native runtime conversation session.
     * 2. Physically deletes encrypted conversation history on disk (respecting Setting C).
     * 3. Clears active in-memory conversation state and initializes a fresh empty session.
     */
    suspend fun clearAllConversationHistory(): Int {
        runtime.cancelActiveGeneration()
        runtime.resetConversationSession()
        val prefs = preferencesRepository.currentPreferences()
        val deletedCount = conversationRepository.clearAllConversationHistory(prefs.attachmentRetentionPolicy)
        val fresh = conversationRepository.createConversation(
            title = ConversationRepository.DEFAULT_TITLE_FA,
            activeModelId = prefs.activeModelId,
            persistToDisk = false
        )
        _sessionState.value = LocalAiChatSessionState(activeConversation = fresh)
        return deletedCount
    }

    /**
     * Synchronizes runtime session with AI memory changes (Setting B toggled, fact added/deleted,
     * or memory cleared) so stale system instructions never remain resident in the active session (P1-3).
     */
    suspend fun onMemoryConfigurationChanged() {
        runtime.resetConversationSession()
    }

    fun clearNotice() {
        _sessionState.value = _sessionState.value.copy(transientNoticeFa = null)
    }

    fun dismissToolBanner() {
        _sessionState.value = _sessionState.value.copy(lastExecutedToolBanner = null)
    }

    fun cancelPendingToolAction() {
        _sessionState.value = _sessionState.value.copy(
            pendingToolAction = null,
            transientNoticeFa = "عملیات پیشنهادی توسط شما لغو شد و هیچ تغییری در داده‌های برنامه ایجاد نشد."
        )
    }

    suspend fun confirmPendingToolAction() {
        val pending = _sessionState.value.pendingToolAction ?: return
        val bridge = toolBridge ?: return
        _sessionState.value = _sessionState.value.copy(pendingToolAction = null)
        val result = runCatching { bridge.confirmAndExecute(pending) }.getOrElse { err ->
            AssistantResponse.RejectedByGuardrail(err.message ?: "اجرای عملیات ناموفق بود.")
        }
        when (result) {
            is AssistantResponse.ExecutedSuccess -> {
                appendAssistantNotice(result.summaryFa)
                _sessionState.value = _sessionState.value.copy(
                    lastExecutedToolBanner = ExecutedToolBanner(
                        summaryFa = result.summaryFa,
                        auditEntryId = result.auditEntryId,
                        canUndo = result.canUndo
                    )
                )
            }
            is AssistantResponse.RejectedByGuardrail -> {
                appendAssistantNotice(result.reasonFa)
            }
            is AssistantResponse.ReadOnlyAnswer -> {
                appendAssistantNotice(result.answerFa)
            }
            is AssistantResponse.ClarificationNeeded -> {
                appendAssistantNotice(result.questionFa)
            }
            is AssistantResponse.ConfirmationRequired -> {
                _sessionState.value = _sessionState.value.copy(pendingToolAction = result.pendingAction)
            }
        }
    }

    suspend fun undoLastToolAction(): ValidatedUndoResult? {
        val auditId = _sessionState.value.lastExecutedToolBanner?.auditEntryId ?: return null
        val bridge = toolBridge ?: return null
        val undoResult = bridge.undoExecutedAction(auditId)
        val msg = when (undoResult) {
            is ValidatedUndoResult.Undone -> undoResult.messageFa
            is ValidatedUndoResult.ConflictDetected -> undoResult.reasonFa
            is ValidatedUndoResult.NotUndoable -> undoResult.reasonFa
        }
        _sessionState.value = _sessionState.value.copy(
            lastExecutedToolBanner = null,
            transientNoticeFa = msg
        )
        appendAssistantNotice(msg)
        return undoResult
    }

    fun stopActiveGeneration() {
        runtime.cancelActiveGeneration()
    }

    /**
     * Sends a user message (text + optional extracted file + optional prepared vision image).
     * Runs 100% offline.
     */
    suspend fun sendMessage(
        rawUserText: String,
        draft: PendingAttachmentDraft = PendingAttachmentDraft()
    ) {
        if (_sessionState.value.isGenerating) return
        val trimmedText = rawUserText.trim()
        if (trimmedText.isBlank() && draft.isEmpty) return

        val prefs = preferencesRepository.currentPreferences()
        val currentConv = _sessionState.value.activeConversation ?: startNewConversation()

        // 1. Check Authorized Tool Bridge first for direct user app-data commands (never on untrusted files)
        if (toolBridge != null && draft.isEmpty) {
            when (val toolOutcome = toolBridge.evaluateDirectUserPrompt(trimmedText, hasAttachedFileOrImage = false)) {
                is ToolBridgeOutcome.RequiresUserConfirmation -> {
                    val withUser = appendUserMessage(currentConv, trimmedText, emptyList(), prefs.saveConversationHistory)
                    _sessionState.value = _sessionState.value.copy(
                        activeConversation = withUser,
                        pendingToolAction = toolOutcome.pendingAction
                    )
                    return
                }
                is ToolBridgeOutcome.RejectedBySecurity -> {
                    val withUser = appendUserMessage(currentConv, trimmedText, emptyList(), prefs.saveConversationHistory)
                    appendAssistantMessageTo(withUser, toolOutcome.reasonFa, AiMessageStatus.COMPLETED, null, prefs.saveConversationHistory)
                    return
                }
                is ToolBridgeOutcome.NeedsClarification -> {
                    val withUser = appendUserMessage(currentConv, trimmedText, emptyList(), prefs.saveConversationHistory)
                    appendAssistantMessageTo(withUser, toolOutcome.questionFa, AiMessageStatus.COMPLETED, null, prefs.saveConversationHistory)
                    return
                }
                is ToolBridgeOutcome.ReadOnlyEducationalAnswer -> {
                    val withUser = appendUserMessage(currentConv, trimmedText, emptyList(), prefs.saveConversationHistory)
                    appendAssistantMessageTo(withUser, toolOutcome.answerFa, AiMessageStatus.COMPLETED, null, prefs.saveConversationHistory)
                    return
                }
                ToolBridgeOutcome.RouteToLocalModel -> Unit
            }
        }

        // 2. Resolve active local model
        val activeModelPair = modelManager.resolveActiveModelFile()
        if (activeModelPair == null) {
            _sessionState.value = _sessionState.value.copy(
                transientNoticeFa = "هیچ مدل محلی نصب و فعال نیست. از بخش «مدیریت مدل‌های محلی» یک مدل سازگار دانلود یا وارد کنید."
            )
            return
        }
        val (activeRecord, modelFile) = activeModelPair

        // 3. Enforce strict Vision capability boundary
        if (draft.visionImage != null && !activeRecord.supportsVision) {
            _sessionState.value = _sessionState.value.copy(
                transientNoticeFa = "مدل فعال فعلی (${activeRecord.displayNameFa}) فقط متنی است و از تحلیل تصویر پشتیبانی نمی‌کند."
            )
            return
        }

        // 4. Persist attachments per Setting C (AttachmentRetentionPolicy)
        val attachmentRefs = mutableListOf<AiAttachmentRef>()
        val keepInVault = prefs.attachmentRetentionPolicy != AttachmentRetentionPolicy.DELETE_AFTER_SEND

        draft.extractedFile?.let { doc ->
            val attId = UUID.randomUUID().toString()
            val vaultPath = if (keepInVault && prefs.saveConversationHistory) {
                attachmentVault.storeEncryptedAttachment(attId, doc.extractedText.toByteArray(Charsets.UTF_8))
            } else {
                null
            }
            attachmentRefs += AiAttachmentRef(
                id = attId,
                kind = AiAttachmentKind.DOCUMENT_TEXT,
                displayName = doc.displayName,
                mimeType = doc.mimeType,
                sizeBytes = doc.originalSizeBytes,
                vaultRelativePath = vaultPath,
                extractedPreview = doc.previewSnippet,
                wasTruncated = doc.wasTruncated
            )
        }

        draft.visionImage?.let { img ->
            val attId = UUID.randomUUID().toString()
            val vaultPath = if (keepInVault && prefs.saveConversationHistory) {
                attachmentVault.storeEncryptedAttachment(attId, img.jpegBytes)
            } else {
                null
            }
            attachmentRefs += AiAttachmentRef(
                id = attId,
                kind = AiAttachmentKind.IMAGE_VISION,
                displayName = img.displayName,
                mimeType = img.mimeType,
                sizeBytes = img.originalSizeBytes,
                vaultRelativePath = vaultPath,
                extractedPreview = "${img.widthPx}×${img.heightPx}"
            )
        }

        // 5. Build prompt & seed history BEFORE adding the new user turn
        val memoryFacts = if (prefs.aiConversationalMemoryEnabled) memoryStore.loadFacts() else emptyList()
        val systemInstruction = promptBuilder.buildSystemInstruction(
            memoryEnabled = prefs.aiConversationalMemoryEnabled,
            memoryFacts = memoryFacts,
            supportsVision = activeRecord.supportsVision
        )
        val seedHistory = promptBuilder.buildSeedHistory(
            messages = currentConv.messages,
            turnLimit = prefs.contextTurnLimit
        )
        val finalPromptText = promptBuilder.buildUserTurnPrompt(
            userText = trimmedText,
            extractedDocument = draft.extractedFile
        ).ifBlank { "این تصویر را بررسی کن و به فارسی توضیح بده." }

        val userDisplayText = trimmedText.ifBlank {
            when {
                draft.visionImage != null -> "تحلیل تصویر: ${draft.visionImage.displayName}"
                draft.extractedFile != null -> "تحلیل فایل: ${draft.extractedFile.displayName}"
                else -> ""
            }
        }

        val updatedWithUser = appendUserMessage(
            conversation = currentConv,
            text = userDisplayText,
            attachments = attachmentRefs,
            persist = prefs.saveConversationHistory,
            activeModelId = activeRecord.modelId
        )

        _sessionState.value = _sessionState.value.copy(
            activeConversation = updatedWithUser,
            isGenerating = true,
            streamingAssistantText = "",
            transientNoticeFa = null
        )

        val accumulated = StringBuilder()
        try {
            val sessionConfig = SessionCreateConfig(
                conversationId = updatedWithUser.id,
                systemInstruction = systemInstruction,
                initialHistory = seedHistory
            )
            runtime.generateStream(
                record = activeRecord,
                modelFile = modelFile,
                acceleratorPreference = prefs.acceleratorPreference,
                sessionConfig = sessionConfig,
                prompt = InferencePrompt(
                    text = finalPromptText,
                    imageBytes = draft.visionImage?.jpegBytes
                )
            ).collect { chunk ->
                accumulated.append(chunk)
                _sessionState.value = _sessionState.value.copy(
                    streamingAssistantText = accumulated.toString()
                )
            }

            val finalText = accumulated.toString().trim().ifBlank {
                "پاسخی از مدل محلی تولید نشد؛ لطفاً پرسش را دقیق‌تر بیان کنید."
            }
            appendAssistantMessageTo(
                conversation = updatedWithUser,
                text = finalText,
                status = AiMessageStatus.COMPLETED,
                modelId = activeRecord.modelId,
                persist = prefs.saveConversationHistory
            )
        } catch (ce: CancellationException) {
            val partial = accumulated.toString().trim()
            val cancelledText = if (partial.isNotBlank()) {
                "$partial\n\n[تولید پاسخ متوقف شد]"
            } else {
                "تولید پاسخ توسط شما متوقف شد."
            }
            appendAssistantMessageTo(
                conversation = updatedWithUser,
                text = cancelledText,
                status = AiMessageStatus.CANCELLED,
                modelId = activeRecord.modelId,
                persist = prefs.saveConversationHistory
            )
        } catch (t: Throwable) {
            LocalAiSafeLogger.error("LocalAIOrchestrator", "send_message_failed", t)
            val errMsg = t.message ?: "خطا در اجرای مدل محلی."
            appendAssistantMessageTo(
                conversation = updatedWithUser,
                text = "خطا در دریافت پاسخ محلی: $errMsg",
                status = AiMessageStatus.FAILED,
                modelId = activeRecord.modelId,
                persist = prefs.saveConversationHistory,
                errorDetailFa = errMsg
            )
        } finally {
            _sessionState.value = _sessionState.value.copy(
                isGenerating = false,
                streamingAssistantText = ""
            )
        }
    }

    suspend fun retryLastUserMessage() {
        val conv = _sessionState.value.activeConversation ?: return
        val lastUser = conv.messages.lastOrNull { it.role == AiMessageRole.USER } ?: return
        // Remove trailing failed/cancelled assistant message before retrying
        val trimmedMessages = if (conv.messages.lastOrNull()?.role == AiMessageRole.ASSISTANT) {
            conv.messages.dropLast(1)
        } else {
            conv.messages
        }
        val withoutLastUser = trimmedMessages.dropLastWhile { it.id == lastUser.id }
        val prefs = preferencesRepository.currentPreferences()
        val resetConv = conv.copy(messages = withoutLastUser, updatedAtUtcMillis = clockUtcMillis())
        conversationRepository.saveConversation(resetConv, persistToDisk = prefs.saveConversationHistory)
        runtime.resetConversationSession()
        _sessionState.value = _sessionState.value.copy(activeConversation = resetConv)
        sendMessage(lastUser.content)
    }

    private suspend fun appendUserMessage(
        conversation: AiConversation,
        text: String,
        attachments: List<AiAttachmentRef>,
        persist: Boolean,
        activeModelId: String? = conversation.activeModelId
    ): AiConversation {
        val now = clockUtcMillis()
        val userMessage = AiMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conversation.id,
            role = AiMessageRole.USER,
            content = text,
            createdAtUtcMillis = now,
            status = AiMessageStatus.COMPLETED,
            attachments = attachments
        )
        val autoTitle = if (conversation.messages.isEmpty() && conversation.title == ConversationRepository.DEFAULT_TITLE_FA) {
            text.replace('\n', ' ').trim().take(42).ifBlank { ConversationRepository.DEFAULT_TITLE_FA }
        } else {
            conversation.title
        }
        val updated = conversation.copy(
            title = autoTitle,
            updatedAtUtcMillis = now,
            activeModelId = activeModelId,
            messages = conversation.messages + userMessage
        )
        conversationRepository.saveConversation(updated, persistToDisk = persist)
        return updated
    }

    private suspend fun appendAssistantMessageTo(
        conversation: AiConversation,
        text: String,
        status: AiMessageStatus,
        modelId: String?,
        persist: Boolean,
        errorDetailFa: String? = null
    ) {
        val now = clockUtcMillis()
        val assistantMsg = AiMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conversation.id,
            role = AiMessageRole.ASSISTANT,
            content = text,
            createdAtUtcMillis = now,
            status = status,
            modelIdUsed = modelId,
            errorDetailFa = errorDetailFa
        )
        val updated = conversation.copy(
            updatedAtUtcMillis = now,
            activeModelId = modelId ?: conversation.activeModelId,
            messages = conversation.messages + assistantMsg
        )
        conversationRepository.saveConversation(updated, persistToDisk = persist)
        _sessionState.value = _sessionState.value.copy(activeConversation = updated)
    }

    private suspend fun appendAssistantNotice(text: String) {
        val conv = _sessionState.value.activeConversation ?: return
        val prefs = preferencesRepository.currentPreferences()
        appendAssistantMessageTo(
            conversation = conv,
            text = text,
            status = AiMessageStatus.COMPLETED,
            modelId = null,
            persist = prefs.saveConversationHistory
        )
    }
}
