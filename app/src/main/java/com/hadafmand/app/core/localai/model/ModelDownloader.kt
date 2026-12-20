package com.hadafmand.app.core.localai.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext
import kotlin.random.Random

enum class ModelDownloadStatus { IDLE, DOWNLOADING, RETRYING, PAUSED, VALIDATING, INSTALLING, COMPLETED, FAILED, CANCELLED }

data class ModelDownloadProgress(
    val modelId: String,
    val status: ModelDownloadStatus = ModelDownloadStatus.IDLE,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val messageFa: String? = null
) {
    val fraction: Float get() = if (totalBytes > 0L)
        (bytesDownloaded.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}

fun interface DownloadNetworkPolicy { fun isUnmeteredNetworkAvailable(): Boolean }

class AndroidDownloadNetworkPolicy(private val context: Context) : DownloadNetworkPolicy {
    override fun isUnmeteredNetworkAvailable(): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && !cm.isActiveNetworkMetered &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}

data class ParsedContentRange(val startByte: Long, val endByte: Long, val totalBytes: Long?)

data class HttpDownloadStream(
    val responseCode: Int,
    val contentLength: Long,
    val redirectLocation: String?,
    val inputStream: InputStream?,
    val contentRange: String? = null,
    val contentEncoding: String? = null,
    val retryAfter: String? = null,
    val closeAction: () -> Unit
) : AutoCloseable {
    override fun close() {
        // Disconnect first to unblock a read in another thread.
        runCatching { closeAction() }
        runCatching { inputStream?.close() }
    }
}

interface ModelHttpClient {
    @Throws(IOException::class) fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream
    fun cancelOpenRequest(threadId: Long) = Unit
}

class UrlConnectionModelHttpClient(
    private val connectTimeoutMs: Int = 45_000,
    private val readTimeoutMs: Int = 90_000
) : ModelHttpClient {
    private val connections = ConcurrentHashMap<Long, HttpURLConnection>()
    override fun cancelOpenRequest(threadId: Long) { connections[threadId]?.disconnect() }

    override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "Hadafmand-Android-LocalAI/3.0")
            setRequestProperty("Accept-Encoding", "identity")
            if (rangeStartByte > 0L) setRequestProperty("Range", "bytes=$rangeStartByte-")
        }
        val threadId = Thread.currentThread().id
        connections[threadId] = conn
        try {
            val code = conn.responseCode
            return HttpDownloadStream(
                responseCode = code, contentLength = conn.contentLengthLong,
                redirectLocation = conn.getHeaderField("Location"),
                inputStream = if (code == 200 || code == 206) conn.inputStream else null,
                contentRange = conn.getHeaderField("Content-Range"),
                contentEncoding = conn.getHeaderField("Content-Encoding"),
                retryAfter = conn.getHeaderField("Retry-After"),
                closeAction = { connections.remove(threadId, conn); conn.disconnect() }
            )
        } catch (t: Throwable) {
            connections.remove(threadId, conn)
            conn.disconnect()
            throw t
        }
    }
}

/** HTTPS transport only. Model identity and final full-file SHA-256 are independent of the provider. */
class ModelDownloader(
    private val storageManager: ModelStorageManager,
    private val httpClient: ModelHttpClient = UrlConnectionModelHttpClient(),
    allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS,
    private val maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    private val networkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy { true },
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
    private val jitter: (Long) -> Long = { bound -> Random.nextLong(bound + 1) },
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val normalizedAllowedHosts = allowedHosts.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    private val _progress = MutableStateFlow<Map<String, ModelDownloadProgress>>(emptyMap())
    val progressFlow: StateFlow<Map<String, ModelDownloadProgress>> = _progress.asStateFlow()
    private class Transfer {
        @Volatile var pause = false
        @Volatile var cancel = false
        @Volatile var response: HttpDownloadStream? = null
        @Volatile var openingThread: Long? = null
    }
    private val transfers = ConcurrentHashMap<String, Transfer>()
    private val interruptScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun validateUrlAllowed(rawUrl: String): Result<URI> = runCatching {
        val uri = try { URI(rawUrl.trim()) } catch (_: Exception) { throw SecurityException("نشانی دانلود نامعتبر است.") }
        if (!uri.scheme.equals("https", true) || !uri.rawUserInfo.isNullOrEmpty() ||
            (uri.port != -1 && uri.port != 443) || uri.fragment != null ||
            uri.host?.lowercase(Locale.ROOT) !in normalizedAllowedHosts) {
            throw SecurityException("نشانی یا میزبان دانلود در فهرست دقیق HTTPS مجاز نیست.")
        }
        uri
    }

    internal fun parseAndValidateContentRange(header: String?, expectedStartByte: Long, expectedTotalBytes: Long): Result<ParsedContentRange> = runCatching {
        val match = header?.trim()?.let { CONTENT_RANGE_REGEX.matchEntire(it) }
            ?: throw DownloadProtocolException("پاسخ HTTP 206 فاقد Content-Range معتبر است.")
        val start = match.groupValues[1].toLongOrNull() ?: throw DownloadProtocolException("شروع بازه نامعتبر است.")
        val end = match.groupValues[2].toLongOrNull() ?: throw DownloadProtocolException("پایان بازه نامعتبر است.")
        val total = match.groupValues[3].toLongOrNull() ?: throw DownloadProtocolException("حجم کل بازه باید مشخص باشد.")
        if (start != expectedStartByte || start < 0 || end < start || end >= total || total != expectedTotalBytes || total > maxDownloadBytes) {
            throw DownloadProtocolException("بازه پاسخ سرور با فایل نیمه‌تمام و اندازهٔ رسمی مدل مطابقت ندارد.")
        }
        ParsedContentRange(start, end, total)
    }

    suspend fun awaitAllowedNetwork(wifiOnly: () -> Boolean) {
        while (wifiOnly() && !networkPolicy.isUnmeteredNetworkAvailable()) delay(1000L)
    }

    private fun interrupt(transfer: Transfer) {
        interruptScope.launch {
            do {
                transfer.openingThread?.let { httpClient.cancelOpenRequest(it) }
                transfer.response?.close()
                if (transfer.openingThread != null) delay(25L)
            } while (transfer.openingThread != null && (transfer.pause || transfer.cancel))
        }
    }
    fun requestPause(modelId: String) { transfers[modelId]?.let { it.pause = true; interrupt(it) } }
    fun requestCancel(modelId: String) {
        val active = transfers[modelId]
        if (active != null) {
            active.cancel = true
            interrupt(active)
        } else {
            // No writer owns this file. Active writers alone remove their partial after closing it.
            val part = storageManager.stagingPartFile(modelId)
            val cleared = !part.exists() || part.delete()
            metadataFile(part).delete()
            updateProgress(ModelDownloadProgress(modelId, if (cleared) ModelDownloadStatus.CANCELLED else ModelDownloadStatus.FAILED,
                messageFa = if (cleared) "دانلود لغو و فایل موقت حذف شد." else "حذف فایل موقت کامل نشد؛ دوباره تلاش کنید."))
        }
    }

    /** One transport attempt; retained for deterministic low-level callers. Production uses downloadWithRetry. */
    suspend fun downloadToStaging(spec: ModelSpec, requireUnmeteredNetwork: Boolean = false): Result<File> =
        download(spec, { requireUnmeteredNetwork }, listOfNotNull(spec.downloadUrl?.let { ModelDownloadSource(ModelDownloadSourceId.HUGGING_FACE, it) }), 1)

    suspend fun downloadWithRetry(
        spec: ModelSpec,
        requireUnmeteredNetwork: () -> Boolean,
        sources: List<ModelDownloadSource>,
        maxAttempts: Int = 6
    ): Result<File> = download(spec, requireUnmeteredNetwork, sources, maxAttempts.coerceIn(1, 6))

    private suspend fun download(spec: ModelSpec, wifiOnly: () -> Boolean, sources: List<ModelDownloadSource>, attempts: Int): Result<File> = withContext(Dispatchers.IO) {
        if (!spec.canDirectDownload || sources.isEmpty() || spec.fileSizeBytes > maxDownloadBytes) {
            return@withContext Result.failure(IllegalStateException("دانلود مستقیم این مدل فعال نیست؛ فایل معتبر را با SAF وارد کنید."))
        }
        val transfer = Transfer()
        if (transfers.putIfAbsent(spec.id, transfer) != null) return@withContext Result.failure(IllegalStateException("دانلود این مدل هم‌اکنون فعال است."))
        val part = storageManager.stagingPartFile(spec.id)
        try {
            preparePartial(spec, part)
            var lastError: Exception? = null
            var attempt = 0
            var sourceIndex = 0
            var consecutiveFailures = 0
            var renewedExpiredLink = false
            while (attempt < attempts) {
                checkControl(transfer, part, wifiOnly)
                coroutineContext.ensureActive()
                val source = sources[sourceIndex]
                try {
                    validateUrlAllowed(source.url).getOrThrow()
                    while (part.length() < spec.fileSizeBytes) {
                        checkControl(transfer, part, wifiOnly)
                        emitProgress(spec, part, ModelDownloadStatus.DOWNLOADING, "در حال دریافت از ${source.id.labelFa}…")
                        transferAttempt(spec, source, part, transfer, wifiOnly)
                    }
                    checkControl(transfer, part, wifiOnly)
                    verifyCompletedArtifact(spec, part)
                    emitProgress(spec, part, ModelDownloadStatus.VALIDATING, "دریافت کامل شد؛ اندازه و SHA-256 تأیید شد.")
                    return@withContext Result.success(part)
                } catch (e: Exception) {
                    checkControl(transfer, part, wifiOnly)
                    if (e is CancellationException) throw e
                    lastError = e
                    attempt++
                    val expiredLink = e is HttpStatusException && e.code == 403 && !renewedExpiredLink
                    if (expiredLink) renewedExpiredLink = true
                    else if (!isRetryable(e)) throw e
                    if (attempt >= attempts) break
                    consecutiveFailures++
                    if (consecutiveFailures >= 2 && sources.size > 1) {
                        sourceIndex = (sourceIndex + 1) % sources.size
                        consecutiveFailures = 0
                    }
                    val serverWait = (e as? HttpStatusException)?.retryAfterMs ?: 0L
                    // Long Retry-After is persisted as a pause, never shortened into a retry storm.
                    if (serverWait > 60_000L) throw RetryLaterException(serverWait)
                    val waitMs = maxOf(serverWait, jitter(minOf(60_000L, 2_000L * (1L shl (attempt - 1)))))
                    emitProgress(spec, part, ModelDownloadStatus.RETRYING, "اتصال قطع شد؛ تلاش ${attempt + 1} از $attempts پس از ${waitMs / 1000} ثانیه…")
                    var remaining = waitMs
                    while (remaining > 0L) {
                        checkControl(transfer, part, wifiOnly)
                        val slice = minOf(remaining, 250L)
                        retryDelay(slice)
                        remaining -= slice
                    }
                }
            }
            throw lastError ?: IOException("دریافت مدل ناموفق بود.")
        } catch (e: CancellationException) {
            if (transfer.cancel) {
                val cleared = !part.exists() || part.delete()
                metadataFile(part).delete()
                emitProgress(spec, part, if (cleared) ModelDownloadStatus.CANCELLED else ModelDownloadStatus.FAILED,
                    if (cleared) "دانلود لغو و فایل موقت حذف شد." else "حذف فایل موقت کامل نشد.")
            } else emitProgress(spec, part, ModelDownloadStatus.PAUSED, "دانلود متوقف شد؛ بایت‌های ذخیره‌شده قابل ادامه‌اند.")
            throw e
        } catch (e: Exception) {
            if (e is DownloadIntegrityException) {
                // A complete-but-corrupt artifact cannot be resumed safely. Remove only the
                // invalid payload; the identity sidecar remains so a later attempt starts at 0
                // with the same pinned artifact.
                storageManager.discardCorruptedStagingFile(part, spec.id, e.code)
            }
            val status = when (e) {
                is UserCancelledDownload -> {
                    val removed = !part.exists() || part.delete()
                    metadataFile(part).delete()
                    if (removed) ModelDownloadStatus.CANCELLED else ModelDownloadStatus.FAILED
                }
                is PausedDownloadException, is WifiOnlyRequiredException, is RetryLaterException -> ModelDownloadStatus.PAUSED
                else -> ModelDownloadStatus.FAILED
            }
            emitProgress(spec, part, status, e.message ?: "دریافت ناموفق بود؛ پیشرفت محفوظ است.")
            LocalAiSafeLogger.error("ModelDownloader", "download_stopped", e, mapOf("modelId" to spec.id))
            Result.failure(e)
        } finally {
            transfer.response?.close()
            transfer.openingThread?.let { httpClient.cancelOpenRequest(it) }
            transfers.remove(spec.id, transfer)
        }
    }

    private fun preparePartial(spec: ModelSpec, part: File) {
        val metadata = metadataFile(part)
        var metadataMatches = false
        if (metadata.exists()) {
            val identity = runCatching { JSONObject(metadata.readText()) }.getOrNull()
            if (identity == null || identity.optString("sha256") != spec.sha256 || identity.optLong("size") != spec.fileSizeBytes) {
                check(storageManager.discardCorruptedStagingFile(part, spec.id, "ARTIFACT_CHANGED"))
                check(metadata.delete()) { "حذف هویت قدیمی دانلود ممکن نشد." }
            } else metadataMatches = true
        }
        if (part.exists() && (part.length() > spec.fileSizeBytes || (part.length() >= 8 && !hasValidLiteRtLmHeader(part)))) {
            check(storageManager.discardCorruptedStagingFile(part, spec.id, "INVALID_PARTIAL"))
        }
        if (metadataMatches) return
        val tmp = File(metadata.parentFile, metadata.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(JSONObject().put("version", 1).put("sha256", spec.sha256).put("size", spec.fileSizeBytes).toString().toByteArray())
            out.fd.sync()
        }
        check(tmp.renameTo(metadata)) { "امکان ذخیرهٔ هویت دانلود ناتمام وجود ندارد." }
    }

    private suspend fun checkControl(t: Transfer, part: File, wifiOnly: () -> Boolean) {
        if (t.cancel) throw UserCancelledDownload()
        if (t.pause) throw PausedDownloadException(part.length())
        coroutineContext.ensureActive()
        if (wifiOnly() && !networkPolicy.isUnmeteredNetworkAvailable()) throw WifiOnlyRequiredException()
    }

    private suspend fun transferAttempt(spec: ModelSpec, source: ModelDownloadSource, part: File, t: Transfer, wifiOnly: () -> Boolean) {
        val start = part.length()
        val response = openWithValidatedRedirects(source, start, t, part, wifiOnly)
        t.response = response
        try { response.use { r ->
            checkControl(t, part, wifiOnly)
            if (!r.contentEncoding.isNullOrBlank() && !r.contentEncoding.equals("identity", true)) {
                throw DownloadProtocolException("پاسخ فشرده برای ادامهٔ بایتی دانلود مجاز نیست.")
            }
            val partial = r.responseCode == 206
            val expectedBody = when (r.responseCode) {
                206 -> {
                    if (start == 0L) throw DownloadProtocolException("پاسخ 206 بدون درخواست ادامه دریافت شد.")
                    val range = parseAndValidateContentRange(r.contentRange, start, spec.fileSizeBytes).getOrThrow()
                    range.endByte - range.startByte + 1L
                }
                200 -> spec.fileSizeBytes
                416 -> {
                    if (part.length() == spec.fileSizeBytes && r.contentRange == "bytes */${spec.fileSizeBytes}") return
                    throw DownloadProtocolException("بازهٔ فایل نیمه‌تمام توسط سرور پذیرفته نشد؛ بایت‌ها حفظ شدند.")
                }
                else -> throw HttpStatusException(r.responseCode, parseRetryAfter(r.retryAfter))
            }
            if (r.contentLength >= 0 && r.contentLength != expectedBody) throw DownloadProtocolException("طول پاسخ با بازه و اندازهٔ مدل سازگار نیست.")
            val input = r.inputStream ?: throw IOException("پاسخ فاقد جریان داده است.")
            val prefix = if (!partial && start > 0) start else 0L
            if (prefix > 0) comparePrefix(input, part, prefix, t, wifiOnly)
            var received = prefix
            var sinceSync = 0L
            val buffer = ByteArray(64 * 1024)
            diskWrite { FileOutputStream(part, true) }.use { out ->
                try {
                    while (true) {
                        checkControl(t, part, wifiOnly)
                        val count = input.read(buffer)
                        checkControl(t, part, wifiOnly)
                        if (count < 0) break
                        if (count == 0) continue
                        if (count.toLong() > expectedBody - received || count.toLong() > spec.fileSizeBytes - part.length()) {
                            // Preserve the previously validated prefix; remove only this invalid response's bytes.
                            throw DownloadProtocolException("پاسخ بیش از بازهٔ اعلام‌شده داده فرستاد.")
                        }
                        diskWrite { out.write(buffer, 0, count) }
                        received += count
                        sinceSync += count
                        if (sinceSync >= 4L * 1024 * 1024) { diskWrite { out.fd.sync() }; sinceSync = 0 }
                        if (sinceSync % (256 * 1024) < count || part.length() == spec.fileSizeBytes) {
                            emitProgress(spec, part, ModelDownloadStatus.DOWNLOADING, "در حال دانلود مدل…")
                        }
                    }
                } finally { diskWrite { out.flush(); out.fd.sync() } }
            }
            if (received != expectedBody) throw IOException("اتصال پیش از تکمیل پاسخ قطع شد؛ بایت‌ها ذخیره شدند.")
        } } catch (e: DownloadProtocolException) {
            if (start == 0L) storageManager.discardCorruptedStagingFile(part, spec.id, "INVALID_HTTP_BODY")
            else if (part.exists() && part.length() > start) RandomAccessFile(part, "rw").use { it.setLength(start); it.fd.sync() }
            throw e
        } finally { t.response = null }
    }

    private suspend fun comparePrefix(input: InputStream, part: File, count: Long, t: Transfer, wifiOnly: () -> Boolean) {
        part.inputStream().use { local ->
            val remote = ByteArray(64 * 1024)
            val saved = ByteArray(remote.size)
            var remaining = count
            while (remaining > 0L) {
                checkControl(t, part, wifiOnly)
                val n = input.read(remote, 0, minOf(remote.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("پاسخ پیش از تطبیق فایل نیمه‌تمام قطع شد.")
                if (n == 0) continue
                var offset = 0
                while (offset < n) {
                    val read = local.read(saved, offset, n - offset)
                    if (read <= 0) throw DownloadProtocolException("فایل نیمه‌تمام هم‌زمان تغییر کرد.")
                    offset += read
                }
                for (i in 0 until n) if (remote[i] != saved[i]) throw DownloadProtocolException("منبع، بایت‌های متفاوتی ارائه کرد؛ فایل نیمه‌تمام حفظ شد.")
                remaining -= n
            }
        }
    }

    private suspend fun openWithValidatedRedirects(source: ModelDownloadSource, offset: Long, t: Transfer, part: File, wifiOnly: () -> Boolean): HttpDownloadStream {
        var current = source.url
        for (hop in 0..MAX_REDIRECT_HOPS) {
            checkControl(t, part, wifiOnly)
            val uri = validateUrlAllowed(current).getOrThrow()
            if (uri.host.lowercase(Locale.ROOT) !in ModelDownloadSources.redirectHosts(source)) throw SecurityException("تغییر مسیر خارج از منابع مجاز این فراهم‌کننده است.")
            t.openingThread = Thread.currentThread().id
            val r = try { httpClient.openGet(current, offset) } finally { t.openingThread = null }
            t.response = r
            if (r.responseCode !in setOf(301, 302, 303, 307, 308)) return r
            val location = r.redirectLocation
            r.close()
            t.response = null
            if (location.isNullOrBlank()) throw SecurityException("تغییر مسیر بدون مقصد معتبر است.")
            current = try { uri.resolve(location).toString() } catch (_: Exception) { throw SecurityException("مقصد تغییر مسیر نامعتبر است.") }
        }
        throw SecurityException("تعداد تغییر مسیرهای دانلود بیش از حد مجاز است.")
    }

    private inline fun <T> diskWrite(block: () -> T): T = try { block() }
        catch (e: IOException) { throw StorageWriteException(e) }

    private fun isRetryable(e: Exception): Boolean = when (e) {
        is SSLException, is SecurityException, is DownloadProtocolException, is StorageWriteException -> false
        is HttpStatusException -> e.code == 408 || e.code == 429 || e.code in setOf(500, 502, 503, 504)
        else -> e is IOException
    }
    private fun parseRetryAfter(raw: String?): Long {
        if (raw == null) return 0
        raw.trim().toLongOrNull()?.let { return it.coerceIn(0, Long.MAX_VALUE / 1000) * 1000 }
        return runCatching {
            val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT"); isLenient = false }
            ((format.parse(raw)?.time ?: nowMillis()) - nowMillis()).coerceAtLeast(0L)
        }.getOrDefault(0L)
    }
    private fun verifyCompletedArtifact(spec: ModelSpec, part: File) {
        if (!part.exists() || !part.isFile || part.length() != spec.fileSizeBytes) {
            throw DownloadIntegrityException(
                code = "SIZE_MISMATCH",
                message = "اندازهٔ فایل نهایی با اندازهٔ رسمی مدل مطابقت ندارد."
            )
        }
        val expectedSha = spec.sha256?.trim()?.lowercase(Locale.ROOT)
            ?: throw DownloadIntegrityException("MISSING_SHA256", "هش SHA-256 مدل مشخص نشده است.")
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(part).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
            }
        }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (actualSha != expectedSha) {
            throw DownloadIntegrityException("CHECKSUM_MISMATCH", "SHA-256 فایل نهایی با پین رسمی مدل مطابقت ندارد.")
        }
    }

    private fun metadataFile(part: File) = File(part.parentFile, part.name + ".metadata")
    private fun hasValidLiteRtLmHeader(file: File): Boolean = runCatching {
        val bytes = ByteArray(8)
        file.inputStream().use { it.read(bytes) == 8 && String(bytes, Charsets.US_ASCII) == "LITERTLM" }
    }.getOrDefault(false)
    private fun emitProgress(spec: ModelSpec, part: File, status: ModelDownloadStatus, message: String) =
        updateProgress(ModelDownloadProgress(spec.id, status, if (part.exists()) part.length() else 0L, spec.fileSizeBytes, message))
    private fun updateProgress(progress: ModelDownloadProgress) { _progress.update { it + (progress.modelId to progress) } }
    internal fun updateExternalStatus(progress: ModelDownloadProgress) = updateProgress(progress)
    internal fun restoreResumableProgress(spec: ModelSpec, bytesDownloaded: Long) {
        if (transfers.containsKey(spec.id) || _progress.value[spec.id]?.status in setOf(ModelDownloadStatus.DOWNLOADING, ModelDownloadStatus.RETRYING, ModelDownloadStatus.VALIDATING, ModelDownloadStatus.INSTALLING)) return
        updateProgress(ModelDownloadProgress(spec.id, ModelDownloadStatus.PAUSED, bytesDownloaded, spec.fileSizeBytes, "دانلود ناتمام بازیابی شد؛ برای ادامه ضربه بزنید."))
    }

    class PausedDownloadException(val bytesSaved: Long) : IOException("دانلود متوقف شد؛ $bytesSaved بایت ذخیره شده است.")
    class WifiOnlyRequiredException : IOException("دانلود مدل فقط با Wi-Fi بدون تعرفه فعال است. به Wi-Fi متصل شوید یا «فقط روی Wi-Fi» را غیرفعال کنید.")
    private class UserCancelledDownload : IOException("دانلود توسط شما لغو شد.")
    private class HttpStatusException(val code: Int, val retryAfterMs: Long) : IOException("پاسخ HTTP ناموفق بود: $code")
    private class RetryLaterException(ms: Long) : IOException("سرور درخواست انتظار ${ms / 1000} ثانیه‌ای کرده است؛ بایت‌ها حفظ شدند و می‌توانید بعداً ادامه دهید.")
    private class StorageWriteException(cause: IOException) : IOException("نوشتن فایل مدل روی حافظه ممکن نشد؛ فضای آزاد و سلامت حافظه را بررسی کنید.", cause)
    private class DownloadProtocolException(message: String) : IOException(message)
    internal class DownloadIntegrityException(
        val code: String,
        message: String
    ) : IOException(message)

    companion object {
        const val MAX_REDIRECT_HOPS = 5
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 8L * 1024 * 1024 * 1024
        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
        val DEFAULT_ALLOWED_HOSTS = ModelDownloadSources.huggingFaceHosts + "hf-mirror.com"
    }
}
