package com.hadafmand.app.core.localai.storage

enum class AiMessageRole {
    USER,
    ASSISTANT,
    SYSTEM_NOTICE
}

enum class AiMessageStatus {
    COMPLETED,
    STREAMING,
    CANCELLED,
    FAILED
}

enum class AiAttachmentKind {
    DOCUMENT_TEXT,
    IMAGE_VISION
}

data class AiAttachmentRef(
    val id: String,
    val kind: AiAttachmentKind,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val vaultRelativePath: String? = null,
    val extractedPreview: String? = null,
    val wasTruncated: Boolean = false
)

data class AiMessage(
    val id: String,
    val conversationId: String,
    val role: AiMessageRole,
    val content: String,
    val createdAtUtcMillis: Long,
    val status: AiMessageStatus = AiMessageStatus.COMPLETED,
    val modelIdUsed: String? = null,
    val attachments: List<AiAttachmentRef> = emptyList(),
    val errorDetailFa: String? = null
)

data class AiConversationSummary(
    val id: String,
    val title: String,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val messageCount: Int,
    val lastPreview: String,
    val activeModelId: String? = null
)

data class AiConversation(
    val id: String,
    val title: String,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val activeModelId: String? = null,
    val messages: List<AiMessage> = emptyList()
) {
    fun toSummary(): AiConversationSummary {
        val last = messages.lastOrNull()
        val preview = last?.content?.replace('\n', ' ')?.trim()?.take(90).orEmpty()
        return AiConversationSummary(
            id = id,
            title = title,
            createdAtUtcMillis = createdAtUtcMillis,
            updatedAtUtcMillis = updatedAtUtcMillis,
            messageCount = messages.size,
            lastPreview = preview,
            activeModelId = activeModelId
        )
    }
}

data class ConversationDeletionReport(
    val conversationId: String,
    val conversationFileDeleted: Boolean,
    val attachmentsDeletedCount: Int,
    val attachmentsRetainedByPolicy: Boolean
)

/**
 * Explicitly separated long-term AI conversational memory fact (Setting B).
 * Never silently promoted from arbitrary chat messages; strictly user-controlled and clearable.
 */
data class AiMemoryFact(
    val id: String,
    val categoryFa: String,
    val factText: String,
    val createdAtUtcMillis: Long
)
