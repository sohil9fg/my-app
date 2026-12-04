package com.hadafmand.app.core.localai.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
 * Policy interface checking whether the active network satisfies the user's `wifiOnlyDownloads`
 * preference (unmetered / Wi-Fi / Ethernet network).
 */
fun interface DownloadNetworkPolicy {
    fun isUnmeteredNetworkAvailable(): Boolean
}

class AndroidDownloadNetworkPolicy(
    private val context: Context
) : DownloadNetworkPolicy {
    override fun isUnmeteredNetworkAvailable(): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!hasInternet) return false
        val isUnmetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            !cm.isActiveNetworkMetered
        val isWifiOrEthernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return isUnmetered || isWifiOrEthernet
    }
}

data class ParsedContentRange(
    val startByte: Long,
    val endByte: Long,
    val totalBytes: Long?
)

/**
 * Abstract HTTP stream response used by [ModelDownloader] to support deterministic unit testing
 * of resume (HTTP 206 + Content-Range), network interruptions, redirects, and security allowlist enforcement.
 */
data class HttpDownloadStream(
    val responseCode: Int,
    val contentLength: Long,
    val redirectLocation: String?,
    val inputStream: InputStream?,
    val contentRange: String? = null,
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
        val contentRange = conn.getHeaderField("Content-Range")
        val stream = if (code in 200..299) conn.inputStream else null
        return HttpDownloadStream(
            responseCode = code,
            contentLength = contentLength,
            redirectLocation = location,
            inputStream = stream,
            contentRange = contentRange,
            closeAction = { conn.disconnect() }
        )
    }
}

/**
 * Network-isolated HTTPS downloader for verified `.litertlm` model artifacts.
 *
 * Security invariants:
 * - THIS IS THE ONLY CLASS IN LOCAL AI PERMITTED TO PERFORM NETWORK OPERATIONS.
 * - Enforces HTTPS-only URLs, exact host allowlist matching (no wildcard subdomain trust),
 *   no embedded URL credentials, standard HTTPS port only, and manual validation on every redirect hop.
 * - Enforces hard streaming byte limits before writing chunks to disk.
 * - Validates RFC 9110 `Content-Range` headers before appending resumed HTTP 206 data.
 * - Enforces `wifiOnlyDownloads` metered-network protection via [DownloadNetworkPolicy].
 * - Preserves valid `.part` files on pause or network interruption; deletes `.part` on explicit cancel.
 */
class ModelDownloader(
    private val storageManager: ModelStorageManager,
    private val httpClient: ModelHttpClient = UrlConnectionModelHttpClient(),
    private val allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS,
    private val maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    private val networkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy { true }
) {
    private val normalizedAllowedHosts: Set<String> = allowedHosts.map { it.trim().lowercase() }.toSet()

    private val _progress = MutableStateFlow<Map<String, ModelDownloadProgress>>(emptyMap())
    val progressFlow: StateFlow<Map<String, ModelDownloadProgress>> = _progress.asStateFlow()

    private val pauseFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelFlags = ConcurrentHashMap<String, Boolean>()

    fun validateUrlAllowed(rawUrl: String): Result<URI> {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrElse {
            return Result.failure(SecurityException("نشانی دانلود نامعتبر است."))
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Result.failure(SecurityException("فقط پروتکل امن HTTPS برای دریافت مدل مجاز است."))
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return Result.failure(SecurityException("نشانی دانلود نباید شامل اطلاعات احراز هویت در آدرس باشد."))
        }
        if (uri.port != -1 && uri.port != 443) {
            return Result.failure(SecurityException("فقط درگاه استاندارد HTTPS (443) برای دریافت مدل مجاز است."))
        }
        val host = uri.host?.lowercase()
            ?: return Result.failure(SecurityException("میزبان نشانی دانلود نامعتبر است."))
        if (host !in normalizedAllowedHosts) {
            return Result.failure(SecurityException("میزبان «$host» در فهرست دقیق منابع مجاز و معتبر مدل نیست."))
        }
        return Result.success(uri)
    }

    internal fun parseAndValidateContentRange(
        header: String?,
        expectedStartByte: Long,
        expectedTotalBytes: Long
    ): Result<ParsedContentRange> {
        val raw = header?.trim()
            ?: return Result.failure(IOException("پاسخ HTTP 206 فاقد هدر الزامی Content-Range است؛ ادامه دانلود برای حفظ سلامت فایل متوقف شد."))
        val match = CONTENT_RANGE_REGEX.matchEntire(raw)
            ?: return Result.failure(IOException("هدر Content-Range پاسخ سرور نامعتبر است و برای جلوگیری از خرابی فایل رد شد."))
        val start = match.groupValues[1].toLongOrNull()
            ?: return Result.failure(IOException("مقدار شروع در هدر Content-Range نامعتبر است."))
        val end = match.groupValues[2].toLongOrNull()
            ?: return Result.failure(IOException("مقدار پایان در هدر Content-Range نامعتبر است."))
        val totalStr = match.groupValues[3]
        val total = if (totalStr == "*") null else totalStr.toLongOrNull()
            ?: return Result.failure(IOException("مقدار کل حجم در هدر Content-Range نامعتبر است."))

        if (start != expectedStartByte) {
            return Result.failure(IOException("نقطه شروع بازگشتی سرور ($start) با فایل نیمه‌تمام محلی ($expectedStartByte) مطابقت ندارد."))
        }
        if (end < start) {
            return Result.failure(IOException("بازه بایت در هدر Content-Range نامعتبر است."))
        }
        if (total != null && end >= total) {
            return Result.failure(IOException("بازه Content-Range از طول کل اعلام‌شده فراتر رفته است."))
        }
        if (expectedTotalBytes > 0L && total != null && total != expectedTotalBytes) {
            return Result.failure(IOException("اندازه کل اعلام‌شده سرور ($total) با اندازه رسمی فایل مدل ($expectedTotalBytes) مطابقت ندارد."))
        }
        if (total != null && total > maxDownloadBytes) {
            return Result.failure(IOException("اندازه فایل اعلام‌شده توسط سرور از سقف مجاز بیشتر است."))
        }
        return Result.success(ParsedContentRange(startByte = start, endByte = end, totalBytes = total))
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

    suspend fun downloadToStaging(
        spec: ModelSpec,
        requireUnmeteredNetwork: Boolean = false
    ): Result<File> = withContext(Dispatchers.IO) {
        val rawUrl = spec.downloadUrl
        if (!spec.canDirectDownload || rawUrl.isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalStateException("دانلود مستقیم HTTPS برای این مدل فعال نیست؛ از ورود فایل محلی SAF استفاده کنید.")
            )
        }

        if (requireUnmeteredNetwork && !networkPolicy.isUnmeteredNetworkAvailable()) {
            val err = WifiOnlyRequiredException()
            updateProgress(
                ModelDownloadProgress(
                    modelId = spec.id,
                    status = ModelDownloadStatus.FAILED,
                    bytesDownloaded = storageManager.stagingPartFile(spec.id).takeIf { it.exists() }?.length() ?: 0L,
                    totalBytes = spec.fileSizeBytes,
                    messageFa = err.message
                )
            )
            return@withContext Result.failure(err)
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

        val effectiveByteCeiling = if (spec.fileSizeBytes > 0L) {
            minOf(spec.fileSizeBytes, maxDownloadBytes)
        } else {
            maxDownloadBytes
        }

        pauseFlags[spec.id] = false
        cancelFlags[spec.id] = false

        val partFile = storageManager.stagingPartFile(spec.id)
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (existingBytes > effectiveByteCeiling) {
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
                    HttpURLConnection.HTTP_PARTIAL -> {
                        if (existingBytes <= 0L) {
                            throw IOException("پاسخ غیرمنتظره HTTP 206 بدون درخواست ادامه دانلود دریافت شد.")
                        }
                        parseAndValidateContentRange(
                            header = response.contentRange,
                            expectedStartByte = existingBytes,
                            expectedTotalBytes = spec.fileSizeBytes
                        ).getOrThrow()
                        true
                    }
                    HttpURLConnection.HTTP_OK -> {
                        if (existingBytes > 0L) {
                            partFile.delete()
                            existingBytes = 0L
                        }
                        false
                    }
                    else -> throw IOException("خطای سرور هنگام دریافت مدل (کد ${response.responseCode}).")
                }

                if (response.contentLength > 0L) {
                    val projectedTotal = if (appendMode) existingBytes + response.contentLength else response.contentLength
                    if (projectedTotal > effectiveByteCeiling) {
                        throw IOException("حجم اعلام‌شده سرور ($projectedTotal بایت) از سقف مجاز فایل مدل بیشتر است.")
                    }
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

                        if (downloaded + read > effectiveByteCeiling) {
                            fos.flush()
                            fos.close()
                            storageManager.discardCorruptedStagingFile(partFile, spec.id, "STREAM_EXCEEDED_BYTE_CEILING")
                            throw IOException("حجم دریافت‌شده از سقف مجاز فایل مدل بیشتر شد؛ فایل معیوب حذف گردید.")
                        }

                        fos.write(buffer, 0, read)
                        downloaded += read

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
                val resolved = runCatching { URI(currentUrl).resolve(loc).toString() }.getOrElse {
                    throw SecurityException("نشانی تغییر مسیر نامعتبر است.")
                }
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

    class WifiOnlyRequiredException : IOException(
        "دانلود مدل فقط از طریق شبکه Wi-Fi فعال است. به Wi-Fi متصل شوید یا گزینه «فقط روی Wi-Fi» را غیرفعال کنید."
    )

    companion object {
        const val MAX_REDIRECT_HOPS = 5
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 8L * 1024L * 1024L * 1024L // 8 GiB hard safety ceiling

        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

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
