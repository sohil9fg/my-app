package com.hadafmand.app.core.localai.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

sealed class ModelValidationResult {
    data class Valid(
        val fileSizeBytes: Long,
        val sha256Hex: String,
        val containerFormat: String
    ) : ModelValidationResult()

    data class Invalid(
        val code: String,
        val reasonFa: String
    ) : ModelValidationResult()
}

/**
 * Validates downloaded and SAF-imported `.litertlm` artifacts before installation.
 * Never trusts file extensions alone: inspects binary header magic bytes, size bounds,
 * and SHA-256 cryptographic digest.
 */
class ModelValidator(
    private val minValidFileBytes: Long = DEFAULT_MIN_MODEL_BYTES,
    private val maxValidFileBytes: Long = DEFAULT_MAX_MODEL_BYTES
) {

    suspend fun validateArtifact(
        file: File,
        expectedSizeBytes: Long? = null,
        expectedSha256Hex: String? = null
    ): ModelValidationResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return@withContext ModelValidationResult.Invalid(
                code = "FILE_MISSING",
                reasonFa = "فایل مدل یافت نشد یا قابل خواندن نیست."
            )
        }

        val actualSize = file.length()
        if (actualSize < minValidFileBytes) {
            return@withContext ModelValidationResult.Invalid(
                code = "FILE_TOO_SMALL",
                reasonFa = "حجم فایل مدل کمتر از حد مجاز است و فایل ناقص یا نامعتبر به نظر می‌رسد."
            )
        }
        if (actualSize > maxValidFileBytes) {
            return@withContext ModelValidationResult.Invalid(
                code = "FILE_TOO_LARGE",
                reasonFa = "حجم فایل مدل از سقف مجاز دستگاه فراتر است."
            )
        }
        if (expectedSizeBytes != null && actualSize != expectedSizeBytes) {
            return@withContext ModelValidationResult.Invalid(
                code = "SIZE_MISMATCH",
                reasonFa = "اندازه فایل دریافت‌شده با اندازه رسمی مدل تطابق ندارد (دانلود ناقص)."
            )
        }

        val header = ByteArray(64)
        val headerRead = FileInputStream(file).use { it.read(header) }
        val formatCheck = detectAndValidateHeader(header, headerRead)
            ?: return@withContext ModelValidationResult.Invalid(
                code = "INVALID_FORMAT_HEADER",
                reasonFa = "ساختار باینری فایل با قالب معتبر LiteRT-LM (.litertlm) مطابقت ندارد."
            )

        val digestHex = computeSha256Hex(file)
        if (!expectedSha256Hex.isNullOrBlank() && !digestHex.equals(expectedSha256Hex, ignoreCase = true)) {
            return@withContext ModelValidationResult.Invalid(
                code = "CHECKSUM_MISMATCH",
                reasonFa = "کنترل اصالت فایل (SHA-256) ناموفق بود؛ فایل ممکن است ناقص یا دستکاری‌شده باشد."
            )
        }

        ModelValidationResult.Valid(
            fileSizeBytes = actualSize,
            sha256Hex = digestHex,
            containerFormat = formatCheck
        )
    }

    private fun detectAndValidateHeader(header: ByteArray, length: Int): String? {
        if (length < 8) return null
        val prefixAscii = String(header, 0, minOf(length, 32), Charsets.US_ASCII)

        // Reject common non-model files (HTML error pages, JSON responses, Git LFS pointers, PDFs, PNG/JPEG)
        val trimmedLower = prefixAscii.trimStart().lowercase()
        if (
            trimmedLower.startsWith("<!doctype") ||
            trimmedLower.startsWith("<html") ||
            trimmedLower.startsWith("{") ||
            trimmedLower.startsWith("version https://git-lfs") ||
            trimmedLower.startsWith("%pdf-")
        ) {
            return null
        }

        // Standard LiteRT-LM container magic ("LITERTLM")
        if (prefixAscii.startsWith("LITERTLM")) {
            return "LITERTLM"
        }

        return null
    }

    fun computeSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buffer)
                if (read <= 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_MIN_MODEL_BYTES: Long = 1024L * 1024L // 1 MB minimum for real models
        const val DEFAULT_MAX_MODEL_BYTES: Long = 8L * 1024L * 1024L * 1024L // 8 GB safety cap
        val LITERTLM_MAGIC_BYTES: ByteArray = "LITERTLM".toByteArray(Charsets.US_ASCII)
    }
}
