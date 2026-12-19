package com.hadafmand.app.localai

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.localai.imagegeneration.EncryptedGeneratedImageStore
import com.hadafmand.app.core.localai.imagegeneration.GeneratedImageOutput
import com.hadafmand.app.core.localai.imagegeneration.ImageGenerationModelPin
import com.hadafmand.app.core.localai.imagegeneration.ImageGenerationUnavailableReason
import com.hadafmand.app.core.localai.imagegeneration.InstalledImageGenerationModel
import com.hadafmand.app.core.localai.imagegeneration.InstalledImageGenerationModelProvider
import com.hadafmand.app.core.localai.imagegeneration.NoInstalledImageGenerationModelProvider
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationCoordinator
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationEngine
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationEngineFactory
import com.hadafmand.app.core.localai.imagegeneration.SecureGeneratedImageStore
import com.hadafmand.app.core.localai.imagegeneration.StoredGeneratedImage
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.model.ModelInstallSource
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.profiler.DeviceHardwareSnapshot
import com.hadafmand.app.core.localai.profiler.DeviceTelemetryProvider
import com.hadafmand.app.core.localai.profiler.DeviceThermalLevel
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import com.hadafmand.app.core.localai.runtime.ActiveAccelerator
import com.hadafmand.app.core.localai.runtime.InferencePrompt
import com.hadafmand.app.core.localai.runtime.LocalInferenceBackend
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.RuntimeInitConfig
import com.hadafmand.app.core.localai.runtime.RuntimeInitResult
import com.hadafmand.app.core.localai.runtime.SessionCreateConfig
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineImageGenerationCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class RecordingRuntimeBackend(
        private val events: MutableList<String>
    ) : LocalInferenceBackend {
        var failNextEngineClose = false
        var initCalls = 0

        @Volatile
        private var engineInitialized = false

        @Volatile
        private var sessionAlive = false

        override val isEngineInitialized: Boolean get() = engineInitialized
        override val isSessionAlive: Boolean get() = sessionAlive
        override val isVisionBackendReady: Boolean get() = false

        override fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult {
            check(!engineInitialized) { "A second heavy runtime was loaded before unloading the first." }
            initCalls++
            engineInitialized = true
            events += "LLM_LOAD"
            return RuntimeInitResult(ActiveAccelerator.CPU, null, 1L)
        }

        override fun createConversationSession(config: SessionCreateConfig) {
            sessionAlive = true
        }

        override fun streamResponse(prompt: InferencePrompt): Flow<String> = flow {
            emit("text")
        }

        override fun cancelActiveProcess() {
            sessionAlive = false
        }

        override fun closeConversationSession() {
            sessionAlive = false
            events += "LLM_CLOSE_SESSION"
        }

        override fun closeEngine() {
            events += "LLM_CLOSE_ENGINE"
            if (failNextEngineClose) {
                failNextEngineClose = false
                throw IllegalStateException("Simulated LLM unload failure")
            }
            engineInitialized = false
        }
    }

    private class RecordingImageEngineFactory(
        private val events: MutableList<String>
    ) : OfflineImageGenerationEngineFactory {
        override val engineId: String = TEST_ENGINE_ID
        override val engineVersion: String = TEST_ENGINE_VERSION

        var createCalls = 0

        override fun create(modelFile: File): OfflineImageGenerationEngine {
            check(modelFile.isFile)
            createCalls++
            events += "IMAGE_ENGINE_LOAD"
            return object : OfflineImageGenerationEngine {
                override suspend fun generate(prompt: String): GeneratedImageOutput {
                    events += "IMAGE_GENERATE"
                    return GeneratedImageOutput(VALID_PNG, "image/png")
                }

                override fun close() {
                    events += "IMAGE_ENGINE_CLOSE"
                }
            }
        }
    }

    private class RecordingOutputStore(
        private val events: MutableList<String>
    ) : SecureGeneratedImageStore {
        var storeCalls = 0

        override suspend fun store(output: GeneratedImageOutput): StoredGeneratedImage {
            storeCalls++
            events += "STORE_OUTPUT"
            return StoredGeneratedImage("generated-test-id", output.mimeType)
        }
    }

    private class TestCryptoProvider : LocalAiCryptoProvider {
        override val isHardwareKeystoreBacked: Boolean = false
        private val key = SecretKeySpec(ByteArray(32) { (it * 5 + 2).toByte() }, "AES")

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val iv = ByteArray(12) { (it + 11).toByte() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(associatedData)
            return byteArrayOf(1) + iv + cipher.doFinal(plaintext)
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

    private fun profiler(
        availableRamBytes: Long = 6L * GB,
        freeStorageBytes: Long = 10L * GB,
        pressure: MemoryPressureLevel = MemoryPressureLevel.LOW
    ): DeviceCapabilityProfiler {
        val hardware = DeviceHardwareSnapshot(
            totalRamBytes = 8L * GB,
            availableRamBytes = availableRamBytes,
            lowMemoryThresholdBytes = 512L * MB,
            isSystemLowMemory = false,
            memoryPressure = pressure,
            supportedAbis = listOf("arm64-v8a"),
            isArm64 = true,
            cpuCoreCount = 8,
            socModel = "TestSoC",
            freeInternalStorageBytes = freeStorageBytes,
            totalInternalStorageBytes = 64L * GB,
            androidSdkInt = 34,
            thermalStatus = DeviceThermalLevel.NONE,
            hasGpuAccelerationCandidate = true
        )
        return DeviceCapabilityProfiler(DeviceTelemetryProvider { hardware })
    }

    private fun createRuntime(
        events: MutableList<String>,
        folder: File,
        failNextEngineClose: Boolean = false
    ): Pair<LocalModelRuntime, RecordingRuntimeBackend> {
        val backend = RecordingRuntimeBackend(events).apply {
            this.failNextEngineClose = failNextEngineClose
        }
        return LocalModelRuntime(backend, File(folder, "runtime_cache")) to backend
    }

    private suspend fun loadTextModel(
        runtime: LocalModelRuntime,
        folder: File
    ) {
        val file = File(folder, "text.litertlm").apply { writeBytes(ByteArray(32)) }
        val record = InstalledModelRecord(
            modelId = "test-text",
            displayNameFa = "مدل متنی تست",
            version = "1",
            fileName = file.name,
            relativeFilePath = file.name,
            fileSizeBytes = file.length(),
            sha256Hex = "a".repeat(64),
            supportsVision = false,
            source = ModelInstallSource.HTTPS_CATALOG,
            installedAtUtcMillis = 1L
        )
        assertTrue(runtime.ensureModelLoaded(record, file, AcceleratorPreference.AUTO).isSuccess)
    }

    private fun imageModel(
        modelRoot: File,
        sha256Hex: String? = null
    ): InstalledImageGenerationModel {
        val file = File(modelRoot, "image-model.bin").apply {
            writeBytes(byteArrayOf(1, 4, 8, 15, 16, 23, 42))
        }
        val pin = ImageGenerationModelPin(
            modelId = "test-offline-image-model",
            fileSizeBytes = file.length(),
            sha256Hex = sha256Hex ?: calculateSha256Hex(file),
            licenseIdentifier = "Apache-2.0",
            licenseVerifiedOpen = true,
            minimumAndroidSdk = 24,
            supportedAbis = setOf("arm64-v8a"),
            minimumTotalRamBytes = 7L * GB,
            minimumAvailableRamBytes = 3L * GB,
            minimumFreeStorageBytes = 2L * GB,
            compatibleLiteRtLmVersion = DeviceHardwareSnapshot.RUNTIME_VERSION,
            engineId = TEST_ENGINE_ID,
            engineVersion = TEST_ENGINE_VERSION
        )
        return InstalledImageGenerationModel(pin, file)
    }

    private fun coordinator(
        runtime: LocalModelRuntime,
        modelRoot: File,
        model: InstalledImageGenerationModel?,
        engineFactory: OfflineImageGenerationEngineFactory?,
        deviceProfiler: DeviceCapabilityProfiler = profiler(),
        outputStore: SecureGeneratedImageStore = RecordingOutputStore(CopyOnWriteArrayList())
    ) = OfflineImageGenerationCoordinator(
        profiler = deviceProfiler,
        runtime = runtime,
        modelFilesRoot = modelRoot,
        modelProvider = if (model == null) {
            NoInstalledImageGenerationModelProvider
        } else {
            InstalledImageGenerationModelProvider { model }
        },
        engineFactory = engineFactory,
        outputStore = outputStore
    )

    @Test
    fun lowRamRejectsImageGenerationBeforeUnloadingOrLoadingAnEngine() = runBlocking {
        val root = tempFolder.newFolder("low_ram_model_root")
        val model = imageModel(root)
        val events = CopyOnWriteArrayList<String>()
        val (runtime, backend) = createRuntime(events, root)
        loadTextModel(runtime, root)
        val engineFactory = RecordingImageEngineFactory(events)
        val generator = coordinator(
            runtime = runtime,
            modelRoot = root,
            model = model,
            engineFactory = engineFactory,
            deviceProfiler = profiler(availableRamBytes = 2L * GB)
        )

        val result = generator.generate("a blue tree")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("رم آزاد"))
        assertEquals(1, backend.initCalls)
        assertFalse(events.contains("LLM_CLOSE_ENGINE"))
        assertEquals(0, engineFactory.createCalls)
        runtime.close()
    }

    @Test
    fun lowStorageRejectsImageGenerationBeforeLoadingAnEngine() = runBlocking {
        val root = tempFolder.newFolder("low_storage_model_root")
        val model = imageModel(root)
        val events = CopyOnWriteArrayList<String>()
        val (runtime, _) = createRuntime(events, root)
        val engineFactory = RecordingImageEngineFactory(events)
        val generator = coordinator(
            runtime = runtime,
            modelRoot = root,
            model = model,
            engineFactory = engineFactory,
            deviceProfiler = profiler(freeStorageBytes = 1L * GB)
        )

        val result = generator.generate("a blue tree")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("فضای داخلی آزاد"))
        assertEquals(0, engineFactory.createCalls)
        assertFalse(events.contains("IMAGE_ENGINE_LOAD"))
        runtime.close()
    }

    @Test
    fun imageEngineLoadsOnlyAfterLlmIsConfirmedUnloaded() = runBlocking {
        val root = tempFolder.newFolder("exclusive_model_root")
        val model = imageModel(root)
        val events = CopyOnWriteArrayList<String>()
        val (runtime, _) = createRuntime(events, root)
        loadTextModel(runtime, root)
        val engineFactory = RecordingImageEngineFactory(events)
        val outputStore = RecordingOutputStore(events)
        val generator = coordinator(
            runtime = runtime,
            modelRoot = root,
            model = model,
            engineFactory = engineFactory,
            outputStore = outputStore
        )

        val result = generator.generate("a blue tree")

        assertTrue(result.isSuccess)
        assertTrue(events.indexOf("LLM_CLOSE_ENGINE") < events.indexOf("IMAGE_ENGINE_LOAD"))
        assertTrue(events.indexOf("IMAGE_ENGINE_LOAD") < events.indexOf("IMAGE_GENERATE"))
        assertEquals(1, outputStore.storeCalls)
        assertTrue(runtime.isFullyUnloaded)
        runtime.close()
    }

    @Test
    fun llmUnloadFailurePreventsImageEngineCreation() = runBlocking {
        val root = tempFolder.newFolder("failed_unload_model_root")
        val model = imageModel(root)
        val events = CopyOnWriteArrayList<String>()
        val (runtime, backend) = createRuntime(events, root)
        loadTextModel(runtime, root)
        backend.failNextEngineClose = true
        val engineFactory = RecordingImageEngineFactory(events)
        val generator = coordinator(runtime, root, model, engineFactory)

        val result = generator.generate("a blue tree")

        assertTrue(result.isFailure)
        assertEquals(0, engineFactory.createCalls)
        assertFalse(events.contains("IMAGE_ENGINE_LOAD"))
        assertTrue(runtime.stateFlow.value.lastErrorFa.orEmpty().contains("آزادسازی کامل"))
        runtime.close()
    }

    @Test
    fun artifactWithoutVerifiedSha256IsRejectedBeforeRuntimeUnload() = runBlocking {
        val root = tempFolder.newFolder("unpinned_model_root")
        val verifiedModel = imageModel(root)
        val model = verifiedModel.copy(pin = verifiedModel.pin.copy(sha256Hex = null))
        val events = CopyOnWriteArrayList<String>()
        val (runtime, _) = createRuntime(events, root)
        loadTextModel(runtime, root)
        val engineFactory = RecordingImageEngineFactory(events)
        val generator = coordinator(runtime, root, model, engineFactory)

        val result = generator.generate("a blue tree")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("SHA-256"))
        assertFalse(events.contains("LLM_CLOSE_ENGINE"))
        assertEquals(0, engineFactory.createCalls)
        runtime.close()
    }

    @Test
    fun absenceOfPinnedModelIsReportedWithoutClaimingImageGenerationIsReady() = runBlocking {
        val root = tempFolder.newFolder("no_image_model_root")
        val events = CopyOnWriteArrayList<String>()
        val (runtime, _) = createRuntime(events, root)
        val generator = coordinator(
            runtime = runtime,
            modelRoot = root,
            model = null,
            engineFactory = null
        )

        val availability = generator.checkAvailability()

        assertFalse(availability.isAvailable)
        assertEquals(ImageGenerationUnavailableReason.MODEL_NOT_INSTALLED, availability.reason)
        assertTrue(availability.messageFa.contains("مدل تولید تصویر آفلاین"))
        assertTrue(availability.messageFa.contains("هیچ تصویری تولید"))
        assertFalse(events.contains("IMAGE_ENGINE_LOAD"))
        runtime.close()
    }

    @Test
    fun generatedOutputIsEncryptedAndStoredOnlyInAppNoBackupFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = EncryptedGeneratedImageStore(context, TestCryptoProvider())

        val stored = store.store(GeneratedImageOutput(VALID_PNG, "image/png"))
        val encryptedFile = File(store.storageDirectory, "generated_${stored.id}.enc")

        assertTrue(encryptedFile.isFile)
        assertTrue(
            encryptedFile.canonicalPath.startsWith(
                context.noBackupFilesDir.canonicalPath + File.separator
            )
        )
        assertFalse(encryptedFile.readBytes().contentEquals(VALID_PNG))
        assertArrayEquals(VALID_PNG, store.read(stored))
        assertTrue(store.delete(stored.id))
        assertFalse(encryptedFile.exists())
    }

    private fun calculateSha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val MB = 1024L * 1024L
        const val GB = 1024L * MB
        const val TEST_ENGINE_ID = "test-diffusion"
        const val TEST_ENGINE_VERSION = "test-1"
        val VALID_PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/r/8AAAAASUVORK5CYII="
        )
    }
}
