package com.hadafmand.app.core.localai.storage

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
import java.util.UUID

/**
 * Encrypted store for long-term AI conversational memory (Setting B).
 *
 * Strictly separated from:
 * - Setting A (Conversation History)
 * - Setting C (Attachment Retention)
 *
 * Only stores concise user-approved educational/style facts (e.g., preferred explanation style,
 * grade/subject focus), capped in size, and never silently records every chat message.
 * Never silently overwrites unreadable encrypted files on Keystore outage or authentication failure.
 */
class ConversationMemoryStore(
    rootDir: File,
    private val cryptoProvider: LocalAiCryptoProvider,
    private val clockUtcMillis: () -> Long = { System.currentTimeMillis() }
) {
    constructor(context: Context, cryptoProvider: LocalAiCryptoProvider) : this(
        rootDir = File(context.applicationContext.filesDir, "local_ai"),
        cryptoProvider = cryptoProvider
    )

    val memoryFile: File = File(rootDir.apply { mkdirs() }, "ai_memory_v1.enc")
    private val mutex = Mutex()

    private val _facts = MutableStateFlow<List<AiMemoryFact>>(emptyList())
    val factsFlow: StateFlow<List<AiMemoryFact>> = _facts.asStateFlow()

    private val _storeHealth = MutableStateFlow<EncryptedStoreHealth>(EncryptedStoreHealth.Healthy)
    val storeHealthFlow: StateFlow<EncryptedStoreHealth> = _storeHealth.asStateFlow()

    suspend fun loadFacts(): List<AiMemoryFact> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val loaded = try {
                readOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                return@withContext emptyList()
            }
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _facts.value = loaded
            loaded
        }
    }

    suspend fun addFact(categoryFa: String, factText: String): AiMemoryFact? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val cleaned = factText.trim().take(MAX_FACT_CHARS)
            if (cleaned.isBlank()) return@withContext null
            val existing = try {
                readOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                // NEVER silently overwrite an existing unreadable encrypted memory file.
                throw e
            }
            if (existing.any { it.factText.equals(cleaned, ignoreCase = true) }) {
                return@withContext existing.first { it.factText.equals(cleaned, ignoreCase = true) }
            }
            val fact = AiMemoryFact(
                id = UUID.randomUUID().toString(),
                categoryFa = categoryFa.trim().ifBlank { "ترجیح آموزشی" }.take(40),
                factText = cleaned,
                createdAtUtcMillis = clockUtcMillis()
            )
            val updated = (listOf(fact) + existing).take(MAX_STORED_FACTS)
            writeLocked(updated)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _facts.value = updated
            fact
        }
    }

    suspend fun deleteFact(factId: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val existing = try {
                readOrThrowLocked()
            } catch (e: LocalAiCryptoException) {
                recordCryptoError(e)
                throw e
            }
            val updated = existing.filterNot { it.id == factId }
            if (updated.size == existing.size) return@withContext false
            writeLocked(updated)
            _storeHealth.value = EncryptedStoreHealth.Healthy
            _facts.value = updated
            true
        }
    }

    suspend fun clearAllMemory(): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val deleted = LocalAiAtomicFileIo.deleteAndVerify(memoryFile)
            _facts.value = emptyList()
            _storeHealth.value = EncryptedStoreHealth.Healthy
            LocalAiSafeLogger.info(
                component = "ConversationMemoryStore",
                event = "ai_memory_cleared",
                metadata = mapOf("fileDeleted" to deleted)
            )
            deleted
        }
    }

    fun migrationTargets(): List<Pair<File, ByteArray>> = listOf(memoryFile to MEMORY_AAD)

    private fun readOrThrowLocked(): List<AiMemoryFact> {
        val plain = LocalAiAtomicFileIo.readEncryptedOrNull(
            targetFile = memoryFile,
            associatedData = MEMORY_AAD,
            cryptoProvider = cryptoProvider
        ) ?: return emptyList()

        return try {
            val root = JSONObject(String(plain, Charsets.UTF_8))
            val arr = root.optJSONArray("facts") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        AiMemoryFact(
                            id = o.getString("id"),
                            categoryFa = o.optString("categoryFa", "ترجیح آموزشی"),
                            factText = o.getString("factText"),
                            createdAtUtcMillis = o.optLong("createdAtUtcMillis", 0L)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ConversationMemoryStore", "memory_json_corrupted", e)
            throw LocalAiCryptoException(
                code = LocalAiCryptoErrorCode.CORRUPTED_ENVELOPE,
                message = "فایل حافظه رمزنگاری‌شده آسیب دیده است و بدون تأیید شما بازنویسی نمی‌شود.",
                cause = e
            )
        }
    }

    private fun writeLocked(facts: List<AiMemoryFact>) {
        val arr = JSONArray()
        facts.forEach { f ->
            arr.put(
                JSONObject().apply {
                    put("id", f.id)
                    put("categoryFa", f.categoryFa)
                    put("factText", f.factText)
                    put("createdAtUtcMillis", f.createdAtUtcMillis)
                }
            )
        }
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("facts", arr)
        }.toString().toByteArray(Charsets.UTF_8)

        LocalAiAtomicFileIo.writeEncryptedAtomically(
            targetFile = memoryFile,
            plaintext = payload,
            associatedData = MEMORY_AAD,
            cryptoProvider = cryptoProvider
        )
    }

    private fun recordCryptoError(error: LocalAiCryptoException) {
        LocalAiSafeLogger.error("ConversationMemoryStore", "memory_crypto_error", error)
        _storeHealth.value = when (error.code) {
            LocalAiCryptoErrorCode.KEYSTORE_UNAVAILABLE ->
                EncryptedStoreHealth.KeystoreUnavailable(error.message ?: "AndroidKeyStore در دسترس نیست.")
            else ->
                EncryptedStoreHealth.UnrecoverableData(
                    error.message ?: "حافظه رمزنگاری‌شده قابل بازیابی نیست و بدون تأیید شما پاک یا بازنویسی نشد."
                )
        }
    }

    companion object {
        const val MAX_STORED_FACTS = 25
        const val MAX_FACT_CHARS = 200
        val MEMORY_AAD: ByteArray = "hadafmand_local_ai_memory_v1".toByteArray(Charsets.UTF_8)
    }
}
