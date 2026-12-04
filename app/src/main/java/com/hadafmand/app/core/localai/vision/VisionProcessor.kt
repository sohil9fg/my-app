package com.hadafmand.app.core.localai.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

data class PreparedVisionImage(
    val displayName: String,
    val mimeType: String,
    val jpegBytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val originalSizeBytes: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PreparedVisionImage) return false
        return displayName == other.displayName &&
            mimeType == other.mimeType &&
            jpegBytes.contentEquals(other.jpegBytes) &&
            widthPx == other.widthPx &&
            heightPx == other.heightPx
    }

    override fun hashCode(): Int {
        var result = displayName.hashCode()
        result = 31 * result + jpegBytes.contentHashCode()
        result = 31 * result + widthPx
        result = 31 * result + heightPx
        return result
    }
}

sealed class VisionPrepareResult {
    data class Ready(val image: PreparedVisionImage) : VisionPrepareResult()
    data class Rejected(val code: String, val reasonFa: String) : VisionPrepareResult()
}

/**
 * Memory-safe, offline local image preprocessor for multimodal LiteRT-LM vision inference.
 *
 * Hardening guarantees:
 * - Zero broad storage permissions (uses Android Photo Picker / SAF URI streams only).
 * - Hard-blocks image input whenever `activeModelSupportsVision == false`.
 * - Validates both MIME type and binary image magic bytes (JPEG, PNG, WebP).
 * - Downsamples large bitmaps safely via `inJustDecodeBounds` + `inSampleSize` and recycles intermediates.
 */
class VisionProcessor(
    private val maxInputBytes: Long = DEFAULT_MAX_INPUT_BYTES,
    private val maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
    private val jpegQuality: Int = DEFAULT_JPEG_QUALITY
) {
    suspend fun prepareFromUri(
        context: Context,
        uri: Uri,
        activeModelSupportsVision: Boolean,
        highMemoryPressure: Boolean = false
    ): VisionPrepareResult = withContext(Dispatchers.IO) {
        if (!activeModelSupportsVision) {
            return@withContext VisionPrepareResult.Rejected(
                code = "VISION_NOT_SUPPORTED_BY_MODEL",
                reasonFa = "مدل فعال فعلی فقط متنی است و از تحلیل تصویر پشتیبانی نمی‌کند. برای تحلیل تصویر، مدل چندوجهی Gemma 4 E2B را نصب و فعال کنید."
            )
        }

        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().lowercase()
        val displayName = queryDisplayName(context, uri)
        val stream = resolver.openInputStream(uri)
            ?: return@withContext VisionPrepareResult.Rejected(
                code = "IMAGE_URI_UNREADABLE",
                reasonFa = "امکان باز کردن تصویر انتخاب‌شده وجود ندارد."
            )

        stream.use { input ->
            prepareFromStream(
                inputStream = input,
                displayName = displayName,
                mimeType = mime,
                activeModelSupportsVision = true,
                highMemoryPressure = highMemoryPressure
            )
        }
    }

    suspend fun prepareFromStream(
        inputStream: InputStream,
        displayName: String,
        mimeType: String,
        activeModelSupportsVision: Boolean,
        highMemoryPressure: Boolean = false
    ): VisionPrepareResult = withContext(Dispatchers.IO) {
        if (!activeModelSupportsVision) {
            return@withContext VisionPrepareResult.Rejected(
                code = "VISION_NOT_SUPPORTED_BY_MODEL",
                reasonFa = "مدل فعال فعلی از تحلیل تصویر (Vision) پشتیبانی نمی‌کند."
            )
        }

        val rawBytes = readBoundedBytes(inputStream, maxInputBytes)
            ?: return@withContext VisionPrepareResult.Rejected(
                code = "IMAGE_TOO_LARGE",
                reasonFa = "حجم تصویر بیش از سقف مجاز (${maxInputBytes / (1024 * 1024)} مگابایت) است."
            )

        val detectedMime = detectImageMimeByMagicBytes(rawBytes)
            ?: return@withContext VisionPrepareResult.Rejected(
                code = "INVALID_IMAGE_FORMAT",
                reasonFa = "قالب فایل تصویر معتبر نیست. فقط JPEG، PNG و WebP پشتیبانی می‌شوند."
            )

        val normalizedMime = mimeType.trim().lowercase()
        if (normalizedMime.isNotBlank() && normalizedMime !in ALLOWED_MIME_TYPES) {
            return@withContext VisionPrepareResult.Rejected(
                code = "UNSUPPORTED_IMAGE_MIME",
                reasonFa = "نوع MIME تصویر پشتیبانی نمی‌شود."
            )
        }

        val targetMaxDim = if (highMemoryPressure) minOf(maxDimensionPx, LOW_MEM_MAX_DIMENSION_PX) else maxDimensionPx

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return@withContext VisionPrepareResult.Rejected(
                code = "IMAGE_DECODE_FAILED",
                reasonFa = "تصویر خراب است یا قابل رمزگشایی نیست."
            )
        }

        val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, targetMaxDim)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }

        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return@withContext VisionPrepareResult.Rejected(
                    code = "IMAGE_DECODE_FAILED",
                    reasonFa = "خطا در پردازش تصویر انتخاب‌شده."
                )

            val working = if (decoded.width > targetMaxDim || decoded.height > targetMaxDim) {
                val ratio = targetMaxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val newW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val newH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(decoded, newW, newH, true)
                scaled
            } else {
                decoded
            }

            val outStream = ByteArrayOutputStream()
            val compressed = working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, outStream)
            if (!compressed) {
                return@withContext VisionPrepareResult.Rejected(
                    code = "IMAGE_ENCODE_FAILED",
                    reasonFa = "آماده‌سازی تصویر برای موتور محلی ناموفق بود."
                )
            }
            val jpegBytes = outStream.toByteArray()
            val finalW = working.width
            val finalH = working.height

            LocalAiSafeLogger.info(
                component = "VisionProcessor",
                event = "image_prepared",
                metadata = mapOf(
                    "origBytes" to rawBytes.size,
                    "preparedBytes" to jpegBytes.size,
                    "width" to finalW,
                    "height" to finalH,
                    "sampleSize" to sampleSize
                )
            )
            VisionPrepareResult.Ready(
                PreparedVisionImage(
                    displayName = displayName.ifBlank { "image.jpg" }.take(100),
                    mimeType = detectedMime,
                    jpegBytes = jpegBytes,
                    widthPx = finalW,
                    heightPx = finalH,
                    originalSizeBytes = rawBytes.size.toLong()
                )
            )
        } catch (oom: OutOfMemoryError) {
            LocalAiSafeLogger.error("VisionProcessor", "image_oom", oom)
            VisionPrepareResult.Rejected(
                code = "IMAGE_OOM",
                reasonFa = "حافظه رم برای پردازش این تصویر کافی نیست؛ لطفاً تصویر کوچک‌تری انتخاب کنید."
            )
        } finally {
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    internal fun detectImageMimeByMagicBytes(bytes: ByteArray): String? {
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        return null
    }

    private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        val maxSide = maxOf(width, height)
        while (maxSide / (inSampleSize * 2) >= maxDim) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    private fun readBoundedBytes(stream: InputStream, limit: Long): ByteArray? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > limit) return null
            baos.write(buf, 0, read)
        }
        return baos.toByteArray()
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        var name = "image.jpg"
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        return name
    }

    companion object {
        const val DEFAULT_MAX_INPUT_BYTES = 15L * 1024L * 1024L
        const val DEFAULT_MAX_DIMENSION_PX = 1024
        const val LOW_MEM_MAX_DIMENSION_PX = 768
        const val DEFAULT_JPEG_QUALITY = 85

        val ALLOWED_MIME_TYPES: Set<String> = setOf("image/jpeg", "image/jpg", "image/png", "image/webp")
    }
}
