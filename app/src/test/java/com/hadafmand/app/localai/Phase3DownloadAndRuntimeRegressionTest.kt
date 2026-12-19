package com.hadafmand.app.localai

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.ArtifactPinStatus
import com.hadafmand.app.core.localai.model.HttpDownloadStream
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.model.ModelDownloadStatus
import com.hadafmand.app.core.localai.model.ModelDownloader
import com.hadafmand.app.core.localai.model.ModelHttpClient
import com.hadafmand.app.core.localai.model.ModelInstallResult
import com.hadafmand.app.core.localai.model.ModelInstallSource
import com.hadafmand.app.core.localai.model.ModelInstaller
import com.hadafmand.app.core.localai.model.ModelManager
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelSelector
import com.hadafmand.app.core.localai.model.ModelSpec
import com.hadafmand.app.core.localai.model.ModelStorageManager
import com.hadafmand.app.core.localai.model.ModelTask
import com.hadafmand.app.core.localai.model.ModelValidator
import com.hadafmand.app.core.localai.preferences.LocalAiPreferencesRepository
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityTier
import com.hadafmand.app.core.localai.profiler.DeviceHardwareSnapshot
import com.hadafmand.app.core.localai.profiler.DeviceTelemetryProvider
import com.hadafmand.app.core.localai.profiler.DeviceThermalLevel
import com.hadafmand.app.core.localai.profiler.MemoryPressureLevel
import com.hadafmand.app.core.localai.runtime.ActiveAccelerator
import com.hadafmand.app.core.localai.runtime.InferencePrompt
import com.hadafmand.app.core.localai.runtime.LiteRtLmRuntimeAdapter
import com.hadafmand.app.core.localai.runtime.LocalInferenceBackend
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.RuntimeInitConfig
import com.hadafmand.app.core.localai.runtime.RuntimeInitResult
import com.hadafmand.app.core.localai.runtime.SessionCreateConfig
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import com.hadafmand.app.core.localai.storage.ConversationMemoryStore
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import com.hadafmand.app.core.localai.vision.PreparedVisionImage
import com.hadafmand.app.domain.localai.LocalAIOrchestrator
import com.hadafmand.app.domain.localai.PendingAttachmentDraft
import com.hadafmand.app.domain.localai.PromptContextBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase3DownloadAndRuntimeRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var appScope: CoroutineScope
    private lateinit var cryptoProvider: LocalAiCryptoProvider

    private class TestCryptoProvider : LocalAiCryptoProvider {
        override val isHardwareKeystoreBacked: Boolean = false
        private val key = SecretKeySpec(ByteArray(32) { (it * 3 + 9).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val iv = ByteArray(12) { (it + 5).toByte() }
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

    private class RecordingRuntimeBackend : LocalInferenceBackend {
        val initConfigs = CopyOnWriteArrayList<RuntimeInitConfig>()
        val sessionConfigs = CopyOnWriteArrayList<SessionCreateConfig>()
        val prompts = CopyOnWriteArrayList<InferencePrompt>()
        val events = CopyOnWriteArrayList<String>()
        @Volatile var maxConcurrentEngines = 0
            private set

        @Volatile private var engineUp = false
        @Volatile private var sessionUp = false
        @Volatile private var visionUp = false

        override val isEngineInitialized: Boolean get() = engineUp
        override val isSessionAlive: Boolean get() = sessionUp
        override val isVisionBackendReady: Boolean get() = visionUp

        override fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult {
            check(!engineUp) { "A second model engine was initialized before the first was closed." }
            initConfigs += config
            events += "MODEL_INIT:${config.modelId}"
            events += "INIT:${config.acceleratorPreference.name}:${config.maxNumTokens}"
            engineUp = true
            maxConcurrentEngines = maxOf(maxConcurrentEngines, 1)
            visionUp = config.supportsVision
            val actualTextAcc = when (config.acceleratorPreference) {
                AcceleratorPreference.GPU_PREFERRED -> ActiveAccelerator.GPU
                AcceleratorPreference.AUTO,
                AcceleratorPreference.CPU_ONLY -> ActiveAccelerator.CPU
            }
            return RuntimeInitResult(
                textAccelerator = actualTextAcc,
                visionAccelerator = if (config.supportsVision) actualTextAcc else null,
                loadDurationMs = 50L
            )
        }

        override fun createConversationSession(config: SessionCreateConfig) {
            sessionConfigs += config
            events += "CREATE_SESSION:${config.conversationId}:seed=${config.initialHistory.size}"
            sessionUp = true
        }

        override fun streamResponse(prompt: InferencePrompt): Flow<String> = flow {
            prompts += prompt
            emit("پاسخ تستی")
        }

        override fun cancelActiveProcess() {
            sessionUp = false
            events += "CANCEL"
        }

        override fun closeConversationSession() {
            sessionUp = false
            events += "CLOSE_SESSION"
        }

        override fun closeEngine() {
            sessionUp = false
            engineUp = false
            visionUp = false
            events += "CLOSE_ENGINE"
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cryptoProvider = TestCryptoProvider()
    }

    @After
    fun tearDown() {
        appScope.cancel()
    }

    private fun healthyProfiler(): DeviceCapabilityProfiler {
        val hw = DeviceHardwareSnapshot(
            totalRamBytes = 8L * 1024 * 1024 * 1024,
            availableRamBytes = 4L * 1024 * 1024 * 1024,
            lowMemoryThresholdBytes = 512L * 1024 * 1024,
            isSystemLowMemory = false,
            memoryPressure = MemoryPressureLevel.LOW,
            supportedAbis = listOf("arm64-v8a"),
            isArm64 = true,
            cpuCoreCount = 8,
            socModel = "TestSoC",
            freeInternalStorageBytes = 10L * 1024 * 1024 * 1024,
            totalInternalStorageBytes = 64L * 1024 * 1024 * 1024,
            androidSdkInt = 34,
            thermalStatus = DeviceThermalLevel.NONE,
            hasGpuAccelerationCandidate = true
        )
        return DeviceCapabilityProfiler(DeviceTelemetryProvider { hw })
    }

    private fun limitedRamProfiler(): DeviceCapabilityProfiler {
        val hw = DeviceHardwareSnapshot(
            totalRamBytes = 4L * 1024 * 1024 * 1024,
            availableRamBytes = 2L * 1024 * 1024 * 1024,
            lowMemoryThresholdBytes = 512L * 1024 * 1024,
            isSystemLowMemory = false,
            memoryPressure = MemoryPressureLevel.LOW,
            supportedAbis = listOf("arm64-v8a"),
            isArm64 = true,
            cpuCoreCount = 8,
            socModel = "TestSoC",
            freeInternalStorageBytes = 10L * 1024 * 1024 * 1024,
            totalInternalStorageBytes = 64L * 1024 * 1024 * 1024,
            androidSdkInt = 34,
            thermalStatus = DeviceThermalLevel.NONE,
            hasGpuAccelerationCandidate = true
        )
        return DeviceCapabilityProfiler(DeviceTelemetryProvider { hw })
    }

    private fun makeFakeModelBytes(size: Int = 8192, fillByte: Byte = 0x22): ByteArray {
        val bytes = ByteArray(size) { fillByte }
        System.arraycopy("LITERTLM".toByteArray(Charsets.US_ASCII), 0, bytes, 0, 8)
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun makeSpec(id: String, bytes: ByteArray): ModelSpec = ModelSpec(
        id = id,
        displayName = "Test Model $id",
        displayNameFa = "مدل تستی $id",
        version = "1.0",
        repository = "litert-community/test",
        immutableRevision = "abcdef1234567890abcdef1234567890abcdef12",
        fileName = "$id.litertlm",
        downloadUrl = "https://huggingface.co/litert-community/test/resolve/abcdef1234567890abcdef1234567890abcdef12/$id.litertlm",
        fileSizeBytes = bytes.size.toLong(),
        sha256 = sha256Hex(bytes),
        license = "Apache 2.0",
        licenseUrl = "https://www.apache.org/licenses/LICENSE-2.0",
        supportedTasks = setOf(ModelTask.TEXT_CHAT),
        supportsVision = false,
        requiredRuntimeVersion = "0.20.0",
        minTotalRamBytes = 2L * 1024 * 1024 * 1024,
        minAvailableRamBytes = 1L * 1024 * 1024 * 1024,
        minFreeStorageBytes = 100L * 1024 * 1024,
        contextLengthTokens = 4096,
        verifiedInputFormats = setOf("text/plain"),
        requiredTier = DeviceCapabilityTier.BASIC,
        limitationsFa = emptyList(),
        artifactPinStatus = ArtifactPinStatus.VERIFIED_PINNED
    )

    private fun makeVisionSpec(
        id: String,
        bytes: ByteArray,
        minAvailableRamBytes: Long = 1L * 1024 * 1024 * 1024
    ): ModelSpec = makeSpec(id, bytes).copy(
        supportedTasks = setOf(ModelTask.TEXT_CHAT, ModelTask.VISION_IMAGE_ANALYSIS),
        supportsVision = true,
        minAvailableRamBytes = minAvailableRamBytes,
        verifiedInputFormats = setOf("text/plain", "image/jpeg", "image/png", "image/webp"),
        maxImagesPerSession = 1
    )

    private fun makePrefsRepo(folder: File): LocalAiPreferencesRepository {
        val ds = PreferenceDataStoreFactory.create(scope = appScope) {
            File(folder, "prefs_${UUID.randomUUID()}.preferences_pb")
        }
        return LocalAiPreferencesRepository(ds)
    }

    @Test
    fun manualActivationEnforcesStarterRamFloorForCustomSafModels() = runBlocking {
        val root = tempFolder.newFolder("manual_custom_ram")
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val bytes = makeFakeModelBytes(size = 1024)
        val imported = installer.importFromStream(ByteArrayInputStream(bytes), null, "custom.litertlm")
        assertTrue(imported is ModelInstallResult.Success)
        val record = (imported as ModelInstallResult.Success).record
        val prefsRepo = makePrefsRepo(root)
        val manager = ModelManager(
            profiler = limitedRamProfiler(),
            selector = ModelSelector(),
            storageManager = storage,
            downloader = ModelDownloader(storage),
            installer = installer,
            preferencesRepository = prefsRepo,
            downloadScope = appScope
        )

        val activation = manager.setActiveInstalledModel(record.modelId)

        assertTrue(activation.isFailure)
        assertTrue(activation.exceptionOrNull()?.message.orEmpty().contains("رم آزاد"))
        assertNull(prefsRepo.currentPreferences().activeModelId)
    }

    @Test
    fun activatingOrImportingModelRequestsRuntimeReleaseWhenActivePreferenceIsMissingOrChanges() = runBlocking {
        val root = tempFolder.newFolder("runtime_release_on_switch")
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val firstBytes = makeFakeModelBytes(size = 1024, fillByte = 0x31)
        val secondBytes = makeFakeModelBytes(size = 1024, fillByte = 0x32)
        val importedBytes = makeFakeModelBytes(size = 1024, fillByte = 0x33)
        val first = installer.importFromStream(ByteArrayInputStream(firstBytes), null, "first.litertlm")
        val second = installer.importFromStream(ByteArrayInputStream(secondBytes), null, "second.litertlm")
        assertTrue(first is ModelInstallResult.Success)
        assertTrue(second is ModelInstallResult.Success)
        first as ModelInstallResult.Success
        second as ModelInstallResult.Success
        val prefsRepo = makePrefsRepo(root)
        prefsRepo.setActiveModelId(first.record.modelId)
        val unloadRequests = CopyOnWriteArrayList<String>()
        val manager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(),
            storageManager = storage,
            downloader = ModelDownloader(storage),
            installer = installer,
            preferencesRepository = prefsRepo,
            onBeforeUnloadModel = { unloadRequests += it },
            downloadScope = appScope
        )

        val third = manager.importLocalModelFromStream(ByteArrayInputStream(importedBytes), null, "third.litertlm")
        assertTrue(third is ModelInstallResult.Success)
        assertEquals(first.record.modelId, unloadRequests[0])
        prefsRepo.setActiveModelId(null)

        val manuallyActivated = manager.setActiveInstalledModel(second.record.modelId)

        assertTrue(manuallyActivated.isSuccess)
        assertEquals(second.record.modelId, unloadRequests[1])
    }

    @Test
    fun manualModelSelectionDoesNotCommitWhenRuntimeReleaseFails() = runBlocking {
        val root = tempFolder.newFolder("manual_switch_release_failure")
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val firstBytes = makeFakeModelBytes(size = 1024, fillByte = 0x34)
        val secondBytes = makeFakeModelBytes(size = 1024, fillByte = 0x35)
        val firstSpec = makeSpec("release-first", firstBytes)
        val secondSpec = makeSpec("release-second", secondBytes)
        val first = installer.importFromStream(ByteArrayInputStream(firstBytes), firstSpec, firstSpec.fileName)
        val second = installer.importFromStream(ByteArrayInputStream(secondBytes), secondSpec, secondSpec.fileName)
        assertTrue(first is ModelInstallResult.Success)
        assertTrue(second is ModelInstallResult.Success)

        val prefsRepo = makePrefsRepo(root)
        prefsRepo.setSelectionMode(ModelSelectionMode.MANUAL)
        prefsRepo.setManualModelId(firstSpec.id)
        prefsRepo.setActiveModelId(firstSpec.id)
        val manager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(listOf(firstSpec, secondSpec)),
            storageManager = storage,
            downloader = ModelDownloader(storage),
            installer = installer,
            preferencesRepository = prefsRepo,
            onBeforeUnloadModel = { throw IllegalStateException("Simulated runtime unload failure") },
            downloadScope = appScope,
            catalogSpecsProvider = { listOf(firstSpec, secondSpec) }
        )

        val selection = manager.setActiveInstalledModel(secondSpec.id)

        assertTrue(selection.isFailure)
        assertTrue(selection.exceptionOrNull()?.message.orEmpty().contains("آزادسازی مطمئن"))
        assertEquals(firstSpec.id, prefsRepo.currentPreferences().activeModelId)
        assertEquals(firstSpec.id, prefsRepo.currentPreferences().manualModelId)
        assertEquals(ModelSelectionMode.MANUAL, prefsRepo.currentPreferences().selectionMode)
    }

    @Test
    fun chatRoutesTextVisionTextSequentiallyAndPreservesManualTextPreference() = runBlocking {
        val root = tempFolder.newFolder("stage2_task_routing")
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val textBytes = makeFakeModelBytes(size = 1024, fillByte = 0x41)
        val visionBytes = makeFakeModelBytes(size = 1024, fillByte = 0x42)
        val textSpec = makeSpec("stage2-text", textBytes)
        val visionSpec = makeVisionSpec("stage2-vision", visionBytes)
        val textInstall = installer.importFromStream(ByteArrayInputStream(textBytes), textSpec, textSpec.fileName)
        val visionInstall = installer.importFromStream(ByteArrayInputStream(visionBytes), visionSpec, visionSpec.fileName)
        assertTrue(textInstall is ModelInstallResult.Success)
        assertTrue(visionInstall is ModelInstallResult.Success)
        textInstall as ModelInstallResult.Success
        visionInstall as ModelInstallResult.Success

        val prefsRepo = makePrefsRepo(root)
        prefsRepo.setSelectionMode(ModelSelectionMode.MANUAL)
        prefsRepo.setManualModelId(textSpec.id)
        prefsRepo.setActiveModelId(textSpec.id)
        val catalog = listOf(textSpec, visionSpec)
        val manager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(catalog),
            storageManager = storage,
            downloader = ModelDownloader(storage),
            installer = installer,
            preferencesRepository = prefsRepo,
            downloadScope = appScope,
            catalogSpecsProvider = { catalog }
        )
        val backend = RecordingRuntimeBackend()
        val runtime = LocalModelRuntime(backend, File(root, "runtime_cache"))
        val vault = LocalAiAttachmentVault(root, cryptoProvider)
        val conversationRepository = ConversationRepository(root, cryptoProvider, vault)
        val orchestrator = LocalAIOrchestrator(
            modelManager = manager,
            runtime = runtime,
            conversationRepository = conversationRepository,
            memoryStore = ConversationMemoryStore(root, cryptoProvider),
            attachmentVault = vault,
            preferencesRepository = prefsRepo,
            promptBuilder = PromptContextBuilder()
        )
        orchestrator.initializeSession()

        orchestrator.sendMessage("پرسش متنی اول")
        orchestrator.sendMessage(
            "این تصویر را بررسی کن",
            PendingAttachmentDraft(
                visionImage = PreparedVisionImage(
                    displayName = "worksheet.jpg",
                    mimeType = "image/jpeg",
                    jpegBytes = byteArrayOf(1, 2, 3),
                    widthPx = 2,
                    heightPx = 2,
                    originalSizeBytes = 3L
                )
            )
        )
        orchestrator.sendMessage("پرسش متنی بعد از تصویر")

        assertEquals(
            listOf(textSpec.id, visionSpec.id, textSpec.id),
            backend.initConfigs.map { it.modelId }
        )
        assertEquals(listOf(false, true, false), backend.prompts.map { it.imageBytes != null })
        assertEquals(
            listOf(
                "MODEL_INIT:${textSpec.id}",
                "CLOSE_ENGINE",
                "MODEL_INIT:${visionSpec.id}",
                "CLOSE_ENGINE",
                "MODEL_INIT:${textSpec.id}"
            ),
            backend.events.filter { it.startsWith("MODEL_INIT:") || it == "CLOSE_ENGINE" }
        )
        assertEquals(1, backend.maxConcurrentEngines)
        assertEquals(textSpec.id, prefsRepo.currentPreferences().activeModelId)
        assertEquals(textSpec.id, prefsRepo.currentPreferences().manualModelId)
        assertTrue(runtime.isFullyUnloaded.not())
        runtime.close()
    }

    @Test
    fun visionRoutingRejectsInsufficientRamInAutomaticAndManualModes() = runBlocking {
        val root = tempFolder.newFolder("stage2_vision_low_ram")
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val visionBytes = makeFakeModelBytes(size = 1024, fillByte = 0x43)
        val visionSpec = makeVisionSpec(
            id = "stage2-large-vision",
            bytes = visionBytes,
            minAvailableRamBytes = 3L * 1024 * 1024 * 1024
        )
        val installed = installer.importFromStream(ByteArrayInputStream(visionBytes), visionSpec, visionSpec.fileName)
        assertTrue(installed is ModelInstallResult.Success)
        val prefsRepo = makePrefsRepo(root)
        val manager = ModelManager(
            profiler = limitedRamProfiler(),
            selector = ModelSelector(listOf(visionSpec)),
            storageManager = storage,
            downloader = ModelDownloader(storage),
            installer = installer,
            preferencesRepository = prefsRepo,
            downloadScope = appScope,
            catalogSpecsProvider = { listOf(visionSpec) }
        )

        for (mode in listOf(ModelSelectionMode.AUTOMATIC, ModelSelectionMode.MANUAL)) {
            prefsRepo.setSelectionMode(mode)
            prefsRepo.setManualModelId(visionSpec.id)
            prefsRepo.setActiveModelId(visionSpec.id)

            val result = manager.resolveModelForTask(ModelTask.VISION_IMAGE_ANALYSIS)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("رم آزاد"))
            assertEquals(mode, prefsRepo.currentPreferences().selectionMode)
            assertEquals(visionSpec.id, prefsRepo.currentPreferences().activeModelId)
        }
    }

    // --- P0-1: Download Lifecycle, ViewModel Destruction Survival, Pause/Cancel/Resume, App Restart ---

    @Test
    fun p0_1_downloadSurvivesScreenScopeCancellation_andSupportsPauseResumeAndCancel() = runBlocking {
        val root = tempFolder.newFolder("p0_1_lifecycle")
        val storage = ModelStorageManager(root, cryptoProvider)
        val payload = makeFakeModelBytes(size = 8192, fillByte = 0x31)
        val spec = makeSpec("qwen-lifecycle", payload)
        val observedRanges = CopyOnWriteArrayList<Long>()
        val firstChunkWritten = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)

        val gatedClient = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                observedRanges += rangeStartByte
                val start = rangeStartByte.toInt()
                val stream = object : InputStream() {
                    private var pos = start
                    override fun read(): Int {
                        if (pos >= payload.size) return -1
                        return payload[pos++].toInt() and 0xFF
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= payload.size) return -1
                        if (pos == 0) {
                            val firstSlice = minOf(len, 2048)
                            System.arraycopy(payload, 0, b, off, firstSlice)
                            pos += firstSlice
                            firstChunkWritten.countDown()
                            return firstSlice
                        }
                        releaseDownload.await(5, TimeUnit.SECONDS)
                        val remaining = minOf(len, payload.size - pos)
                        System.arraycopy(payload, pos, b, off, remaining)
                        pos += remaining
                        return remaining
                    }
                }
                val code = if (rangeStartByte > 0L) 206 else 200
                val contentRange = if (code == 206) "bytes $start-${payload.size - 1}/${payload.size}" else null
                return HttpDownloadStream(
                    responseCode = code,
                    contentLength = (payload.size - start).toLong(),
                    redirectLocation = null,
                    inputStream = stream,
                    contentRange = contentRange,
                    closeAction = {}
                )
            }
        }

        val downloader = ModelDownloader(storage, httpClient = gatedClient)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val prefsRepo = makePrefsRepo(root)
        val modelManager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(),
            storageManager = storage,
            downloader = downloader,
            installer = installer,
            preferencesRepository = prefsRepo,
            downloadScope = appScope,
            catalogSpecsProvider = { listOf(spec) }
        )

        // Start download inside app-scoped ModelManager while simulating a screen ViewModelScope awaiting it
        val task = modelManager.startDownloadInBackground(spec)
        val simulatedScreenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        simulatedScreenScope.launch { task.await() }

        assertTrue(firstChunkWritten.await(5, TimeUnit.SECONDS))
        // Simulate navigating Back from LocalAiModelsScreen (ViewModel cleared!)
        simulatedScreenScope.cancel()

        // Calling initialize() on screen re-entry MUST NOT delete the active `.part` file
        modelManager.initialize()
        assertTrue(storage.stagingPartFile(spec.id).exists())

        // Pause the running download, re-run initialize(), verify partial stays intact, then resume
        modelManager.pauseDownload(spec.id)
        releaseDownload.countDown()
        val pausedResult = task.await()
        assertTrue(pausedResult is ModelInstallResult.Failure)
        assertEquals("DOWNLOAD_PAUSED", (pausedResult as ModelInstallResult.Failure).code)

        modelManager.initialize()
        val partFile = storage.stagingPartFile(spec.id)
        assertTrue("Paused partial must survive screen re-entry initialize()", partFile.exists())
        assertEquals(2048L, partFile.length())
        assertEquals(ModelDownloadStatus.PAUSED, modelManager.downloadProgressFlow.value[spec.id]?.status)

        // Resume download -> HTTP 206 from 2048 -> completes & installs
        val resumedResult = modelManager.startDownloadInBackground(spec).await()
        assertTrue(resumedResult is ModelInstallResult.Success)
        assertEquals(listOf(0L, 2048L), observedRanges)
        assertNotNull(storage.getInstalledModel(spec.id))

        // Verify explicit cancel deletes staging partial cleanly
        val cancelSpec = makeSpec("qwen-cancel", payload)
        storage.stagingPartFile(cancelSpec.id).writeBytes(payload.copyOfRange(0, 1024))
        modelManager.cancelDownload(cancelSpec.id)
        assertFalse(storage.stagingPartFile(cancelSpec.id).exists())
        assertEquals(ModelDownloadStatus.CANCELLED, modelManager.downloadProgressFlow.value[cancelSpec.id]?.status)
    }

    @Test
    fun p0_1_appRestartDuringDownload_preservesPartial_sweepsOnlyOrphans_andResumesCleanly() = runBlocking {
        val root = tempFolder.newFolder("p0_1_restart")
        val payload = makeFakeModelBytes(size = 8192, fillByte = 0x44)
        val spec = makeSpec("qwen-restart", payload)

        // Simulate process killed mid-download: valid `.litertlm.part` (3072 bytes) + stray `.tmp` orphan on disk
        val firstStorage = ModelStorageManager(root, cryptoProvider)
        val partialBytes = 3072
        firstStorage.stagingPartFile(spec.id).writeBytes(payload.copyOfRange(0, partialBytes))
        val strayTmp = File(firstStorage.stagingDir, "abandoned_saf.incoming").apply { writeBytes(ByteArray(128)) }

        // Fresh process startup: brand new StorageManager, Downloader, ModelManager
        val observedRanges = CopyOnWriteArrayList<Long>()
        val resumeClient = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                observedRanges += rangeStartByte
                val start = rangeStartByte.toInt()
                val rest = payload.copyOfRange(start, payload.size)
                return HttpDownloadStream(
                    responseCode = 206,
                    contentLength = rest.size.toLong(),
                    redirectLocation = null,
                    inputStream = ByteArrayInputStream(rest),
                    contentRange = "bytes $start-${payload.size - 1}/${payload.size}",
                    closeAction = {}
                )
            }
        }
        val restartedStorage = ModelStorageManager(root, cryptoProvider)
        val restartedDownloader = ModelDownloader(restartedStorage, httpClient = resumeClient)
        val restartedInstaller = ModelInstaller(restartedStorage, ModelValidator(minValidFileBytes = 512L))
        val restartedManager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(),
            storageManager = restartedStorage,
            downloader = restartedDownloader,
            installer = restartedInstaller,
            preferencesRepository = makePrefsRepo(root),
            downloadScope = appScope,
            catalogSpecsProvider = { listOf(spec) }
        )

        restartedManager.initialize()

        // Stray `.incoming` was swept, valid `.part` was PRESERVED and restored as PAUSED
        assertFalse(strayTmp.exists())
        val preservedPart = restartedStorage.stagingPartFile(spec.id)
        assertTrue("Valid partial must survive app restart", preservedPart.exists())
        assertEquals(partialBytes.toLong(), preservedPart.length())

        val restoredProgress = restartedManager.downloadProgressFlow.value[spec.id]
        assertNotNull(restoredProgress)
        assertEquals(ModelDownloadStatus.PAUSED, restoredProgress!!.status)
        assertEquals(partialBytes.toLong(), restoredProgress.bytesDownloaded)
        assertEquals(payload.size.toLong(), restoredProgress.totalBytes)

        // Resume completes from byte 3072 via HTTP 206 and installs verified model
        val finalResult = restartedManager.startDownloadInBackground(spec).await()
        assertTrue(finalResult is ModelInstallResult.Success)
        assertEquals(listOf(partialBytes.toLong()), observedRanges)
        val activeFile = restartedStorage.resolveModelFile((finalResult as ModelInstallResult.Success).record)!!
        assertArrayEquals(payload, activeFile.readBytes())
    }

    // --- P0-2: Corrupted Partial Artifact Detection, Cleanup, Clean Retry & Healthy Model Preservation ---

    @Test
    fun p0_2_corruptedCompletedPartial_isDiscarded_healthyModelPreserved_andRetrySucceeds() = runBlocking {
        val root = tempFolder.newFolder("p0_2_corrupt")
        val storage = ModelStorageManager(root, cryptoProvider)
        val validator = ModelValidator(minValidFileBytes = 512L)
        val installer = ModelInstaller(storage, validator)

        val validNewBytes = makeFakeModelBytes(size = 4096, fillByte = 0x19)
        val corruptedSameSizeBytes = makeFakeModelBytes(size = 4096, fillByte = 0x6E)
        val spec = makeSpec("qwen-retry", validNewBytes)

        // 1. Pre-install a previously working valid model in the same slot
        val previousHealthyBytes = makeFakeModelBytes(size = 4096, fillByte = 0x11)
        val previousSpec = spec.copy(sha256 = sha256Hex(previousHealthyBytes))
        val preInstall = installer.importFromStream(
            ByteArrayInputStream(previousHealthyBytes),
            previousSpec,
            previousSpec.fileName
        )
        assertTrue(preInstall is ModelInstallResult.Success)
        val previousFile = storage.resolveModelFile((preInstall as ModelInstallResult.Success).record)!!

        // 2. Place a corrupted FULL-SIZE `.part` file on disk (exact scenario that caused P0-2 deadlock!)
        val partFile = storage.stagingPartFile(spec.id)
        partFile.writeBytes(corruptedSameSizeBytes)

        val httpCalls = AtomicInteger(0)
        val healthyServerClient = object : ModelHttpClient {
            override fun openGet(url: String, rangeStartByte: Long): HttpDownloadStream {
                httpCalls.incrementAndGet()
                assertEquals("Retry after corrupt discard MUST start from byte 0", 0L, rangeStartByte)
                return HttpDownloadStream(200, validNewBytes.size.toLong(), null, ByteArrayInputStream(validNewBytes)) {}
            }
        }
        val downloader = ModelDownloader(storage, httpClient = healthyServerClient)
        val modelManager = ModelManager(
            profiler = healthyProfiler(),
            selector = ModelSelector(),
            storageManager = storage,
            downloader = downloader,
            installer = installer,
            preferencesRepository = makePrefsRepo(root),
            downloadScope = appScope,
            catalogSpecsProvider = { listOf(spec) }
        )

        // Attempt 1 validates the full-size corrupt `.part`, rejects it, discards `.part`, and keeps healthy model!
        val firstAttempt = modelManager.downloadAndInstallModel(spec)
        assertTrue(firstAttempt is ModelInstallResult.Failure)
        assertEquals("CHECKSUM_MISMATCH", (firstAttempt as ModelInstallResult.Failure).code)
        assertFalse("Corrupted staging .part MUST be removed/quarantined", partFile.exists())
        assertTrue("Previous healthy model must stay intact", previousFile.exists())
        assertArrayEquals(previousHealthyBytes, previousFile.readBytes())

        // Attempt 2 retries cleanly from byte 0 instead of deadlocking on the corrupt `.part`!
        val secondAttempt = modelManager.downloadAndInstallModel(spec)
        assertTrue(secondAttempt is ModelInstallResult.Success)
        assertEquals(1, httpCalls.get())
        val updatedFile = storage.resolveModelFile((secondAttempt as ModelInstallResult.Success).record)!!
        assertArrayEquals(validNewBytes, updatedFile.readBytes())
    }

    // --- P1-3: Runtime Privacy Synchronization (History Clear & AI Memory Deletion) ---

    @Test
    fun p1_3_clearingHistoryAndDeletingAiMemory_removesDeletedDataFromSubsequentRuntimePrompts() = runBlocking {
        val root = tempFolder.newFolder("p1_3_privacy")
        val prefsRepo = makePrefsRepo(root)
        val storage = ModelStorageManager(root, cryptoProvider)
        val installer = ModelInstaller(storage, ModelValidator(minValidFileBytes = 512L))
        val downloader = ModelDownloader(storage)
        val modelManager = ModelManager(healthyProfiler(), ModelSelector(), storage, downloader, installer, prefsRepo, downloadScope = appScope)

        val modelBytes = makeFakeModelBytes(size = 1024)
        assertTrue(modelManager.importLocalModelFromStream(ByteArrayInputStream(modelBytes), null, "m.litertlm") is ModelInstallResult.Success)

        val backend = RecordingRuntimeBackend()
        val runtime = LocalModelRuntime(backend, File(root, "rt_cache"))
        val vault = LocalAiAttachmentVault(root, cryptoProvider)
        val convRepo = ConversationRepository(root, cryptoProvider, vault)
        val memoryStore = ConversationMemoryStore(root, cryptoProvider)
        val orchestrator = LocalAIOrchestrator(
            modelManager = modelManager,
            runtime = runtime,
            conversationRepository = convRepo,
            memoryStore = memoryStore,
            attachmentVault = vault,
            preferencesRepository = prefsRepo,
            promptBuilder = PromptContextBuilder()
        )

        // Enable AI Memory and add a sensitive study fact
        prefsRepo.setAiConversationalMemoryEnabled(true)
        val addedFact = memoryStore.addFact("ترجیح", "کد اختصاصی حافظه: المپیاد-۷۷۴۱")!!

        orchestrator.initializeSession()
        orchestrator.sendMessage("سوال اول درباره انتگرال")
        assertEquals(1, backend.sessionConfigs.size)
        assertTrue(backend.sessionConfigs.last().systemInstruction.contains("المپیاد-۷۷۴۱"))

        // 1. Delete AI Memory fact WITHOUT even manually calling resetConversationSession() ->
        //    LocalModelRuntime detects systemInstruction hash change and recreates session cleanly!
        assertTrue(memoryStore.deleteFact(addedFact.id))
        orchestrator.sendMessage("سوال دوم بعد از حذف حافظه")
        assertEquals(2, backend.sessionConfigs.size)
        assertFalse(
            "Deleted AI memory fact MUST NOT remain in active system instruction",
            backend.sessionConfigs.last().systemInstruction.contains("المپیاد-۷۷۴۱")
        )

        // Also verify explicit onMemoryConfigurationChanged() immediately invalidates live session
        orchestrator.onMemoryConfigurationChanged()
        assertTrue(runtime.stateFlow.value.sessionNeedsRecreation)
        assertFalse(backend.isSessionAlive)

        // 2. Clear all conversation history -> clears active conversation in RAM, disk, and runtime session!
        val deletedCount = orchestrator.clearAllConversationHistory()
        assertTrue(deletedCount >= 1)
        assertTrue(convRepo.loadSummaries().isEmpty())
        assertTrue(orchestrator.sessionStateFlow.value.activeConversation!!.messages.isEmpty())
        assertTrue(runtime.stateFlow.value.sessionNeedsRecreation)

        // Subsequent prompt creates a brand-new session with EMPTY initialHistory (zero leaked old turns!)
        orchestrator.sendMessage("سوال پس از پاک‌سازی کامل تاریخچه")
        val postClearSession = backend.sessionConfigs.last()
        assertTrue(
            "Cleared history must never be seeded into subsequent prompts",
            postClearSession.initialHistory.isEmpty()
        )
        assertFalse(postClearSession.systemInstruction.contains("المپیاد-۷۷۴۱"))

        runtime.close()
    }

    // --- P1-4: Accelerator Preference & maxNumTokens Reload + Consistent AUTO Behavior ---

    @Test
    fun p1_4_acceleratorOrMaxTokensChange_reloadsEngine_andAutoSelectionMatchesUiPolicy() = runBlocking {
        val backend = RecordingRuntimeBackend()
        val modelFile = tempFolder.newFile("accel.litertlm").apply { writeBytes(ByteArray(64)) }
        val runtime = LocalModelRuntime(backend, tempFolder.newFolder("accel_cache"))
        val record = InstalledModelRecord(
            modelId = "qwen3-0.6b-int8",
            displayNameFa = "Qwen3 0.6B",
            version = "1.0",
            fileName = "accel.litertlm",
            relativeFilePath = "qwen/accel.litertlm",
            fileSizeBytes = 64L,
            sha256Hex = "abc",
            supportsVision = false,
            source = ModelInstallSource.HTTPS_CATALOG,
            installedAtUtcMillis = 1000L
        )

        // 1. Initial load with AUTO / 2048
        val r1 = runtime.ensureModelLoaded(record, modelFile, AcceleratorPreference.AUTO, maxNumTokens = 2048)
        assertTrue(r1.isSuccess)
        assertEquals(1, backend.initConfigs.size)
        assertEquals(ActiveAccelerator.CPU, runtime.stateFlow.value.textAccelerator)

        // 2. Identical config -> no reload
        val r2 = runtime.ensureModelLoaded(record, modelFile, AcceleratorPreference.AUTO, maxNumTokens = 2048)
        assertTrue(r2.isSuccess)
        assertEquals(1, backend.initConfigs.size)

        // 3. Change accelerator preference -> closes old engine and reloads with GPU_PREFERRED
        val r3 = runtime.ensureModelLoaded(record, modelFile, AcceleratorPreference.GPU_PREFERRED, maxNumTokens = 2048)
        assertTrue(r3.isSuccess)
        assertEquals(2, backend.initConfigs.size)
        assertEquals(AcceleratorPreference.GPU_PREFERRED, backend.initConfigs.last().acceleratorPreference)
        assertTrue(backend.events.contains("CLOSE_ENGINE"))

        // 4. Change maxNumTokens -> reloads engine with 4096
        val r4 = runtime.ensureModelLoaded(record, modelFile, AcceleratorPreference.GPU_PREFERRED, maxNumTokens = 4096)
        assertTrue(r4.isSuccess)
        assertEquals(3, backend.initConfigs.size)
        assertEquals(4096, backend.initConfigs.last().maxNumTokens)

        // 5. Verify LiteRtLmRuntimeAdapter candidate ordering matches UI labels without unverified GPU claims
        val adapter = LiteRtLmRuntimeAdapter()
        assertEquals(
            listOf(ActiveAccelerator.CPU to null),
            adapter.buildBackendCandidates(AcceleratorPreference.AUTO, supportsVision = false)
        )
        assertEquals(
            listOf(ActiveAccelerator.CPU to null),
            adapter.buildBackendCandidates(AcceleratorPreference.CPU_ONLY, supportsVision = false)
        )
        assertEquals(
            listOf(ActiveAccelerator.GPU to null, ActiveAccelerator.CPU to null),
            adapter.buildBackendCandidates(AcceleratorPreference.GPU_PREFERRED, supportsVision = false)
        )
        assertEquals(
            listOf(ActiveAccelerator.CPU to ActiveAccelerator.CPU, ActiveAccelerator.CPU to ActiveAccelerator.GPU),
            adapter.buildBackendCandidates(AcceleratorPreference.AUTO, supportsVision = true)
        )
        assertFalse(
            "AUTO UI description must not claim unverified GPU acceleration",
            AcceleratorPreference.AUTO.labelFa.contains("GPU")
        )

        runtime.close()
    }

    // --- P1-5: Streaming Message Extraction Never Leaks Internal Object Representations ---

    @Test
    fun p1_5_streamingMessageExtraction_returnsOnlyValidatedTextAndIgnoresEmptyOrNonTextMessages() {
        val adapter = LiteRtLmRuntimeAdapter()

        // Valid single text chunk
        assertEquals(
            "سلام دانش‌آموز",
            adapter.extractValidatedTextParts(
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Text("سلام دانش‌آموز"))
            )
        )

        // Mixed content: extracts ONLY validated text parts, skips binary/non-text and unreadable parts
        val mixedParts = listOf(
            LiteRtLmRuntimeAdapter.StreamContentPart.Text("بخش اول "),
            LiteRtLmRuntimeAdapter.StreamContentPart.NonText,
            LiteRtLmRuntimeAdapter.StreamContentPart.Unreadable,
            LiteRtLmRuntimeAdapter.StreamContentPart.Text("بخش دوم")
        )
        assertEquals("بخش اول بخش دوم", adapter.extractValidatedTextParts(mixedParts))

        // Empty text / empty list -> returns "" (NEVER Message.toString())
        val emptyTextChunk = adapter.extractValidatedTextParts(
            listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Text(""))
        )
        assertEquals("", emptyTextChunk)
        assertFalse(emptyTextChunk.contains("Message"))

        assertEquals("", adapter.extractValidatedTextParts(emptyList()))

        // Non-text-only & unreadable response structures -> returns "" safely
        val nonTextChunk = adapter.extractValidatedTextParts(
            listOf(
                LiteRtLmRuntimeAdapter.StreamContentPart.NonText,
                LiteRtLmRuntimeAdapter.StreamContentPart.Unreadable
            )
        )
        assertEquals("", nonTextChunk)
        assertFalse(nonTextChunk.contains("Message"))
        assertFalse(nonTextChunk.contains("NonText"))

        // Stream filter drops empty/non-text messages while preserving valid text chunks in order
        val filtered = adapter.filterValidatedStreamChunks(
            listOf(
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Text("")),
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.NonText),
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Text("پاسخ ")),
                emptyList(),
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Unreadable),
                listOf(LiteRtLmRuntimeAdapter.StreamContentPart.Text("معتبر"))
            )
        )
        assertEquals(listOf("پاسخ ", "معتبر"), filtered)
    }
}
