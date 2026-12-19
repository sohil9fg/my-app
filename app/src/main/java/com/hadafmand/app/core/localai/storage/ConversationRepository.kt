package com.hadafmand.app.core.localai.storage

import android.content.Context
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.preferences.AttachmentRetentionPolicy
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
import java.util.UUID

/**
 * Encrypted app-private repository for local AI conversations and messages (`filesDir/local_ai/conversations/`).
 *
 * Security & Architecture invariants:
 * - Room Schema v1 is NEVER touched; all Local AI data stays isolated in Keystore-backed AES-256-GCM files.
 * - DataStore NEVER stores chat messages or extracted document contents.
 * - Deletion is physically verified and respects Setting C (`AttachmentRetentionPolicy`) transparently.
 * - Never silently overwrites unreadable encrypted files on Keystore outage or authentication failure.
 */
class ConversationRepository(
    rootDir: File,
    private val cryptoProvider: LocalAiCryptoProvider,
    private val attachmentVault: LocalAiAttachmentVault,
    private val clockUtcMillis: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        context: Context,
        cryptoProvider: LocalAiCryptoProvider,
        attachmentVault: LocalAiAttachmentVault
    ) : this(
        rootDir = File(context.applicationContext.filesDir, "local_ai"),
        cryptoProvider = cryptoProvider,
        attachmentVault = attachmentVault
    )

    val conversationsDir: File = File(rootDir, "conversations").apply { mkdirs() }
    val indexFile: File = File(conversationsDir, "conversations_index_v1.enc")
    private val mutex = Mutex()

    private val _summaries = MutableStateFlow<List<AiConversationSummary>>(emptyList())
    val summariesFlow: StateFlow<List<AiConversationSummary>> = _summaries.asStateFlow()

    private val _storeHealth = MutableStateFlow<EncryptedStoreHealth>(EncryptedStoreHealth.Healthy)
    val storeHealthFlow: StateFlow<EncryptedStoreHealth> = _storeHealth.asStateFlow()

    suspend fun loadSummaries(): List<AiConversationSummary> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val loaded = try {
                readIndexOrThrowLocked().sortedByDescending { it.updatedAtUtcMillis }
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                return@withContext emptyList()
            }
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _summaries.value = loaded
            loaded
        }
    }

    suspend fun createConversation(
        title: String = DEFAULT_TITLE_FA,
        activeModelId: String? = null,
        persistToDisk: Boolean = true
    ): AiConversation = mutex.withLock {
        withContext(Dispatchers.IO) {
            val now = clockUtcMillis()
            val conversation = AiConversation(
                id = UUID.randomUUID().toString(),
                title = title.trim().ifBlank { DEFAULT_TITLE_FA }.take(80),
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now,
                activeModelId = activeModelId,
                messages = emptyList()
            )
            if (persistToDisk) {
                val existingIndex = try {
                    readIndexOrThrowLocked()
                } catch (e: LocalAiCryptoException) {
                    recordCryptoError(e)
                    // NEVER silently overwrite an existing unreadable encrypted index.
                    throw e
                }
                writeConversationLocked(conversation)
                val updatedIndex = (existingIndex.filterNot { it.id == conversation.id } + conversation.toSummary())
                    .sortedByDescending { it.updatedAtUtcMillis }
                writeIndexLocked(updatedIndex)
                _storeHealth.value = EncryptedStoreHealth.Healthy
                _summaries.value = updatedIndex
            }
            conversation
        }
    }

    suspend fun getConversation(conversationId: String): AiConversation? = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val conv = readConversationOrThrowLocked(conversationId)
                _storeHealth.value = EncryptedStoreHealth.Healthy
                conv
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                null
            }
        }
    }

    suspend fun saveConversation(conversation: AiConversation, persistToDisk: Boolean = true) = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!persistToDisk) return@withContext
            val existingIndex = try {
                readIndexOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                throw e
            }
            writeConversationLocked(conversation)
            val updatedIndex = (existingIndex.filterNot { it.id == conversation.id } + conversation.toSummary())
                .sortedByDescending { it.updatedAtUtcMillis }
            writeIndexLocked(updatedIndex)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _summaries.value = updatedIndex
        }
    }

    suspend fun renameConversation(conversationId: String, newTitle: String): AiConversation? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val cleaned = newTitle.trim().take(80)
            if (cleaned.isBlank()) return@withContext null
            val existing = try {
                readConversationOrThrowLocked(conversationId) ?: return@withContext null
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                throw e
            }
            val existingIndex = try {
                readIndexOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                throw e
            }
            val updated = existing.copy(
                title = cleaned,
                updatedAtUtcMillis = clockUtcMillis()
            )
            writeConversationLocked(updated)
            val updatedIndex = (existingIndex.filterNot { it.id == conversationId } + updated.toSummary())
                .sortedByDescending { it.updatedAtUtcMillis }
            writeIndexLocked(updatedIndex)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _summaries.value = updatedIndex
            updated
        }
    }

    suspend fun deleteConversation(
        conversationId: String,
        attachmentPolicy: AttachmentRetentionPolicy
    ): ConversationDeletionReport = mutex.withLock {
        withContext(Dispatchers.IO) {
            val existing = runCatching { readConversationOrThrowLocked(conversationId) }.getOrNull()
            var deletedAttachments = 0
            var retainedByPolicy = false

            if (existing != null) {
                val paths = existing.messages
                    .flatMap { it.attachments }
                    .mapNotNull { it.vaultRelativePath }
                    .distinct()
                if (paths.isNotEmpty()) {
                    if (attachmentPolicy == AttachmentRetentionPolicy.MANUAL_ONLY) {
                        retainedByPolicy = true
                    } else {
                        paths.forEach { path ->
                            if (attachmentVault.deleteAttachment(path)) {
                                deletedAttachments++
                            }
                        }
                    }
                }
            }

            val convFile = conversationFile(conversationId)
            val fileDeleted = LocalAiAtomicFileIo.deleteAndVerify(convFile)
            val remainingIndex = try {
                readIndexOrThrowLocked().filterNot { it.id == conversationId }
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                throw e
            }
            writeIndexLocked(remainingIndex)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _summaries.value = remainingIndex

            LocalAiSafeLogger.info(
                component = "ConversationRepository",
                event = "conversation_deleted",
                metadata = mapOf(
                    "fileDeleted" to fileDeleted,
                    "attachmentsDeleted" to deletedAttachments,
                    "retainedByPolicy" to retainedByPolicy
                )
            )
            ConversationDeletionReport(
                conversationId = conversationId,
                conversationFileDeleted = fileDeleted,
                attachmentsDeletedCount = deletedAttachments,
                attachmentsRetainedByPolicy = retainedByPolicy
            )
        }
    }

    /**
     * Explicit user-initiated full history wipe (also acts as a safe recovery reset if
     * encrypted history files were previously unrecoverable).
     */
    suspend fun clearAllConversationHistory(
        attachmentPolicy: AttachmentRetentionPolicy
    ): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val existingIds = runCatching { readIndexOrThrowLocked().map { it.id } }.getOrDefault(emptyList())
            var deletedConversations = 0
            for (id in existingIds) {
                val conv = runCatching { readConversationOrThrowLocked(id) }.getOrNull()
                if (conv != null && attachmentPolicy != AttachmentRetentionPolicy.MANUAL_ONLY) {
                    conv.messages.flatMap { it.attachments }
                        .mapNotNull { it.vaultRelativePath }
                        .distinct()
                        .forEach { attachmentVault.deleteAttachment(it) }
                }
                if (LocalAiAtomicFileIo.deleteAndVerify(conversationFile(id))) {
                    deletedConversations++
                }
            }
            // Sweep any leftover conv_*.enc files (including unrecoverable ones on explicit user clear)
            conversationsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("conv_") && f.name.endsWith(".enc")) {
                    if (LocalAiAtomicFileIo.deleteAndVerify(f)) deletedConversations++
                }
            }
            LocalAiAtomicFileIo.deleteAndVerify(indexFile)
            runCatching { writeIndexLocked(emptyList()) }
            _summaries.value = emptyList()
            _storeHealth.value = EncryptedStoreHealth.Healthy
            LocalAiSafeLogger.info(
                component = "ConversationRepository",
                event = "all_history_cleared",
                metadata = mapOf("deletedConversations" to deletedConversations)
            )
            deletedConversations
        }
    }

    fun conversationFile(conversationId: String): File {
        val safeId = conversationId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
        return File(conversationsDir, "conv_${safeId}_v1.enc")
    }

    /**
     * Collects all attachment vault filenames referenced by persisted conversations.
     * Fail-closed: returns `null` if the index or any conversation file cannot be decrypted so
     * orphan garbage collection NEVER deletes attachments belonging to temporarily unreadable chats.
     */
    suspend fun collectAllReferencedAttachmentPaths(): Set<String>? = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val summaries = readIndexOrThrowLocked()
                val referenced = mutableSetOf<String>()
                for (summary in summaries) {
                    val conv = readConversationOrThrowLocked(summary.id) ?: continue
                    conv.messages.forEach { msg ->
                        msg.attachments.mapNotNull { it.vaultRelativePath }.forEach { referenced += it }
                    }
                }
                referenced
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                null
            }
        }
    }

    fun migrationTargets(): List<Pair<File, ByteArray>> = buildList {
        if (indexFile.exists()) add(indexFile to INDEX_AAD)
        conversationsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("conv_") && file.name.endsWith("_v1.enc")) {
                val id = file.name.removePrefix("conv_").removeSuffix("_v1.enc")
                add(file to conversationAad(id))
            }
        }
    }

    private fun readIndexOrThrowLocked(): List<AiConversationSummary> {
        val plain = LocalAiAtomicFileIo.readEncryptedOrNull(
            targetFile = indexFile,
            associatedData = INDEX_AAD,
            cryptoProvider = cryptoProvider
        ) ?: return emptyList()

        return try {
            val root = JSONObject(String(plain, Charsets.UTF_8))
            val arr = root.optJSONArray("conversations") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        AiConversationSummary(
                            id = o.getString("id"),
                            title = o.getString("title"),
                            createdAtUtcMillis = o.getLong("createdAtUtcMillis"),
                            updatedAtUtcMillis = o.getLong("updatedAtUtcMillis"),
                            messageCount = o.optInt("messageCount", 0),
                            lastPreview = o.optString("lastPreview", ""),
                            activeModelId = o.optString("activeModelId", "").ifBlank { null }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ConversationRepository", "index_json_corrupted", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                message = "فایل فهرست مکالمات آسیب دیده است و برای جلوگیری از پاک شدن ناخواسته، بازنویسی نشد.",
                cause = e
            )
        }
    }

    private fun writeIndexLocked(summaries: List<AiConversationSummary>) {
        val arr = JSONArray()
        summaries.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("createdAtUtcMillis", s.createdAtUtcMillis)
                    put("updatedAtUtcMillis", s.updatedAtUtcMillis)
                    put("messageCount", s.messageCount)
                    put("lastPreview", s.lastPreview)
                    put("activeModelId", s.activeModelId ?: "")
                }
            )
        }
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("conversations", arr)
        }.toString().toByteArray(Charsets.UTF_8)

        LocalAiAtomicFileIo.writeEncryptedAtomically(
            targetFile = indexFile,
            plaintext = payload,
            associatedData = INDEX_AAD,
            cryptoProvider = cryptoProvider
        )
    }

    private fun readConversationOrThrowLocked(conversationId: String): AiConversation? {
        val file = conversationFile(conversationId)
        val plain = LocalAiAtomicFileIo.readEncryptedOrNull(
            targetFile = file,
            associatedData = conversationAad(conversationId),
            cryptoProvider = cryptoProvider
        ) ?: return null

        return try {
            val root = JSONObject(String(plain, Charsets.UTF_8))
            val msgsArr = root.optJSONArray("messages") ?: JSONArray()
            val messages = buildList {
                for (i in 0 until msgsArr.length()) {
                    val m = msgsArr.getJSONObject(i)
                    val attArr = m.optJSONArray("attachments") ?: JSONArray()
                    val attachments = buildList {
                        for (j in 0 until attArr.length()) {
                            val a = attArr.getJSONObject(j)
                            add(
                                AiAttachmentRef(
                                    id = a.getString("id"),
                                    kind = runCatching { AiAttachmentKind.valueOf(a.getString("kind")) }
                                        .getOrDefault(AiAttachmentKind.DOCUMENT_TEXT),
                                    displayName = a.getString("displayName"),
                                    mimeType = a.getString("mimeType"),
                                    sizeBytes = a.optLong("sizeBytes", 0L),
                                    vaultRelativePath = a.optString("vaultRelativePath", "").ifBlank { null },
                                    extractedPreview = a.optString("extractedPreview", "").ifBlank { null },
                                    wasTruncated = a.optBoolean("wasTruncated", false)
                                )
                            )
                        }
                    }
                    add(
                        AiMessage(
                            id = m.getString("id"),
                            conversationId = conversationId,
                            role = runCatching { AiMessageRole.valueOf(m.getString("role")) }
                                .getOrDefault(AiMessageRole.USER),
                            content = m.getString("content"),
                            createdAtUtcMillis = m.getLong("createdAtUtcMillis"),
                            status = runCatching { AiMessageStatus.valueOf(m.optString("status", AiMessageStatus.COMPLETED.name)) }
                                .getOrDefault(AiMessageStatus.COMPLETED),
                            modelIdUsed = m.optString("modelIdUsed", "").ifBlank { null },
                            attachments = attachments,
                            errorDetailFa = m.optString("errorDetailFa", "").ifBlank { null }
                        )
                    )
                }
            }
            AiConversation(
                id = root.getString("id"),
                title = root.getString("title"),
                createdAtUtcMillis = root.getLong("createdAtUtcMillis"),
                updatedAtUtcMillis = root.getLong("updatedAtUtcMillis"),
                activeModelId = root.optString("activeModelId", "").ifBlank { null },
                messages = messages
            )
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ConversationRepository", "conversation_json_corrupted", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                message = "فایل مکالمه رمزنگاری‌شده آسیب دیده است و قابل بازیابی نیست.",
                cause = e
            )
        }
    }

    private fun writeConversationLocked(conversation: AiConversation) {
        val msgsArr = JSONArray()
        conversation.messages.forEach { msg ->
            val attArr = JSONArray()
            msg.attachments.forEach { a ->
                attArr.put(
                    JSONObject().apply {
                        put("id", a.id)
                        put("kind", a.kind.name)
                        put("displayName", a.displayName)
                        put("mimeType", a.mimeType)
                        put("sizeBytes", a.sizeBytes)
                        put("vaultRelativePath", a.vaultRelativePath ?: "")
                        put("extractedPreview", a.extractedPreview ?: "")
                        put("wasTruncated", a.wasTruncated)
                    }
                )
            }
            msgsArr.put(
                JSONObject().apply {
                    put("id", msg.id)
                    put("role", msg.role.name)
                    put("content", msg.content)
                    put("createdAtUtcMillis", msg.createdAtUtcMillis)
                    put("status", msg.status.name)
                    put("modelIdUsed", msg.modelIdUsed ?: "")
                    put("attachments", attArr)
                    put("errorDetailFa", msg.errorDetailFa ?: "")
                }
            )
        }
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("id", conversation.id)
            put("title", conversation.title)
            put("createdAtUtcMillis", conversation.createdAtUtcMillis)
            put("updatedAtUtcMillis", conversation.updatedAtUtcMillis)
            put("activeModelId", conversation.activeModelId ?: "")
            put("messages", msgsArr)
        }.toString().toByteArray(Charsets.UTF_8)

        LocalAiAtomicFileIo.writeEncryptedAtomically(
            targetFile = conversationFile(conversation.id),
            plaintext = payload,
            associatedData = conversationAad(conversation.id),
            cryptoProvider = cryptoProvider
        )
    }

    private fun recordCryptoError(error: LocalAiCryptoException) {
        LocalAiSafeLogger.error("ConversationRepository", "conversation_crypto_error", error)
        _storeHealth.value = when (error.code) {
            LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE ->
                EncryptedStoreHealth.KeystoreUnavailable(error.message ?: "AndroidKeyStore در دسترس نیست.")
            else ->
                EncryptedStoreHealth.UnrecoverableData(
                    error.message ?: "تاریخچه رمزنگاری‌شده مکالمات قابل بازیابی نیست و برای حفظ داده بازنویسی نشد."
                )
        }
    }

    fun conversationAad(conversationId: String): ByteArray =
        "hadafmand_local_ai_conv_v1:$conversationId".toByteArray(Charsets.UTF_8)

    companion object {
        const val DEFAULT_TITLE_FA = "گفت‌وگوی جدید"
        val INDEX_AAD: ByteArray = "hadafmand_local_ai_conv_index_v1".toByteArray(Charsets.UTF_8)
    }
}
