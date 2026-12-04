package com.hadafmand.app.core.localai.model

import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

enum class ModelDownloadStatus {
    IDLE,
    DOWNLOADING,
    PAUSED,
    VALIDATING,
    INSTALLING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class ModelDownloadProgress(
    val modelId: String,
    val status: ModelDownloadStatus = ModelDownloadStatus.IDLE,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val messageFa: String? = null
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Abstract HTTP stream response used by [ModelDownloader] to support deterministic unit testing
 * of resume (HTTP 206), network interruptions, redirects, and security allowlist enforcement.
 */
data class HttpDownloadStream(
    val responseCode: Int,
    val contentLength: Long,
    val redirectLocation: String?,
    val inputStream: InputStream?,
    val closeAction: () -> Unit
) : AutoCloseable {
    override fun close() {
        runCatching { inputStream?.close() }
        runCatching { closeAction() }
    }
}

interface ModelHttpClient {
    @Throws(IOException::class)
    fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream
}

class UrlConnectionModelHttpClient(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 30_000
) : ModelHttpClient {

    override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false // Enforced manual redirect host-allowlist validation
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "Hadafmand-Android-LocalAI/2.0")
            if (rangeStartByte > 0L) {
                setRequestProperty("Range", "bytes=$rangeStartByte-")
            }
        }
        conn.connect()
        val code = conn.responseCode
        val location = conn.getHeaderField("Location")
        val contentLength = conn.contentLengthLong
        val stream = if (code in 200..299) conn.inputStream else null
        return HttpDownloadStream(
            responseCode = code,
            contentLength = contentLength,
            redirectLocation = location,
            inputStream = stream,
            closeAction = { conn.disconnect() }
        )
    }
}

/**
 * Network-isolated HTTPS downloader for verified `.litertlm` model artifacts.
 *
 * Security invariants:
 * - THIS IS THE ONLY CLASS IN LOCAL AI PERMITTED TO PERFORM NETWORK OPERATIONS.
 * - Enforces HTTPS-only URLs and an explicit host allowlist on the initial URL and every redirect hop.
 * - Supports resumable downloads via `.part` staging files and HTTP `Range: bytes=...`.
 * - Preserves `.part` file on pause or network interruption; deletes `.part` on explicit cancel.
 */
class ModelDownloader(
    private val storageManager: ModelStorageManager,
    private val httpClient: ModelHttpClient = UrlConnectionModelHttpClient(),
    private val allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS
) {
    private val _progress = MutableStateFlow<Map<String, ModelDownloadProgress>>(emptyMap())
    val progressFlow: StateFlow<Map<String, ModelDownloadProgress>> = _progress.asStateFlow()

    private val pauseFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelFlags = ConcurrentHashMap<String, Boolean>()

    fun validateUrlAllowed(rawUrl: String): Result<URI> {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrElse {
            return Result.failure(SecurityException("نشانی دانلود نامعتبر است."))
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Result.failure(SecurityException("فقط پروتکل امن HTTPS برای دریافت مدل مجاز است."))
        }
        val host = uri.host?.lowercase()
            ?: return Result.failure(SecurityException("میزبان نشانی دانلود نامعتبر است."))
        val allowed = allowedHosts.any { allowedHost ->
            host == allowedHost || host.endsWith(".$allowedHost")
        }
        if (!allowed) {
            return Result.failure(SecurityException("میزبان «$host» در فهرست منابع مجاز و معتبر مدل نیست."))
        }
        return Result.success(uri)
    }

    fun requestPause(modelId: String) {
        pauseFlags[modelId] = true
    }

    fun requestCancel(modelId: String) {
        cancelFlags[modelId] = true
        pauseFlags[modelId] = false
        val part = storageManager.stagingPartFile(modelId)
        if (part.exists()) part.delete()
        updateProgress(
            ModelDownloadProgress(
                modelId = modelId,
                status = ModelDownloadStatus.CANCELLED,
                bytesDownloaded = 0L,
                totalBytes = 0L,
                messageFa = "دانلود لغو شد و فایل موقت پاک گردید."
            )
        )
    }

    suspend fun downloadToStaging(spec: ModelSpec): Result<File> = withContext(Dispatchers.IO) {
        val rawUrl = spec.downloadUrl
        if (!spec.canDirectDownload || rawUrl.isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalStateException("دانلود مستقیم HTTPS برای این مدل فعال نیست؛ از ورود فایل محلی SAF استفاده کنید.")
            )
        }

        validateUrlAllowed(rawUrl).onFailure { err ->
            updateProgress(
                ModelDownloadProgress(
                    modelId = spec.id,
                    status = ModelDownloadStatus.FAILED,
                    totalBytes = spec.fileSizeBytes,
                    messageFa = err.message
                )
            )
            return@withContext Result.failure(err)
        }

        pauseFlags[spec.id] = false
        cancelFlags[spec.id] = false

        val partFile = storageManager.stagingPartFile(spec.id)
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (existingBytes > spec.fileSizeBytes && spec.fileSizeBytes > 0L) {
            storageManager.discardCorruptedStagingFile(partFile, spec.id, "OVERSIZED_PARTIAL")
            existingBytes = 0L
        } else if (existingBytes >= 8L && !hasValidLiteRtLmHeader(partFile)) {
            storageManager.discardCorruptedStagingFile(partFile, spec.id, "INVALID_PARTIAL_HEADER")
            existingBytes = 0L
        }

        if (existingBytes == spec.fileSizeBytes && existingBytes > 0L) {
            updateProgress(
                ModelDownloadProgress(
                    modelId = spec.id,
                    status = ModelDownloadStatus.VALIDATING,
                    bytesDownloaded = existingBytes,
                    totalBytes = spec.fileSizeBytes,
                    messageFa = "در حال بررسی اصالت فایل دانلودشده…"
                )
            )
            return@withContext Result.success(partFile)
        }

        updateProgress(
            ModelDownloadProgress(
                modelId = spec.id,
                status = ModelDownloadStatus.DOWNLOADING,
                bytesDownloaded = existingBytes,
                totalBytes = spec.fileSizeBytes,
                messageFa = "در حال دریافت فایل مدل از منبع معتبر…"
            )
        )

        try {
            val stream = openWithValidatedRedirects(rawUrl, existingBytes)
            stream.use { response ->
                val appendMode = when (response.responseCode) {
                    HttpURLConnection.HTTP_PARTIAL -> existingBytes > 0L
                    HttpURLConnection.HTTP_OK -> {
                        if (existingBytes > 0L) {
                            partFile.delete()
                            existingBytes = 0L
                        }
                        false
                    }
                    else -> throw IOException("خطای سرور هنگام دریافت مدل (کد ${response.responseCode}).")
                }

                val input = response.inputStream ?: throw IOException("پاسخ سرور فاقد جریان داده است.")
                val totalExpected = if (spec.fileSizeBytes > 0L) spec.fileSizeBytes else {
                    if (appendMode && response.contentLength > 0L) existingBytes + response.contentLength else response.contentLength
                }

                var downloaded = existingBytes
                val buffer = ByteArray(64 * 1024)
                var lastEmitBytes = downloaded

                FileOutputStream(partFile, appendMode).use { fos ->
                    while (true) {
                        if (cancelFlags[spec.id] == true) {
                            fos.flush()
                            fos.close()
                            partFile.delete()
                            updateProgress(
                                ModelDownloadProgress(
                                    modelId = spec.id,
                                    status = ModelDownloadStatus.CANCELLED,
                                    bytesDownloaded = 0L,
                                    totalBytes = totalExpected,
                                    messageFa = "دانلود لغو شد."
                                )
                            )
                            return@withContext Result.failure(CancellationException("Download cancelled"))
                        }
                        if (pauseFlags[spec.id] == true || !coroutineContext.isActive) {
                            fos.flush()
                            fos.fd.sync()
                            updateProgress(
                                ModelDownloadProgress(
                                    modelId = spec.id,
                                    status = ModelDownloadStatus.PAUSED,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalExpected,
                                    messageFa = "دانلود متوقف شد؛ می‌توانید بعداً ادامه دهید."
                                )
                            )
                            return@withContext Result.failure(PausedDownloadException(downloaded))
                        }

                        val read = input.read(buffer)
                        if (cancelFlags[spec.id] == true) {
                            fos.flush()
                            fos.close()
                            partFile.delete()
                            updateProgress(
                                ModelDownloadProgress(
                                    modelId = spec.id,
                                    status = ModelDownloadStatus.CANCELLED,
                                    bytesDownloaded = 0L,
                                    totalBytes = totalExpected,
                                    messageFa = "دانلود لغو شد."
                                )
                            )
                            return@withContext Result.failure(CancellationException("Download cancelled"))
                        }
                        if (pauseFlags[spec.id] == true || !coroutineContext.isActive) {
                            fos.flush()
                            fos.fd.sync()
                            updateProgress(
                                ModelDownloadProgress(
                                    modelId = spec.id,
                                    status = ModelDownloadStatus.PAUSED,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalExpected,
                                    messageFa = "دانلود متوقف شد؛ می‌توانید بعداً ادامه دهید."
                                )
                            )
                            return@withContext Result.failure(PausedDownloadException(downloaded))
                        }
                        if (read == -1) break
                        fos.write(buffer, 0, read)
                        downloaded += read

                        if (spec.fileSizeBytes > 0L && downloaded > spec.fileSizeBytes) {
                            fos.flush()
                            fos.close()
                            storageManager.discardCorruptedStagingFile(partFile, spec.id, "STREAM_EXCEEDED_EXPECTED_SIZE")
                            throw IOException("حجم دریافت‌شده از اندازه رسمی فایل مدل بیشتر شد؛ فایل معیوب حذف گردید.")
                        }

                        if (downloaded - lastEmitBytes >= 256 * 1024 || downloaded == totalExpected) {
                            lastEmitBytes = downloaded
                            updateProgress(
                                ModelDownloadProgress(
                                    modelId = spec.id,
                                    status = ModelDownloadStatus.DOWNLOADING,
                                    bytesDownloaded = downloaded,
                                    totalBytes = totalExpected,
                                    messageFa = "در حال دانلود مدل…"
                                )
                            )
                        }
                    }
                    fos.flush()
                    fos.fd.sync()
                }

                if (spec.fileSizeBytes > 0L && downloaded < spec.fileSizeBytes) {
                    throw IOException("اتصال دانلود پیش از تکمیل فایل قطع شد؛ پیشرفت ذخیره شد و قابل ادامه است.")
                }

                LocalAiSafeLogger.info(
                    component = "ModelDownloader",
                    event = "download_staged",
                    metadata = mapOf("modelId" to spec.id, "bytes" to downloaded)
                )
                updateProgress(
                    ModelDownloadProgress(
                        modelId = spec.id,
                        status = ModelDownloadStatus.VALIDATING,
                        bytesDownloaded = downloaded,
                        totalBytes = totalExpected,
                        messageFa = "دانلود کامل شد؛ در حال بررسی SHA-256…"
                    )
                )
                Result.success(partFile)
            }
        } catch (e: PausedDownloadException) {
            Result.failure(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LocalAiSafeLogger.error("ModelDownloader", "download_failed", e, mapOf("modelId" to spec.id))
            val savedBytes = if (partFile.exists()) partFile.length() else 0L
            updateProgress(
                ModelDownloadProgress(
                    modelId = spec.id,
                    status = ModelDownloadStatus.FAILED,
                    bytesDownloaded = savedBytes,
                    totalBytes = spec.fileSizeBytes,
                    messageFa = e.message ?: "خطا در اتصال اینترنت؛ پیشرفت دانلود ذخیره شد و قابل ادامه است."
                )
            )
            Result.failure(e)
        }
    }

    internal fun restoreResumableProgress(spec: ModelSpec, bytesDownloaded: Long) {
        val current = _progress.value[spec.id]
        val isActive = current?.status == ModelDownloadStatus.DOWNLOADING ||
            current?.status == ModelDownloadStatus.VALIDATING ||
            current?.status == ModelDownloadStatus.INSTALLING
        if (isActive) return
        updateProgress(
            ModelDownloadProgress(
                modelId = spec.id,
                status = ModelDownloadStatus.PAUSED,
                bytesDownloaded = bytesDownloaded,
                totalBytes = spec.fileSizeBytes,
                messageFa = "دانلود ناتمام بازیابی شد؛ برای ادامه ضربه بزنید."
            )
        )
    }

    internal fun updateExternalStatus(progress: ModelDownloadProgress) {
        updateProgress(progress)
    }

    private fun hasValidLiteRtLmHeader(file: File): Boolean {
        return runCatching {
            val header = ByteArray(8)
            val read = file.inputStream().use { it.read(header) }
            read == 8 && String(header, Charsets.US_ASCII) == "LITERTLM"
        }.getOrDefault(false)
    }

    private fun openWithValidatedRedirects(initialUrl: String, rangeStartByte: Long): HttpDownloadStream {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            validateUrlAllowed(currentUrl).getOrThrow()
            val response = httpClient.openGet(currentUrl, rangeStartByte)
            val code = response.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = response.redirectLocation
                response.close()
                if (loc.isNullOrBlank()) {
                    throw SecurityException("تغییر مسیر نامعتبر بدون نشانی مقصد.")
                }
                val resolved = URI(currentUrl).resolve(loc).toString()
                validateUrlAllowed(resolved).getOrThrow()
                currentUrl = resolved
                continue
            }
            return response
        }
        throw SecurityException("تعداد تغییر مسیرهای دانلود بیش از حد مجاز است.")
    }

    private fun updateProgress(progress: ModelDownloadProgress) {
        _progress.value = _progress.value + (progress.modelId to progress)
    }

    class PausedDownloadException(val bytesSaved: Long) : IOException("Download paused at $bytesSaved bytes")

    companion object {
        const val MAX_REDIRECT_HOPS = 5
        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "huggingface.co",
            "cdn-lfs.hf.co",
            "cdn-lfs-us-1.hf.co",
            "cdn-lfs-eu-1.hf.co",
            "cas-bridge.xethub.hf.co",
            "transfer.xethub.hf.co"
        )
    }
}
