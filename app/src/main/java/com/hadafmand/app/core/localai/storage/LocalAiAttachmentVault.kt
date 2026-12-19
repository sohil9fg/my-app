package com.hadafmand.app.core.localai.storage

import android.content.Context
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.security.LocalAiAtomicFileIo
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Encrypted app-private attachment vault (`filesDir/local_ai/attachments/`).
 * Governed independently by Setting C (`AttachmentRetentionPolicy`).
 * Never uses shared external storage or broad media permissions.
 */
class LocalAiAttachmentVault(
    rootDir: File,
    private val cryptoProvider: LocalAiCryptoProvider
) {
    constructor(context: Context, cryptoProvider: LocalAiCryptoProvider) : this(
        rootDir = File(context.applicationContext.filesDir, "local_ai"),
        cryptoProvider = cryptoProvider
    )

    val attachmentsDir: File = File(rootDir, "attachments").apply { mkdirs() }
    private val mutex = Mutex()

    suspend fun storeEncryptedAttachment(
        attachmentId: String = UUID.randomUUID().toString(),
        bytes: ByteArray
    ): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val safeId = sanitizeId(attachmentId)
            val file = File(attachmentsDir, "att_$safeId.enc")
            LocalAiAtomicFileIo.writeEncryptedAtomically(
                targetFile = file,
                plaintext = bytes,
                associatedData = aadFor(safeId),
                cryptoProvider = cryptoProvider
            )
            file.name
        }
    }

    suspend fun readDecryptedAttachment(vaultRelativePath: String): ByteArray? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val file = resolveSafeFile(vaultRelativePath) ?: return@withContext null
            val safeId = file.name.removePrefix("att_").removeSuffix(".enc")
            LocalAiAtomicFileIo.readEncryptedOrNull(
                targetFile = file,
                associatedData = aadFor(safeId),
                cryptoProvider = cryptoProvider
            )
        }
    }

    suspend fun deleteAttachment(vaultRelativePath: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val file = resolveSafeFile(vaultRelativePath) ?: return@withContext true
            val deleted = LocalAiAtomicFileIo.deleteAndVerify(file)
            LocalAiSafeLogger.info(
                component = "LocalAiAttachmentVault",
                event = "attachment_deleted",
                metadata = mapOf("deleted" to deleted)
            )
            deleted
        }
    }

    suspend fun deleteAllAttachments(): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            var deletedCount = 0
            attachmentsDir.listFiles()?.forEach { child ->
                if (child.isFile && LocalAiAtomicFileIo.deleteAndVerify(child)) {
                    deletedCount++
                }
            }
            LocalAiSafeLogger.info(
                component = "LocalAiAttachmentVault",
                event = "all_attachments_cleared",
                metadata = mapOf("count" to deletedCount)
            )
            deletedCount
        }
    }

    fun countStoredAttachments(): Int {
        return attachmentsDir.listFiles()?.count { it.isFile } ?: 0
    }

    /**
     * Safely removes encrypted vault files (`att_*.enc`) that are not referenced by any persisted
     * conversation (e.g., orphans left by a crash between attachment encryption and conversation save).
     * Files newer than [minAgeMillis] are skipped so concurrent in-flight writes are never touched.
     */
    suspend fun pruneOrphanAttachments(
        referencedVaultRelativePaths: Set<String>,
        minAgeMillis: Long = ORPHAN_MIN_AGE_MILLIS,
        nowUtcMillis: Long = System.currentTimeMillis()
    ): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            var pruned = 0
            attachmentsDir.listFiles()?.forEach { file ->
                if (!file.isFile || !file.name.startsWith("att_") || !file.name.endsWith(".enc")) {
                    return@forEach
                }
                if (file.name in referencedVaultRelativePaths) {
                    return@forEach
                }
                val ageMillis = (nowUtcMillis - file.lastModified()).coerceAtLeast(0L)
                if (minAgeMillis > 0L && ageMillis < minAgeMillis) {
                    return@forEach
                }
                if (LocalAiAtomicFileIo.deleteAndVerify(file)) {
                    pruned++
                }
            }
            if (pruned > 0) {
                LocalAiSafeLogger.info(
                    component = "LocalAiAttachmentVault",
                    event = "orphan_attachments_pruned",
                    metadata = mapOf("count" to pruned)
                )
            }
            pruned
        }
    }

    companion object {
        const val ORPHAN_MIN_AGE_MILLIS: Long = 60_000L
    }

    fun migrationTargets(): List<Pair<File, ByteArray>> = buildList {
        attachmentsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("att_") && file.name.endsWith(".enc")) {
                val safeId = file.name.removePrefix("att_").removeSuffix(".enc")
                add(file to aadFor(safeId))
            }
        }
    }

    private fun resolveSafeFile(relativeName: String): File? {
        if (relativeName.isBlank() || relativeName.contains("..") || relativeName.contains('/') || relativeName.contains('\\')) {
            return null
        }
        val candidate = File(attachmentsDir, relativeName)
        val base = attachmentsDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
        return if (candidate.canonicalPath.startsWith(base)) candidate else null
    }

    private fun sanitizeId(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)

    private fun aadFor(safeId: String): ByteArray =
        "hadafmand_local_ai_attachment_v1:$safeId".toByteArray(Charsets.UTF_8)
}
