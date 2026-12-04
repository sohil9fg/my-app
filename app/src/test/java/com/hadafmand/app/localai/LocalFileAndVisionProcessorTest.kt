package com.hadafmand.app.localai

import android.graphics.Bitmap
import com.hadafmand.app.core.localai.files.LocalFileExtractionResult
import com.hadafmand.app.core.localai.files.LocalFileProcessor
import com.hadafmand.app.core.localai.files.SupportedLocalFileType
import com.hadafmand.app.core.localai.vision.VisionPrepareResult
import com.hadafmand.app.core.localai.vision.VisionProcessor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalFileAndVisionProcessorTest {

    private lateinit var processor: LocalFileProcessor
    private val visionProcessor = VisionProcessor(maxDimensionPx = 512)

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        PDFBoxResourceLoader.init(ctx)
        processor = LocalFileProcessor(context = ctx, maxPdfPages = 3)
    }

    @Test
    fun txtAndCsv_extractOfflineCleanly_andRejectDisguisedBinary() = runTest {
        val txt = "خلاصه فصل اول فیزیک دهم\nاندازه‌گیری و یکاها"
        val txtRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(txt.toByteArray(StandardCharsets.UTF_8)),
            displayName = "physics.txt",
            mimeType = "text/plain"
        )
        assertTrue(txtRes is LocalFileExtractionResult.Success)
        val doc = (txtRes as LocalFileExtractionResult.Success).document
        assertEquals(SupportedLocalFileType.TXT, doc.fileType)
        assertTrue(doc.extractedText.contains("فیزیک دهم"))

        val csv = "درس,نمره\nریاضی,19.5\nفیزیک,18"
        val csvRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(csv.toByteArray(StandardCharsets.UTF_8)),
            displayName = "grades.csv",
            mimeType = "text/csv"
        )
        assertTrue(csvRes is LocalFileExtractionResult.Success)
        assertEquals(SupportedLocalFileType.CSV, (csvRes as LocalFileExtractionResult.Success).document.fileType)

        // Binary NUL disguised as .txt must be rejected
        val binary = byteArrayOf(0x00, 0x01, 0x02, 0x00, 0x55)
        val badTxt = processor.extractFromStream(
            inputStream = ByteArrayInputStream(binary),
            displayName = "evil.txt",
            mimeType = "text/plain"
        )
        assertTrue(badTxt is LocalFileExtractionResult.Rejected)
        assertEquals("BINARY_DISGUISED_AS_TEXT", (badTxt as LocalFileExtractionResult.Rejected).code)
    }

    @Test
    fun docx_extractsValidDocumentXml_andRejectsMalformedZipSlipAndEncrypted() = runTest {
        val validDocx = buildZipBytes(
            mapOf(
                "word/document.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:r><w:t>تمرین ریاضی فصل دوم</w:t></w:r></w:p>
                        <w:p><w:r><w:t>انتگرال و مشتق</w:t></w:r></w:p>
                      </w:body>
                    </w:document>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            )
        )
        val ok = processor.extractFromStream(
            inputStream = ByteArrayInputStream(validDocx),
            displayName = "math.docx",
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
        assertTrue(ok is LocalFileExtractionResult.Success)
        val text = (ok as LocalFileExtractionResult.Success).document.extractedText
        assertTrue(text.contains("تمرین ریاضی"))
        assertTrue(text.contains("انتگرال و مشتق"))

        // ZIP Slip rejection
        val zipSlipDocx = buildZipBytes(
            mapOf(
                "../../evil.txt" to "pwn".toByteArray(),
                "word/document.xml" to "<w:document/>".toByteArray()
            )
        )
        val slipRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(zipSlipDocx),
            displayName = "slip.docx",
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
        assertTrue(slipRes is LocalFileExtractionResult.Rejected)
        assertEquals("ZIP_SLIP_DETECTED", (slipRes as LocalFileExtractionResult.Rejected).code)

        // Encrypted DOCX rejection
        val encryptedDocx = buildZipBytes(
            mapOf("EncryptedPackage" to byteArrayOf(1, 2, 3, 4))
        )
        val encRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(encryptedDocx),
            displayName = "locked.docx",
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
        assertTrue(encRes is LocalFileExtractionResult.Rejected)
        assertEquals("ENCRYPTED_DOCX", (encRes as LocalFileExtractionResult.Rejected).code)

        // Malformed non-ZIP DOCX
        val malformed = processor.extractFromStream(
            inputStream = ByteArrayInputStream("NOT A ZIP".toByteArray()),
            displayName = "broken.docx",
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        )
        assertTrue(malformed is LocalFileExtractionResult.Rejected)
        assertEquals("INVALID_DOCX_MAGIC", (malformed as LocalFileExtractionResult.Rejected).code)
    }

    @Test
    fun pdf_extractsTextLayer_capsLargePages_andRejectsScannedAndEncryptedPdfs() = runTest {
        // 1. Valid text-layer PDF
        val textPdfBytes = createPdfBytes(pages = listOf("Physics chapter 1 energy conservation laws and practice exercises."))
        val okRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(textPdfBytes),
            displayName = "notes.pdf",
            mimeType = "application/pdf"
        )
        assertTrue(okRes is LocalFileExtractionResult.Success)
        val doc = (okRes as LocalFileExtractionResult.Success).document
        assertEquals(SupportedLocalFileType.PDF, doc.fileType)
        assertTrue(doc.extractedText.contains("energy conservation"))
        assertFalse(doc.wasTruncated)

        // 2. Large PDF exceeding maxPdfPages (3) gets cleanly capped & marked truncated
        val largePdfBytes = createPdfBytes(
            pages = (1..5).map { "Page $it detailed mathematics summary text for students." }
        )
        val largeRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(largePdfBytes),
            displayName = "big_book.pdf",
            mimeType = "application/pdf"
        )
        assertTrue(largeRes is LocalFileExtractionResult.Success)
        val largeDoc = (largeRes as LocalFileExtractionResult.Success).document
        assertTrue(largeDoc.wasTruncated)
        assertEquals(5, largeDoc.totalPages)
        assertEquals(3, largeDoc.extractedPages)

        // 3. Scanned / image-only PDF (blank text layer) MUST be explicitly rejected — no fake OCR
        val scannedPdfBytes = createPdfBytes(pages = listOf(""))
        val scannedRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(scannedPdfBytes),
            displayName = "scanned_scan.pdf",
            mimeType = "application/pdf"
        )
        assertTrue(scannedRes is LocalFileExtractionResult.Rejected)
        assertEquals("SCANNED_OR_IMAGE_ONLY_PDF", (scannedRes as LocalFileExtractionResult.Rejected).code)

        // 4. Encrypted PDF MUST be rejected cleanly
        val encryptedPdfBytes = createPdfBytes(
            pages = listOf("Secret exam questions"),
            encryptPassword = "secret"
        )
        val encRes = processor.extractFromStream(
            inputStream = ByteArrayInputStream(encryptedPdfBytes),
            displayName = "secret.pdf",
            mimeType = "application/pdf"
        )
        assertTrue(encRes is LocalFileExtractionResult.Rejected)
        assertEquals("ENCRYPTED_PDF", (encRes as LocalFileExtractionResult.Rejected).code)
    }

    @Test
    fun unsupportedFileType_isRejectedClearly() = runTest {
        val res = processor.extractFromStream(
            inputStream = ByteArrayInputStream("binary".toByteArray()),
            displayName = "archive.exe",
            mimeType = "application/octet-stream"
        )
        assertTrue(res is LocalFileExtractionResult.Rejected)
        assertEquals("UNSUPPORTED_FILE_TYPE", (res as LocalFileExtractionResult.Rejected).code)
    }

    @Test
    fun visionProcessor_preparesValidImageOnVisionModel_andBlocksOnTextOnlyModel() = runTest {
        val bmp = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        bmp.recycle()
        val jpegBytes = baos.toByteArray()

        // Hard-blocked on text-only model
        val blocked = visionProcessor.prepareFromStream(
            inputStream = ByteArrayInputStream(jpegBytes),
            displayName = "homework.jpg",
            mimeType = "image/jpeg",
            activeModelSupportsVision = false
        )
        assertTrue(blocked is VisionPrepareResult.Rejected)
        assertEquals("VISION_NOT_SUPPORTED_BY_MODEL", (blocked as VisionPrepareResult.Rejected).code)

        // Downsampled and ready on vision-capable model
        val ready = visionProcessor.prepareFromStream(
            inputStream = ByteArrayInputStream(jpegBytes),
            displayName = "homework.jpg",
            mimeType = "image/jpeg",
            activeModelSupportsVision = true
        )
        assertTrue(ready is VisionPrepareResult.Ready)
        val img = (ready as VisionPrepareResult.Ready).image
        assertTrue(img.widthPx <= 512)
        assertTrue(img.heightPx <= 512)
        assertTrue(img.jpegBytes.isNotEmpty())

        // Invalid magic bytes rejected
        val invalidImg = visionProcessor.prepareFromStream(
            inputStream = ByteArrayInputStream("NOT AN IMAGE".toByteArray()),
            displayName = "fake.jpg",
            mimeType = "image/jpeg",
            activeModelSupportsVision = true
        )
        assertTrue(invalidImg is VisionPrepareResult.Rejected)
        assertEquals("INVALID_IMAGE_FORMAT", (invalidImg as VisionPrepareResult.Rejected).code)
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createPdfBytes(pages: List<String>, encryptPassword: String? = null): ByteArray {
        val baos = ByteArrayOutputStream()
        PDDocument().use { doc ->
            for (content in pages) {
                val page = PDPage()
                doc.addPage(page)
                if (content.isNotEmpty()) {
                    PDPageContentStream(doc, page).use { stream ->
                        stream.beginText()
                        stream.setFont(PDType1Font.HELVETICA, 12f)
                        stream.newLineAtOffset(50f, 700f)
                        stream.showText(content)
                        stream.endText()
                    }
                }
            }
            if (encryptPassword != null) {
                val policy = StandardProtectionPolicy(encryptPassword, encryptPassword, AccessPermission())
                policy.encryptionKeyLength = 128
                doc.protect(policy)
            }
            doc.save(baos)
        }
        return baos.toByteArray()
    }
}
