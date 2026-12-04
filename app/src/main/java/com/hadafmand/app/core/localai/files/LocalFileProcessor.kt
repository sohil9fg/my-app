package com.hadafmand.app.core.localai.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class SupportedLocalFileType(
    val extension: String,
    val labelFa: String,
    val mimeTypes: Set<String>
) {
    TXT("txt", "متن ساده (TXT)", setOf("text/plain")),
    CSV("csv", "جدول داده‌ای (CSV)", setOf("text/csv", "text/comma-separated-values", "application/csv")),
    DOCX(
        "docx",
        "سند ورد (DOCX)",
        setOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    ),
    PDF("pdf", "سند PDF (دارای لایه متنی)", setOf("application/pdf"))
}

data class ExtractedLocalFile(
    val displayName: String,
    val fileType: SupportedLocalFileType,
    val mimeType: String,
    val originalSizeBytes: Long,
    val extractedText: String,
    val previewSnippet: String,
    val wasTruncated: Boolean,
    val totalPages: Int? = null,
    val extractedPages: Int? = null
)

sealed class LocalFileExtractionResult {
    data class Success(val document: ExtractedLocalFile) : LocalFileExtractionResult()
    data class Rejected(val code: String, val reasonFa: String) : LocalFileExtractionResult()
}

/**
 * 100% offline, hardened local document text extractor for TXT, CSV, DOCX, and text-layer PDF.
 *
 * Security & Honesty guarantees:
 * - Zero network access.
 * - Validates MIME type, extension, AND binary magic bytes.
 * - Defends against oversized files, ZIP Slip, Zip Bombs, and XXE.
 * - Explicitly rejects encrypted PDF/DOCX files.
 * - Explicitly rejects scanned / image-only PDFs (no fake OCR claims).
 */
class LocalFileProcessor(
    private val context: Context? = null,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val maxExtractedChars: Int = DEFAULT_MAX_EXTRACTED_CHARS,
    private val maxPdfPages: Int = DEFAULT_MAX_PDF_PAGES
) {
    init {
        context?.let { ctx ->
            if (pdfBoxInitialized.compareAndSet(false, true)) {
                runCatching { PDFBoxResourceLoader.init(ctx.applicationContext) }
            }
        }
    }

    suspend fun extractFromSafUri(
        context: Context,
        uri: Uri,
        explicitMimeType: String? = null
    ): LocalFileExtractionResult = withContext(Dispatchers.IO) {
        if (pdfBoxInitialized.compareAndSet(false, true)) {
            runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
        }
        val resolver = context.contentResolver
        val mime = (explicitMimeType ?: resolver.getType(uri)).orEmpty().lowercase()
        val (displayName, reportedSize) = queryDisplayNameAndSize(context, uri)

        if (reportedSize != null && reportedSize > maxFileSizeBytes) {
            return@withContext LocalFileExtractionResult.Rejected(
                code = "FILE_TOO_LARGE",
                reasonFa = "حجم فایل بیشتر از سقف مجاز (${maxFileSizeBytes / (1024 * 1024)} مگابایت) است."
            )
        }

        val stream = resolver.openInputStream(uri)
            ?: return@withContext LocalFileExtractionResult.Rejected(
                code = "UNREADABLE_URI",
                reasonFa = "امکان باز کردن فایل انتخاب‌شده وجود ندارد."
            )

        stream.use { input ->
            extractFromStream(
                inputStream = input,
                displayName = displayName,
                mimeType = mime
            )
        }
    }

    suspend fun extractFromStream(
        inputStream: InputStream,
        displayName: String,
        mimeType: String
    ): LocalFileExtractionResult = withContext(Dispatchers.IO) {
        val safeName = displayName.trim().ifBlank { "document" }.take(120)
        val normalizedMime = mimeType.trim().lowercase()
        val detectedType = resolveSupportedType(safeName, normalizedMime)
            ?: return@withContext LocalFileExtractionResult.Rejected(
                code = "UNSUPPORTED_FILE_TYPE",
                reasonFa = "قالب این فایل پشتیبانی نمی‌شود. قالب‌های مجاز: TXT، CSV، DOCX و PDF متنی."
            )

        val bytes = readBoundedBytes(inputStream, maxFileSizeBytes)
            ?: return@withContext LocalFileExtractionResult.Rejected(
                code = "FILE_TOO_LARGE",
                reasonFa = "حجم فایل از سقف مجاز (${maxFileSizeBytes / (1024 * 1024)} مگابایت) بیشتر است."
            )

        if (bytes.isEmpty()) {
            return@withContext LocalFileExtractionResult.Rejected(
                code = "EMPTY_FILE",
                reasonFa = "فایل انتخاب‌شده خالی است."
            )
        }

        val result = when (detectedType) {
            SupportedLocalFileType.TXT,
            SupportedLocalFileType.CSV -> extractPlainText(bytes, safeName, detectedType, normalizedMime)
            SupportedLocalFileType.DOCX -> extractDocx(bytes, safeName, normalizedMime)
            SupportedLocalFileType.PDF -> extractPdf(bytes, safeName, normalizedMime)
        }

        when (result) {
            is LocalFileExtractionResult.Success -> LocalAiSafeLogger.info(
                component = "LocalFileProcessor",
                event = "file_extracted",
                metadata = mapOf(
                    "type" to result.document.fileType.name,
                    "bytes" to result.document.originalSizeBytes,
                    "chars" to result.document.extractedText.length,
                    "truncated" to result.document.wasTruncated
                )
            )
            is LocalFileExtractionResult.Rejected -> LocalAiSafeLogger.warn(
                component = "LocalFileProcessor",
                event = "file_rejected",
                metadata = mapOf("code" to result.code, "type" to detectedType.name)
            )
        }
        result
    }

    private fun extractPlainText(
        bytes: ByteArray,
        displayName: String,
        type: SupportedLocalFileType,
        mimeType: String
    ): LocalFileExtractionResult {
        // Reject disguised binary formats (PDF, ZIP, ELF, PNG, JPEG, NUL bytes)
        if (hasMagicPrefix(bytes, PDF_MAGIC) || hasMagicPrefix(bytes, ZIP_MAGIC) || containsBinaryNulls(bytes)) {
            return LocalFileExtractionResult.Rejected(
                code = "BINARY_DISGUISED_AS_TEXT",
                reasonFa = "محتوای فایل با فرمت متنی سازگار نیست (فایل باینری شناسایی شد)."
            )
        }
        val decoded = String(bytes, StandardCharsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()

        if (decoded.isBlank()) {
            return LocalFileExtractionResult.Rejected(
                code = "EMPTY_TEXT",
                reasonFa = "متن قابل استخراجی در فایل یافت نشد."
            )
        }

        val truncated = decoded.length > maxExtractedChars
        val finalText = if (truncated) decoded.take(maxExtractedChars) else decoded
        return LocalFileExtractionResult.Success(
            ExtractedLocalFile(
                displayName = displayName,
                fileType = type,
                mimeType = mimeType.ifBlank { type.mimeTypes.first() },
                originalSizeBytes = bytes.size.toLong(),
                extractedText = finalText,
                previewSnippet = finalText.take(PREVIEW_SNIPPET_CHARS),
                wasTruncated = truncated
            )
        )
    }

    private fun extractDocx(
        bytes: ByteArray,
        displayName: String,
        mimeType: String
    ): LocalFileExtractionResult {
        // Detect OLE2 encrypted Office container (D0 CF 11 E0)
        if (hasMagicPrefix(bytes, OLE2_MAGIC)) {
            return LocalFileExtractionResult.Rejected(
                code = "ENCRYPTED_OR_LEGACY_DOC",
                reasonFa = "این سند رمزگذاری شده یا در قالب قدیمی DOC است و پشتیبانی نمی‌شود."
            )
        }
        if (!hasMagicPrefix(bytes, ZIP_MAGIC)) {
            return LocalFileExtractionResult.Rejected(
                code = "INVALID_DOCX_MAGIC",
                reasonFa = "فایل انتخاب‌شده ساختار معتبر DOCX ندارد."
            )
        }

        var documentXmlBytes: ByteArray? = null
        var totalUncompressed = 0L
        var entryCount = 0

        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        return LocalFileExtractionResult.Rejected(
                            code = "ZIP_BOMB_ENTRIES",
                            reasonFa = "ساختار فایل DOCX غیرعادی است و به دلایل امنیتی رد شد."
                        )
                    }
                    val entryName = entry.name
                    if (entryName.contains("..") || entryName.startsWith("/") || entryName.contains('\\')) {
                        return LocalFileExtractionResult.Rejected(
                            code = "ZIP_SLIP_DETECTED",
                            reasonFa = "مسیر ناامن در ساختار آرشیو DOCX شناسایی و مسدود شد."
                        )
                    }
                    if (entryName.equals("EncryptedPackage", ignoreCase = true) ||
                        entryName.equals("EncryptionInfo", ignoreCase = true)
                    ) {
                        return LocalFileExtractionResult.Rejected(
                            code = "ENCRYPTED_DOCX",
                            reasonFa = "فایل DOCX رمزگذاری شده است و قابل استخراج نیست."
                        )
                    }

                    val targetCapture = entryName.equals("word/document.xml", ignoreCase = true)
                    val baos = if (targetCapture) ByteArrayOutputStream() else null
                    val buf = ByteArray(8192)
                    var entryBytes = 0L
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        entryBytes += read
                        totalUncompressed += read
                        if (entryBytes > MAX_DOCX_XML_UNCOMPRESSED_BYTES ||
                            totalUncompressed > MAX_DOCX_TOTAL_UNCOMPRESSED_BYTES
                        ) {
                            return LocalFileExtractionResult.Rejected(
                                code = "ZIP_BOMB_SIZE",
                                reasonFa = "حجم بازشده فایل DOCX بیش از حد مجاز است و مسدود شد."
                            )
                        }
                        baos?.write(buf, 0, read)
                    }
                    if (targetCapture && baos != null) {
                        documentXmlBytes = baos.toByteArray()
                    }
                    zis.closeEntry()
                }
            }
        } catch (e: Exception) {
            return LocalFileExtractionResult.Rejected(
                code = "MALFORMED_DOCX",
                reasonFa = "فایل DOCX خراب است یا ساختار استانداردی ندارد."
            )
        }

        val xmlBytes = documentXmlBytes
            ?: return LocalFileExtractionResult.Rejected(
                code = "MISSING_DOCUMENT_XML",
                reasonFa = "بخش متنی word/document.xml در فایل DOCX یافت نشد."
            )

        if (containsForbiddenXmlDtd(xmlBytes)) {
            return LocalFileExtractionResult.Rejected(
                code = "DOCX_DTD_FORBIDDEN",
                reasonFa = "اعلان‌های ناامن DTD/ENTITY در ساختار XML فایل DOCX شناسایی و مسدود شد."
            )
        }

        val extracted = runCatching { parseDocxDocumentXml(xmlBytes) }.getOrElse { err ->
            if (err is SecurityException) {
                return LocalFileExtractionResult.Rejected(
                    code = "DOCX_DTD_FORBIDDEN",
                    reasonFa = "اعلان‌های ناامن DTD/ENTITY در ساختار XML فایل DOCX شناسایی و مسدود شد."
                )
            }
            return LocalFileExtractionResult.Rejected(
                code = "DOCX_XML_PARSE_ERROR",
                reasonFa = "خطا در خواندن متن ساختار XML فایل DOCX."
            )
        }.trim()

        if (extracted.isBlank()) {
            return LocalFileExtractionResult.Rejected(
                code = "EMPTY_DOCX_TEXT",
                reasonFa = "متن قابل استخراجی در فایل DOCX وجود ندارد."
            )
        }

        val truncated = extracted.length > maxExtractedChars
        val finalText = if (truncated) extracted.take(maxExtractedChars) else extracted
        return LocalFileExtractionResult.Success(
            ExtractedLocalFile(
                displayName = displayName,
                fileType = SupportedLocalFileType.DOCX,
                mimeType = mimeType.ifBlank { SupportedLocalFileType.DOCX.mimeTypes.first() },
                originalSizeBytes = bytes.size.toLong(),
                extractedText = finalText,
                previewSnippet = finalText.take(PREVIEW_SNIPPET_CHARS),
                wasTruncated = truncated
            )
        )
    }

    internal fun containsForbiddenXmlDtd(xmlBytes: ByteArray): Boolean {
        val text = String(xmlBytes, StandardCharsets.UTF_8)
        return FORBIDDEN_XML_DTD_REGEX.containsMatchIn(text)
    }

    private fun parseDocxDocumentXml(xmlBytes: ByteArray): String {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        }
        val parser = factory.newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false) }
        runCatching { parser.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { parser.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        parser.setInput(ByteArrayInputStream(xmlBytes), StandardCharsets.UTF_8.name())

        val sb = StringBuilder()
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT && sb.length <= maxExtractedChars + 128) {
            when (eventType) {
                XmlPullParser.DOCDECL -> throw SecurityException("DOCX DTD declaration is forbidden")
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "t" -> {
                            val text = parser.nextText()
                            if (text.isNotEmpty()) sb.append(text)
                        }
                        "tab" -> sb.append('\t')
                        "br", "cr" -> sb.append('\n')
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p" && sb.isNotEmpty() && sb.last() != '\n') {
                        sb.append('\n')
                    }
                }
            }
            eventType = parser.next()
        }
        return sb.toString()
    }

    private fun extractPdf(
        bytes: ByteArray,
        displayName: String,
        mimeType: String
    ): LocalFileExtractionResult {
        if (!hasMagicPrefix(bytes, PDF_MAGIC)) {
            return LocalFileExtractionResult.Rejected(
                code = "INVALID_PDF_MAGIC",
                reasonFa = "فایل انتخاب‌شده هدر معتبر PDF ندارد."
            )
        }

        return try {
            PDDocument.load(ByteArrayInputStream(bytes)).use { document ->
                if (document.isEncrypted) {
                    return LocalFileExtractionResult.Rejected(
                        code = "ENCRYPTED_PDF",
                        reasonFa = "این فایل PDF رمزگذاری شده است و قابل استخراج نیست."
                    )
                }
                val totalPages = document.numberOfPages
                if (totalPages <= 0) {
                    return LocalFileExtractionResult.Rejected(
                        code = "EMPTY_PDF",
                        reasonFa = "فایل PDF فاقد صفحه است."
                    )
                }
                val pagesToExtract = minOf(totalPages, maxPdfPages)
                val stripper = PDFTextStripper().apply {
                    startPage = 1
                    endPage = pagesToExtract
                    sortByPosition = true
                }
                val rawText = stripper.getText(document)
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .trim()

                val meaningfulChars = rawText.count { !it.isWhitespace() }
                if (meaningfulChars < MIN_EXTRACTABLE_PDF_CHARS) {
                    return LocalFileExtractionResult.Rejected(
                        code = "SCANNED_OR_IMAGE_ONLY_PDF",
                        reasonFa = "این PDF فاقد لایه متنی قابل استخراج است (احتمالاً اسکن‌شده یا تصویری است). در این نسخه قابلیت OCR داخلی فعال نیست."
                    )
                }

                val truncatedByPages = totalPages > maxPdfPages
                val truncatedByChars = rawText.length > maxExtractedChars
                val finalText = if (truncatedByChars) rawText.take(maxExtractedChars) else rawText
                LocalFileExtractionResult.Success(
                    ExtractedLocalFile(
                        displayName = displayName,
                        fileType = SupportedLocalFileType.PDF,
                        mimeType = mimeType.ifBlank { "application/pdf" },
                        originalSizeBytes = bytes.size.toLong(),
                        extractedText = finalText,
                        previewSnippet = finalText.take(PREVIEW_SNIPPET_CHARS),
                        wasTruncated = truncatedByPages || truncatedByChars,
                        totalPages = totalPages,
                        extractedPages = pagesToExtract
                    )
                )
            }
        } catch (e: InvalidPasswordException) {
            LocalFileExtractionResult.Rejected(
                code = "ENCRYPTED_PDF",
                reasonFa = "این فایل PDF دارای رمز عبور است و قابل خواندن نیست."
            )
        } catch (e: Exception) {
            LocalFileExtractionResult.Rejected(
                code = "MALFORMED_PDF",
                reasonFa = "خواندن فایل PDF ناموفق بود؛ ممکن است فایل آسیب دیده باشد."
            )
        }
    }

    private fun resolveSupportedType(fileName: String, mimeType: String): SupportedLocalFileType? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        SupportedLocalFileType.entries.firstOrNull { mimeType in it.mimeTypes }?.let { byMime ->
            if (ext.isBlank() || ext == byMime.extension) return byMime
        }
        return SupportedLocalFileType.entries.firstOrNull { it.extension == ext }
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

    private fun hasMagicPrefix(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }

    private fun containsBinaryNulls(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 4096)
        for (i in 0 until sampleLen) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long?> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
        var size: Long? = null
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return name to size
    }

    companion object {
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 10L * 1024L * 1024L // 10 MB
        const val DEFAULT_MAX_EXTRACTED_CHARS = 24_000
        const val DEFAULT_MAX_PDF_PAGES = 40
        const val MIN_EXTRACTABLE_PDF_CHARS = 15
        const val PREVIEW_SNIPPET_CHARS = 220
        private const val MAX_ZIP_ENTRIES = 250
        private const val MAX_DOCX_XML_UNCOMPRESSED_BYTES = 8L * 1024L * 1024L
        private const val MAX_DOCX_TOTAL_UNCOMPRESSED_BYTES = 16L * 1024L * 1024L

        private val PDF_MAGIC = "%PDF-".toByteArray(StandardCharsets.US_ASCII)
        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        private val OLE2_MAGIC = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())
        private val FORBIDDEN_XML_DTD_REGEX = Regex(
            pattern = """<!\s*(DOCTYPE|ENTITY)\b""",
            options = setOf(RegexOption.IGNORE_CASE)
        )

        private val pdfBoxInitialized = AtomicBoolean(false)

        val SAF_MIME_TYPES: Array<String> = arrayOf(
            "text/plain",
            "text/csv",
            "text/comma-separated-values",
            "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
    }
}
