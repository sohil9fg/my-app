package com.hadafmand.app.localai

import android.content.ComponentCallbacks2
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.model.ModelInstallSource
import com.hadafmand.app.core.localai.profiler.MeasuredPerformanceSnapshot
import com.hadafmand.app.core.localai.runtime.ActiveAccelerator
import com.hadafmand.app.core.localai.runtime.HistorySeedMessage
import com.hadafmand.app.core.localai.runtime.InferencePrompt
import com.hadafmand.app.core.localai.runtime.LocalInferenceBackend
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.ModelLifecycleManager
import com.hadafmand.app.core.localai.runtime.RuntimeInitConfig
import com.hadafmand.app.core.localai.runtime.RuntimeInitResult
import com.hadafmand.app.core.localai.runtime.RuntimePhase
import com.hadafmand.app.core.localai.runtime.SessionCreateConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LocalModelRuntimeLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeLiteRtBackend(
        private val failInit: Boolean = false,
        private val emitSlowChunks: Boolean = false,
        private val streamGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
    ) : LocalInferenceBackend {
        val initCalls = AtomicInteger(0)
        val sessionCreateCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val events = CopyOnWriteArrayList<String>()
        var activeEngineCount = 0
        var maxConcurrentEngines = 0
        var failNextSessionClose = false
        var failNextSessionCreate = false
        var failNextEngineClose = false
        var lastSessionConfig: SessionCreateConfig? = null

        @Volatile
        private var engineUp = false
        @Volatile
        private var sessionUp = false
        @Volatile
        private var visionUp = false

        override val isEngineInitialized: Boolean get() = engineUp
        override val isSessionAlive: Boolean get() = sessionUp
        override val isVisionBackendReady: Boolean get() = visionUp

        override fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult {
            check(!engineUp) { "A second model engine was initialized before the first was closed." }
            initCalls.incrementAndGet()
            events += "INIT_ENGINE"
            if (failInit) throw IllegalStateException("Simulated native init failure")
            engineUp = true
            activeEngineCount++
            maxConcurrentEngines = maxOf(maxConcurrentEngines, activeEngineCount)
            visionUp = config.supportsVision
            return RuntimeInitResult(
                textAccelerator = ActiveAccelerator.CPU,
                visionAccelerator = if (config.supportsVision) ActiveAccelerator.GPU else null,
                loadDurationMs = 120L
            )
        }

        override fun createConversationSession(config: SessionCreateConfig) {
            sessionCreateCalls.incrementAndGet()
            if (failNextSessionCreate) {
                failNextSessionCreate = false
                throw IllegalStateException("Simulated native session creation failure")
            }
            lastSessionConfig = config
            sessionUp = true
            events += "CREATE_SESSION:${config.conversationId}:seed=${config.initialHistory.size}"
        }

        override fun streamResponse(prompt: InferencePrompt): Flow<String> = flow {
            streamGate?.let { (started, release) ->
                started.complete(Unit)
                release.await()
            }
            val chunks = listOf("سلام ", "دانش‌آموز ", "عزیز!")
            for (c in chunks) {
                if (emitSlowChunks) delay(40)
                emit(c)
            }
        }

        override fun cancelActiveProcess() {
            cancelCalls.incrementAndGet()
            sessionUp = false // Mirrors real LiteRT-LM behavior: cancelProcess invalidates Conversation
            events += "CANCEL_PROCESS"
        }

        override fun closeConversationSession() {
            events += "CLOSE_SESSION"
            if (failNextSessionClose) {
                failNextSessionClose = false
                throw IllegalStateException("Simulated native session close failure")
            }
            if (sessionUp) {
                sessionUp = false
            }
        }

        override fun closeEngine() {
            events += "CLOSE_ENGINE"
            if (failNextEngineClose) {
                failNextEngineClose = false
                throw IllegalStateException("Simulated native engine close failure")
            }
            if (engineUp) activeEngineCount--
            engineUp = false
            visionUp = false
        }
    }

    private fun testRecord(
        supportsVision: Boolean = false,
        modelId: String = "qwen3-0.6b-int8"
    ): InstalledModelRecord = InstalledModelRecord(
        modelId = modelId,
        displayNameFa = modelId,
        version = "1.0",
        fileName = "$modelId.litertlm",
        relativeFilePath = "$modelId/$modelId.litertlm",
        fileSizeBytes = 1024L,
        sha256Hex = "abc",
        supportsVision = supportsVision,
        source = ModelInstallSource.HTTPS_CATALOG,
        installedAtUtcMillis = 1000L
    )

    @Test
    fun lazyLoad_andConcurrentDuplicateLoadGuard_initializesEngineOnlyOnce() = runTest {
        val backend = FakeLiteRtBackend()
        val modelFile = tempFolder.newFile("model.litertlm").apply { writeBytes(ByteArray(32)) }
        val runtime = LocalModelRuntime(backend, tempFolder.newFolder("cache"))

        assertEquals(RuntimePhase.UNLOADED, runtime.stateFlow.value.phase)
        assertEquals(0, backend.initCalls.get())

        val results = listOf(
            async { runtime.ensureModelLoaded(testRecord(), modelFile, AcceleratorPreference.AUTO) },
            async { runtime.ensureModelLoaded(testRecord(), modelFile, AcceleratorPreference.AUTO) },
            async { runtime.ensureModelLoaded(testRecord(), modelFile, AcceleratorPreference.AUTO) }
        ).awaitAll()

        assertTrue(results.all { it.isSuccess })
        assertEquals(1, backend.initCalls.get())
        assertEquals(RuntimePhase.READY, runtime.stateFlow.value.phase)
        runtime.close()
    }

    @Test
    fun switchingModelsUnloadsBeforeLoadAndNeverKeepsTwoEngines() = runTest {
        val backend = FakeLiteRtBackend()
        val firstFile = tempFolder.newFile("first.litertlm").apply { writeBytes(ByteArray(32)) }
        val secondFile = tempFolder.newFile("second.litertlm").apply { writeBytes(ByteArray(32)) }
        val runtime = LocalModelRuntime(backend, tempFolder.newFolder("cache_single_model"))

        assertTrue(runtime.ensureModelLoaded(testRecord(modelId = "text"), firstFile, AcceleratorPreference.AUTO).isSuccess)
        backend.events.clear()

        val switched = runtime.ensureModelLoaded(
            testRecord(supportsVision = true, modelId = "vision"),
            secondFile,
            AcceleratorPreference.AUTO
        )

        assertTrue(switched.isSuccess)
        assertEquals(
            listOf("CLOSE_SESSION", "CLOSE_ENGINE", "INIT_ENGINE"),
            backend.events
        )
        assertEquals(1, backend.maxConcurrentEngines)
        assertEquals("vision", runtime.stateFlow.value.loadedModelId)
        runtime.unloadModel("test_complete")
        assertTrue(runtime.isFullyUnloaded)
        runtime.close()
    }

    @Test
    fun concurrentModelSwitchWaitsUntilGenerationReleasesTheRuntime() = runTest {
        val generationStarted = CompletableDeferred<Unit>()
        val releaseGeneration = CompletableDeferred<Unit>()
        val backend = FakeLiteRtBackend(streamGate = generationStarted to releaseGeneration)
        val firstFile = tempFolder.newFile("concurrent_first.litertlm").apply { writeBytes(ByteArray(32)) }
        val secondFile = tempFolder.newFile("concurrent_second.litertlm").apply { writeBytes(ByteArray(32)) }
        val runtime = LocalModelRuntime(backend, tempFolder.newFolder("cache_concurrent_switch"))

        val generation = async {
            runtime.generateStream(
                record = testRecord(modelId = "first"),
                modelFile = firstFile,
                acceleratorPreference = AcceleratorPreference.AUTO,
                sessionConfig = SessionCreateConfig("first-conversation", "sys", emptyList()),
                prompt = InferencePrompt("سلام")
            ).toList()
        }
        generationStarted.await()

        val switching = async {
            runtime.ensureModelLoaded(
                testRecord(modelId = "second"),
                secondFile,
                AcceleratorPreference.AUTO
            )
        }
        testScheduler.runCurrent()

        assertEquals(1, backend.initCalls.get())
        assertEquals(1, backend.activeEngineCount)
        assertFalse(backend.events.contains("CLOSE_ENGINE"))
        assertEquals("first", runtime.stateFlow.value.loadedModelId)

        releaseGeneration.complete(Unit)
        assertEquals("سلام دانش‌آموز عزیز!", generation.await().joinToString(""))
        assertTrue(switching.await().isSuccess)
        assertEquals("second", runtime.stateFlow.value.loadedModelId)
        assertEquals(1, backend.maxConcurrentEngines)
        assertEquals(1, backend.activeEngineCount)

        runtime.unloadModel("test_complete")
        assertEquals(0, backend.activeEngineCount)
        runtime.close()
    }

    @Test
    fun closeFailurePreventsNextModelLoadAndLeavesExplicitErrorState() = runTest {
        for (failSessionClose in listOf(true, false)) {
            val backend = FakeLiteRtBackend()
            val firstFile = tempFolder.newFile("first_$failSessionClose.litertlm").apply { writeBytes(ByteArray(32)) }
            val secondFile = tempFolder.newFile("second_$failSessionClose.litertlm").apply { writeBytes(ByteArray(32)) }
            val runtime = LocalModelRuntime(backend, tempFolder.newFolder("cache_close_$failSessionClose"))
            assertTrue(runtime.ensureModelLoaded(testRecord(modelId = "first"), firstFile, AcceleratorPreference.AUTO).isSuccess)
            backend.events.clear()
            if (failSessionClose) {
                backend.failNextSessionClose = true
            } else {
                backend.failNextEngineClose = true
            }

            val rejected = runtime.ensureModelLoaded(
                testRecord(modelId = "second"),
                secondFile,
                AcceleratorPreference.AUTO
            )

            assertTrue(rejected.isFailure)
            assertEquals(1, backend.initCalls.get())
            assertEquals("first", runtime.stateFlow.value.loadedModelId)
            assertEquals(RuntimePhase.ERROR, runtime.stateFlow.value.phase)
            assertTrue(runtime.stateFlow.value.lastErrorFa.orEmpty().contains("آزادسازی کامل"))
            assertFalse(runtime.isFullyUnloaded)
            runtime.unloadModel("test_recovery")
            assertTrue(runtime.isFullyUnloaded)
            runtime.close()
        }
    }

    @Test
    fun initializationFailure_transitionsCleanlyToErrorState() = runTest {
        val backend = FakeLiteRtBackend(failInit = true)
        val modelFile = tempFolder.newFile("broken.litertlm").apply { writeBytes(ByteArray(32)) }
        val runtime = LocalModelRuntime(backend, tempFolder.newFolder("cache_err"))

        val result = runtime.ensureModelLoaded(testRecord(), modelFile, AcceleratorPreference.CPU_ONLY)
        assertTrue(result.isFailure)
        assertEquals(RuntimePhase.ERROR, runtime.stateFlow.value.phase)
        assertFalse(backend.isEngineInitialized)
        runtime.close()
    }

    @Test
    fun sessionCreationFailure_releasesGenerationGuardAndReportsError() = runTest {
        val backend = FakeLiteRtBackend().apply { failNextSessionCreate = true }
        val modelFile = tempFolder.newFile("session_failure.litertlm").apply { writeBytes(ByteArray(32)) }
        val runtime = LocalModelRuntime(
            backend = backend,
            cacheDir = tempFolder.newFolder("cache_session_failure"),
            inferenceDispatcher = StandardTestDispatcher(testScheduler)
        )

        var generationFailed = false
        try {
            runtime.generateStream(
                record = testRecord(),
                modelFile = modelFile,
                acceleratorPreference = AcceleratorPreference.CPU_ONLY,
                sessionConfig = SessionCreateConfig("session-failure", "sys", emptyList()),
                prompt = InferencePrompt("سلام")
            ).toList()
        } catch (_: IllegalStateException) {
            generationFailed = true
        }

        assertTrue(generationFailed)
        assertEquals(RuntimePhase.ERROR, runtime.stateFlow.value.phase)
        runtime.unloadModel("after_session_creation_failure")
        assertEquals(0, backend.cancelCalls.get())
        assertTrue(runtime.isFullyUnloaded)
        runtime.close()
    }

    @Test
    fun cancelThenRecreate_invalidatesSession_keepsEngineAlive_andRestoresHistoryOnNextTurn() = runTest {
        val backend = FakeLiteRtBackend(emitSlowChunks = true)
        val modelFile = tempFolder.newFile("cancel.litertlm").apply { writeBytes(ByteArray(32)) }
        val measured = mutableListOf<MeasuredPerformanceSnapshot>()
        val runtime = LocalModelRuntime(
            backend = backend,
            cacheDir = tempFolder.newFolder("cache_cancel"),
            onMeasuredPerformance = { measured += it }
        )

        // Turn 1: cancel after first token
        var caughtCancel = false
        try {
            runtime.generateStream(
                record = testRecord(),
                modelFile = modelFile,
                acceleratorPreference = AcceleratorPreference.CPU_ONLY,
                sessionConfig = SessionCreateConfig(
                    conversationId = "conv-1",
                    systemInstruction = "sys",
                    initialHistory = emptyList()
                ),
                prompt = InferencePrompt("سلام")
            ).collect {
                runtime.cancelActiveGeneration()
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }

        assertTrue(caughtCancel)
        assertTrue(backend.cancelCalls.get() >= 1)
        assertTrue(backend.isEngineInitialized) // Engine stayed alive!
        assertTrue(runtime.stateFlow.value.sessionNeedsRecreation)

        // Turn 2: recreates fresh session with persisted history seed while reusing Engine (initCalls == 1)
        val chunks = runtime.generateStream(
            record = testRecord(),
            modelFile = modelFile,
            acceleratorPreference = AcceleratorPreference.CPU_ONLY,
            sessionConfig = SessionCreateConfig(
                conversationId = "conv-1",
                systemInstruction = "sys",
                initialHistory = listOf(
                    HistorySeedMessage(isUser = true, text = "سلام"),
                    HistorySeedMessage(isUser = false, text = "سلام [توقف]")
                )
            ),
            prompt = InferencePrompt("ادامه بده")
        ).toList()

        assertEquals("سلام دانش‌آموز عزیز!", chunks.joinToString(""))
        assertEquals(1, backend.initCalls.get()) // Engine NOT reloaded!
        assertEquals(2, backend.sessionCreateCalls.get()) // Session recreated cleanly!
        assertEquals(2, backend.lastSessionConfig?.initialHistory?.size)
        assertEquals(1, measured.size)
        runtime.close()
    }

    @Suppress("DEPRECATION")
    @Test
    fun orderedShutdown_andTrimMemoryUnload_closesSessionBeforeEngine() = runTest {
        val backend = FakeLiteRtBackend()
        val modelFile = tempFolder.newFile("unload.litertlm").apply { writeBytes(ByteArray(32)) }
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val runtime = LocalModelRuntime(
            backend = backend,
            cacheDir = tempFolder.newFolder("cache_unload"),
            inferenceDispatcher = testDispatcher
        )

        // Run one turn so both engine and session are active
        runtime.generateStream(
            record = testRecord(),
            modelFile = modelFile,
            acceleratorPreference = AcceleratorPreference.CPU_ONLY,
            sessionConfig = SessionCreateConfig("c1", "sys", emptyList()),
            prompt = InferencePrompt("تست")
        ).toList()

        backend.events.clear()
        val lifecycleManager = ModelLifecycleManager(runtime, scope = this)
        lifecycleManager.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        testScheduler.advanceUntilIdle()

        assertEquals(RuntimePhase.UNLOADED, runtime.stateFlow.value.phase)
        assertFalse(backend.isEngineInitialized)
        assertFalse(backend.isSessionAlive)

        val closeSessionIdx = backend.events.indexOf("CLOSE_SESSION")
        val closeEngineIdx = backend.events.indexOf("CLOSE_ENGINE")
        assertTrue(closeSessionIdx in 0 until closeEngineIdx)
        runtime.close()
    }
}
