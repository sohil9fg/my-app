package com.hadafmand.app.localai

import com.hadafmand.app.core.localai.model.ArtifactPinStatus
import com.hadafmand.app.core.localai.model.HttpDownloadStream
import com.hadafmand.app.core.localai.model.ModelDownloader
import com.hadafmand.app.core.localai.model.ModelHttpClient
import com.hadafmand.app.core.localai.model.ModelInstallResult
import com.hadafmand.app.core.localai.model.ModelInstaller
import com.hadafmand.app.core.localai.model.ModelSpec
import com.hadafmand.app.core.localai.model.ModelStorageManager
import com.hadafmand.app.core.localai.model.ModelTask
import com.hadafmand.app.core.localai.model.ModelValidator
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelDownloadInstallAndSafTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestAesCryptoProvider : LocalAiCryptoProvider {
        override val isHardwareKeystoreBacked: Boolean = false
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val iv = ByteArray(12) { (it + 3).toByte() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(associatedData)
            val ct = cipher.doFinal(plaintext)
            return byteArrayOf(1) + iv + ct
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(1, 13)
            val body = ciphertext.copyOfRange(13, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(associatedData)
            return cipher.doFinal(body)
        }
    }

    private fun makeFakeLiteRtLmBytes(payloadSize: Int = 4096, fillByte: Byte = 0x2A): ByteArray {
        val header = "LITERTLM".toByteArray(Charsets.US_ASCII)
        val bytes = ByteArray(payloadSize) { fillByte }
        System.arraycopy(header, 0, bytes, 0, header.size)
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun makeTestSpec(
        id: String = "test-model",
        bytes: ByteArray,
        url: String = "https://huggingface.co/litert-community/test/resolve/0123456789abcdef0123456789abcdef01234567/test.litertlm",
        shaOverride: String? = null
    ): ModelSpec = ModelSpec(
        id = id,
        displayName = "Test LiteRT Model",
        displayNameFa = "مدل تستی",
        version = "1.0",
        repository = "litert-community/test",
        immutableRevision = "0123456789abcdef0123456789abcdef01234567",
        fileName = "test.litertlm",
        downloadUrl = url,
        fileSizeBytes = bytes.size.toLong(),
        sha256 = shaOverride ?: sha256Hex(bytes),
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(ModelTask.TEXT_CHAT),
        supportsVision = false,
        requiredRuntimeVersion = "0.18.0",
        minTotalRamBytes = 2L * 1024 * 1024 * 1024,
        minAvailableRamBytes = 1L * 1024 * 1024 * 1024,
        minFreeStorageBytes = 100L * 1024 * 1024,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain"),
        requiredTier = DeviceCapabilityTier.BASIC,
        limitationsFa = emptyList(),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    @Test
    fun downloader_enforcesHttpsOnly_hostAllowlist_andRedirectValidation() = runTest {
        val storage = ModelStorageManager(tempFolder.newFolder("ai_sec"), TestAesCryptoProvider())
        val payload = makeFakeLiteRtLmBytes()

        val redirectToEvilClient = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                return HttpDownloadStream(
                    responseCode = 302,
                    contentLength = 0,
                    redirectLocation = "https://evil.example.com/payload.litertlm",
                    inputStream = null,
                    closeAction = {}
                )
            }
        }
        val downloader = ModelDownloader(storage, httpClient = redirectToEvilClient)

        assertTrue(downloader.validateUrlAllowed("http://huggingface.co/model.litertlm").isFailure)
        assertTrue(downloader.validateUrlAllowed("https://untrusted.example.org/model.litertlm").isFailure)
        assertTrue(downloader.validateUrlAllowed("https://huggingface.co/litert-community/m.litertlm").isSuccess)

        val spec = makeTestSpec(bytes = payload)
        val result = downloader.downloadToStaging(spec)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
    }

    @Test
    fun downloadInterruption_andHttp206Resume_completesAndValidatesSha256() = runTest {
        val storage = ModelStorageManager(tempFolder.newFolder("ai_resume"), TestAesCryptoProvider())
        val payload = makeFakeLiteRtLmBytes(payloadSize = 8192)
        val splitPoint = 3000
        var attempt = 0
        val observedRanges = mutableListOf<Long>()

        val flakyClient = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                attempt++
                observedRanges += rangeStartByte
                if (attempt == 1) {
                    val failingStream = object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            if (pos >= splitPoint) throw IOException("Simulated network drop")
                            return payload[pos++].toInt() and 0xFF
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= splitPoint) throw IOException("Simulated network drop")
                            val toCopy = minOf(len, splitPoint - pos)
                            System.arraycopy(payload, pos, b, off, toCopy)
                            pos += toCopy
                            return toCopy
                        }
                    }
                    return HttpDownloadStream(200, payload.size.toLong(), null, failingStream) {}
                } else {
                    val start = rangeStartByte.toInt()
                    val remaining = payload.copyOfRange(start, payload.size)
                    return HttpDownloadStream(
                        responseCode = 206,
                        contentLength = remaining.size.toLong(),
                        redirectLocation = null,
                        inputStream = ByteArrayInputStream(remaining),
                        contentRange = "bytes $start-${payload.size - 1}/${payload.size}",
                        closeAction = {}
                    )
                }
            }
        }

        val downloader = ModelDownloader(storage, httpClient = flakyClient)
        val validator = ModelValidator(minValidFileBytes = 1024L)
        val installer = ModelInstaller(storage, validator)
        val spec = makeTestSpec(bytes = payload)

        // Attempt 1 drops mid-stream and preserves `.part`
        val firstAttempt = downloader.downloadToStaging(spec)
        assertTrue(firstAttempt.isFailure)
        val partFile = storage.stagingPartFile(spec.id)
        assertTrue(partFile.exists())
        assertEquals(splitPoint.toLong(), partFile.length())

        // Attempt 2 resumes from byte 3000 via HTTP 206
        val secondAttempt = downloader.downloadToStaging(spec)
        assertTrue(secondAttempt.isSuccess)
        assertEquals(listOf(0L, splitPoint.toLong()), observedRanges)

        val installRes = installer.installDownloadedArtifact(spec, secondAttempt.getOrThrow())
        assertTrue(installRes is ModelInstallResult.Success)
        val record = (installRes as ModelInstallResult.Success).record
        val activeFile = storage.resolveModelFile(record)!!
        assertArrayEquals(payload, activeFile.readBytes())
    }

    @Test
    fun invalidChecksum_andCorruptFile_rejected_andPreviousHealthyModelPreserved() = runTest {
        val storage = ModelStorageManager(tempFolder.newFolder("ai_atomic"), TestAesCryptoProvider())
        val validator = ModelValidator(minValidFileBytes = 1024L)
        val installer = ModelInstaller(storage, validator)

        // 1. Install a valid healthy model first
        val healthyBytes = makeFakeLiteRtLmBytes(payloadSize = 4096, fillByte = 0x11)
        val healthySpec = makeTestSpec(id = "qwen-test", bytes = healthyBytes)
        val healthyInstall = installer.importFromStream(
            inputStream = ByteArrayInputStream(healthyBytes),
            targetSpec = healthySpec,
            displayFileName = healthySpec.fileName
        )
        assertTrue(healthyInstall is ModelInstallResult.Success)
        val healthyRecord = (healthyInstall as ModelInstallResult.Success).record
        val activeFile = storage.resolveModelFile(healthyRecord)!!

        // 2. Attempt replacement with wrong SHA-256 (corrupted download)
        val corruptedBytes = makeFakeLiteRtLmBytes(payloadSize = 4096, fillByte = 0x55)
        val badInstall = installer.importFromStream(
            inputStream = ByteArrayInputStream(corruptedBytes),
            targetSpec = healthySpec, // expects healthyBytes SHA-256
            displayFileName = healthySpec.fileName
        )
        assertTrue(badInstall is ModelInstallResult.Failure)
        assertEquals("CHECKSUM_MISMATCH", (badInstall as ModelInstallResult.Failure).code)

        // 3. Attempt replacement with non-LiteRT-LM garbage file
        val garbageBytes = ByteArray(4096) { 0x7F }
        val garbageInstall = installer.importFromStream(
            inputStream = ByteArrayInputStream(garbageBytes),
            targetSpec = null,
            displayFileName = "fake.litertlm"
        )
        assertTrue(garbageInstall is ModelInstallResult.Failure)
        assertEquals("INVALID_FORMAT_HEADER", (garbageInstall as ModelInstallResult.Failure).code)

        // 4. Verify previous healthy model is STILL intact on disk and in registry
        assertTrue(activeFile.exists())
        assertArrayEquals(healthyBytes, activeFile.readBytes())
        assertEquals(healthyRecord.sha256Hex, storage.getInstalledModel("qwen-test")?.sha256Hex)
    }

    @Test
    fun verifiedModelDeletion_physicallyDeletesFileAndClearsRegistry() = runTest {
        val storage = ModelStorageManager(tempFolder.newFolder("ai_delete"), TestAesCryptoProvider())
        val validator = ModelValidator(minValidFileBytes = 1024L)
        val installer = ModelInstaller(storage, validator)

        val bytes = makeFakeLiteRtLmBytes(payloadSize = 2048)
        val spec = makeTestSpec(id = "delete-me", bytes = bytes)
        val installed = installer.importFromStream(ByteArrayInputStream(bytes), spec, spec.fileName)
        val record = (installed as ModelInstallResult.Success).record
        val file = storage.resolveModelFile(record)!!
        assertTrue(file.exists())

        val deletion = storage.deleteModel("delete-me")
        assertTrue(deletion.filePhysicallyDeleted)
        assertEquals(bytes.size.toLong(), deletion.freedBytes)
        assertFalse(file.exists())
        assertTrue(storage.refreshRegistry().isEmpty())
    }
}
