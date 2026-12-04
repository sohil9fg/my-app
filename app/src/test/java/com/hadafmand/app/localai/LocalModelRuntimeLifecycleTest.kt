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
        private val emitSlowChunks: Boolean = false
    ) : LocalInferenceBackend {
        val initCalls = AtomicInteger(0)
        val sessionCreateCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val events = CopyOnWriteArrayList<String>()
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
            initCalls.incrementAndGet()
            events += "INIT_ENGINE"
            if (failInit) throw IllegalStateException("Simulated native init failure")
            engineUp = true
            visionUp = config.supportsVision
            return RuntimeInitResult(
                textAccelerator = ActiveAccelerator.CPU,
                visionAccelerator = if (config.supportsVision) ActiveAccelerator.GPU else null,
                loadDurationMs = 120L
            )
        }

        override fun createConversationSession(config: SessionCreateConfig) {
            sessionCreateCalls.incrementAndGet()
            lastSessionConfig = config
            sessionUp = true
            events += "CREATE_SESSION:${config.conversationId}:seed=${config.initialHistory.size}"
        }

        override fun streamResponse(prompt: InferencePrompt): Flow<String> = flow {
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
            if (sessionUp) {
                sessionUp = false
            }
            events += "CLOSE_SESSION"
        }

        override fun closeEngine() {
            engineUp = false
            visionUp = false
            events += "CLOSE_ENGINE"
        }
    }

    private fun testRecord(supportsVision: Boolean = false): InstalledModelRecord = InstalledModelRecord(
        modelId = "qwen3-0.6b-int8",
        displayNameFa = "Qwen3 0.6B",
        version = "1.0",
        fileName = "model.litertlm",
        relativeFilePath = "qwen3/model.litertlm",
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
