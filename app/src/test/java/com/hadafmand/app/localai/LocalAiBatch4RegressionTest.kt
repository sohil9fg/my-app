package com.hadafmand.app.localai

import android.content.ComponentCallbacks2
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.model.ModelCatalog
import com.hadafmand.app.core.localai.model.ModelInstallSource
import com.hadafmand.app.core.localai.runtime.ActiveAccelerator
import com.hadafmand.app.core.localai.runtime.InferencePrompt
import com.hadafmand.app.core.localai.runtime.LocalInferenceBackend
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.ModelLifecycleManager
import com.hadafmand.app.core.localai.runtime.RuntimeInitConfig
import com.hadafmand.app.core.localai.runtime.RuntimeInitResult
import com.hadafmand.app.core.localai.runtime.RuntimePhase
import com.hadafmand.app.core.localai.runtime.SessionCreateConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAiBatch4RegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBackend : LocalInferenceBackend {
        override var isEngineInitialized: Boolean = false
        override var isSessionAlive: Boolean = false
        override val isVisionBackendReady: Boolean = false
        var lastMaxNumTokens: Int = -1

        override fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult {
            isEngineInitialized = true
            lastMaxNumTokens = config.maxNumTokens
            return RuntimeInitResult(ActiveAccelerator.CPU, null, 10L)
        }

        override fun createConversationSession(config: SessionCreateConfig) {
            isSessionAlive = true
        }

        override fun streamResponse(prompt: InferencePrompt): Flow<String> = flowOf("پاسخ")
        override fun cancelActiveProcess() = Unit
        override fun closeConversationSession() { isSessionAlive = false }
        override fun closeEngine() { isEngineInitialized = false; isSessionAlive = false }
    }

    @Test
    fun onTrimMemory_uiHidden_usesGracePeriodInsteadOfImmediateUnload() = runBlocking {
        val backend = FakeBackend()
        val runtime = LocalModelRuntime(backend = backend, cacheDir = tempFolder.newFolder("cache"))
        val modelFile = tempFolder.newFile("model.litertlm")
        val record = InstalledModelRecord(
            modelId = "qwen3-0.6b-int8",
            displayNameFa = "Qwen3",
            version = "1.0",
            fileName = "model.litertlm",
            relativeFilePath = "models/model.litertlm",
            fileSizeBytes = 100L,
            sha256Hex = "a".repeat(64),
            supportsVision = false,
            source = ModelInstallSource.SAF_IMPORT,
            installedAtUtcMillis = 1L
        )
        runtime.ensureModelLoaded(record, modelFile, AcceleratorPreference.CPU_ONLY, maxNumTokens = 2048)
        assertEquals(RuntimePhase.READY, runtime.stateFlow.value.phase)
        assertEquals(2048, backend.lastMaxNumTokens)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val lifecycle = ModelLifecycleManager(runtime = runtime, scope = scope, backgroundUnloadGraceMs = 60_000L)

        lifecycle.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertNotEquals(RuntimePhase.UNLOADED, runtime.stateFlow.value.phase)
        lifecycle.onAppForegrounded()
        assertEquals(RuntimePhase.READY, runtime.stateFlow.value.phase)
        runtime.close()
    }

    @Test
    fun modelCatalog_exposesPositiveContextLengthTokensForAllModels() {
        assertTrue(ModelCatalog.allModels.isNotEmpty())
        ModelCatalog.allModels.forEach { spec ->
            assertTrue("contextLengthTokens must be > 0 for ${spec.id}", spec.contextLengthTokens > 0)
        }
    }
}
