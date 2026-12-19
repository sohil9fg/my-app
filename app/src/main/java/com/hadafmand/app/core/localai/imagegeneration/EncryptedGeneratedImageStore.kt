package com.hadafmand.app.core.localai.imagegeneration

import android.content.Context
import com.hadafmand.app.core.localai.security.LocalAiAtomicFileIo
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class EncryptedGeneratedImageStore(
    context: Context,
    private val cryptoProvider: LocalAiCryptoProvider
) : SecureGeneratedImageStore {
    val storageDirectory = File(
        context.applicationContext.noBackupFilesDir,
        "local_ai/generated_images"
    )
    private val mutex = Mutex()

    override suspend fun store(output: GeneratedImageOutput): StoredGeneratedImage = mutex.withLock {
        require(output.bytes.isNotEmpty()) { "تصویر خالی ذخیره نمی‌شود." }
        require(output.mimeType in SUPPORTED_MIME_TYPES) { "قالب خروجی تصویر پشتیبانی نمی‌شود." }

        withContext(Dispatchers.IO) {
            if (!storageDirectory.exists()) {
                check(storageDirectory.mkdirs() || storageDirectory.isDirectory) {
                    "ساخت پوشهٔ خصوصی خروجی تصویر ناموفق بود."
                }
            }
            val id = UUID.randomUUID().toString()
            val target = File(storageDirectory, "generated_$id.enc")
            LocalAiAtomicFileIo.writeEncryptedAtomically(
                targetFile = target,
                plaintext = output.bytes,
                associatedData = associatedData(id, output.mimeType),
                cryptoProvider = cryptoProvider
            )
            check(target.isFile && target.length() > 0L) {
                "تأیید ذخیرهٔ رمزگذاری‌شدهٔ خروجی تصویر ناموفق بود."
            }
            StoredGeneratedImage(id = id, mimeType = output.mimeType)
        }
    }

    suspend fun read(image: StoredGeneratedImage): ByteArray? = mutex.withLock {
        val file = resolveFile(image.id) ?: return@withLock null
        withContext(Dispatchers.IO) {
            LocalAiAtomicFileIo.readEncryptedOrNull(
                targetFile = file,
                associatedData = associatedData(image.id, image.mimeType),
                cryptoProvider = cryptoProvider
            )
        }
    }

    suspend fun delete(imageId: String): Boolean = mutex.withLock {
        val file = resolveFile(imageId) ?: return@withLock true
        withContext(Dispatchers.IO) {
            LocalAiAtomicFileIo.deleteAndVerify(file)
        }
    }

    private fun resolveFile(id: String): File? {
        if (!IMAGE_ID_REGEX.matches(id)) return null
        val candidate = File(storageDirectory, "generated_$id.enc")
        val base = storageDirectory.canonicalPath.trimEnd(File.separatorChar) + File.separator
        return candidate.takeIf { it.canonicalPath.startsWith(base) }
    }

    private fun associatedData(id: String, mimeType: String): ByteArray =
        "hadafmand_generated_image_v1:$id:$mimeType".toByteArray(Charsets.UTF_8)

    private companion object {
        val IMAGE_ID_REGEX = Regex("^[0-9a-fA-F-]{36}$")
        val SUPPORTED_MIME_TYPES = setOf("image/png", "image/jpeg")
    }
}
