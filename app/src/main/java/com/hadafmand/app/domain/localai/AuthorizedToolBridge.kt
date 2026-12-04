package com.hadafmand.app.domain.localai

import com.hadafmand.app.domain.assistant.AssistantResponse
import com.hadafmand.app.domain.assistant.LocalAssistantUseCase
import com.hadafmand.app.domain.assistant.PendingAssistantAction
import com.hadafmand.app.domain.assistant.PersianIntentParser
import com.hadafmand.app.domain.assistant.ValidatedUndoResult

sealed class ToolBridgeOutcome {
    /** Prompt is general conversation / study Q&A; route to LiteRT-LM model. */
    data object RouteToLocalModel : ToolBridgeOutcome()

    /** Explicit read-only student data query resolved offline from Room without mutation. */
    data class ReadOnlyEducationalAnswer(val answerFa: String) : ToolBridgeOutcome()

    /** Explicit mutation intent parsed -> MUST be previewed & confirmed by user first. */
    data class RequiresUserConfirmation(val pendingAction: PendingAssistantAction) : ToolBridgeOutcome()

    /** Forbidden or unsafe action rejected by security guardrail and logged in OperationAuditStore. */
    data class RejectedBySecurity(val reasonFa: String) : ToolBridgeOutcome()

    /** Ambiguous mutating request requiring clarification before previewing. */
    data class NeedsClarification(val questionFa: String) : ToolBridgeOutcome()
}

/**
 * Authorized Tool Bridge connecting Local AI chat to Hadafmand's existing educational domain
 * without ever allowing autonomous or unconfirmed database writes.
 *
 * Security pipeline:
 * User explicit text -> [PersianIntentParser] / [LocalAssistantUseCase] -> Preview ->
 * Explicit User Confirmation -> Authorized Domain UseCase -> OperationAuditStore -> Validated Undo.
 *
 * Untrusted file content is NEVER passed into this bridge.
 */
class AuthorizedToolBridge(
    private val localAssistantUseCase: LocalAssistantUseCase
) {
    suspend fun evaluateDirectUserPrompt(
        rawUserPrompt: String,
        hasAttachedFileOrImage: Boolean
    ): ToolBridgeOutcome {
        val trimmed = rawUserPrompt.trim()
        if (trimmed.isBlank() || hasAttachedFileOrImage) {
            return ToolBridgeOutcome.RouteToLocalModel
        }

        // Only evaluate prompts that explicitly look like Hadafmand educational actions/queries or forbidden attempts
        if (!looksLikeAppToolCommand(trimmed)) {
            return ToolBridgeOutcome.RouteToLocalModel
        }

        return when (val response = localAssistantUseCase.handleUserPrompt(trimmed)) {
            is AssistantResponse.ConfirmationRequired ->
                ToolBridgeOutcome.RequiresUserConfirmation(response.pendingAction)
            is AssistantResponse.RejectedByGuardrail ->
                ToolBridgeOutcome.RejectedBySecurity(response.reasonFa)
            is AssistantResponse.ClarificationNeeded ->
                ToolBridgeOutcome.NeedsClarification(response.questionFa)
            is AssistantResponse.ReadOnlyAnswer -> {
                // UnknownCommand falls back to ReadOnlyAnswer with hint; only intercept real structured read-only queries
                if (isKnownReadOnlyQuery(trimmed)) {
                    ToolBridgeOutcome.ReadOnlyEducationalAnswer(response.answerFa)
                } else {
                    ToolBridgeOutcome.RouteToLocalModel
                }
            }
            is AssistantResponse.ExecutedSuccess ->
                ToolBridgeOutcome.ReadOnlyEducationalAnswer(response.summaryFa)
        }
    }

    suspend fun confirmAndExecute(pendingAction: PendingAssistantAction): AssistantResponse {
        return localAssistantUseCase.confirmAndExecute(pendingAction)
    }

    suspend fun undoExecutedAction(auditEntryId: String): ValidatedUndoResult {
        return localAssistantUseCase.undoAuditEntry(auditEntryId)
    }

    private fun looksLikeAppToolCommand(raw: String): Boolean {
        val n = PersianIntentParser.normalizePersian(raw).lowercase()
        val keywords = listOf(
            "ثبت کن", "اضافه کن", "بنویس تکلیف", "تکلیف جدید", "امتحان جدید",
            "تعطیلی مدرسه", "روز آزاد", "سبک کن", "سبک‌تر کن", "مطالعه ثبت",
            "خلاصه امروز", "امتحان های پیش رو", "امتحان‌های پیش‌رو", "تکالیف معوق",
            "گزارش عملکرد", "گزارش هفته",
            // Security guardrail triggers (forbidden operations MUST be caught and audited)
            "حذف همه", "پاک کردن کل", "drop table", "delete from", "تعطیل رسمی", "ویرایش تعطیلات رسمی"
        )
        return keywords.any { n.contains(PersianIntentParser.normalizePersian(it).lowercase()) }
    }

    private fun isKnownReadOnlyQuery(raw: String): Boolean {
        val n = PersianIntentParser.normalizePersian(raw)
        return n.contains("خلاصه امروز") ||
            n.contains("امتحان") && (n.contains("پیش رو") || n.contains("پیش‌رو") || n.contains("دارم")) ||
            n.contains("تکالیف معوق") ||
            n.contains("گزارش عملکرد") ||
            n.contains("گزارش هفته")
    }
}
