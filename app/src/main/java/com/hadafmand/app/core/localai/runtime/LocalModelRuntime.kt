package com.hadafmand.app.core.localai.runtime

import android.os.Debug
import android.os.SystemClock
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.InstalledModelRecord
import com.hadafmand.app.core.localai.profiler.MeasuredPerformanceSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class RuntimePhase(val labelFa: String) {
    UNLOADED("بارگذاری‌نشده (آماده بارگذاری تنبل)"),
    LOADING("در حال بارگذاری مدل در حافظه…"),
    READY("مدل آماده پاسخ‌گویی است"),
    GENERATING("در حال تولید پاسخ محلی…"),
    CANCELLING("در حال توقف ایمن تولید پاسخ…"),
    ERROR("خطا در بارگذاری یا اجرای مدل")
}

data class LocalRuntimeState(
    val phase: RuntimePhase = RuntimePhase.UNLOADED,
    val loadedModelId: String? = null,
    val loadedModelNameFa: String? = null,
    val loadedAcceleratorPreference: AcceleratorPreference? = null,
    val loadedMaxNumTokens: Int? = null,
    val textAccelerator: ActiveAccelerator? = null,
    val visionAccelerator: ActiveAccelerator? = null,
    val activeConversationId: String? = null,
    val sessionNeedsRecreation: Boolean = false,
    val lastErrorFa: String? = null
) {
    val isVisionReady: Boolean
        get() = visionAccelerator != null
}

data class RuntimeMemorySample(
    val jvmHeapUsedBytes: Long,
    val nativeHeapBytes: Long?,
    val processPssBytes: Long?
)

fun interface RuntimeMemorySampler {
    fun sample(): RuntimeMemorySample
}

/**
 * Thread-safe manager over [LocalInferenceBackend] enforcing:
 * 1. Lazy model loading on first inference (never on app startup).
 * 2. Dedicated single-thread background dispatcher for native JNI calls.
 * 3. Mutual exclusion preventing duplicate concurrent model loads or overlapping generations.
 * 4. Automatic engine reload whenever model ID, file path, accelerator preference, maxNumTokens,
 *    maxNumImages, or vision capability changes (P1-4, P2-6).
 * 5. Automatic native session recreation whenever conversation ID OR systemInstruction changes
 *    (e.g. AI memory edited/disabled, P1-3), after cancellation, or when multi-image count in the
 *    active session reaches `maxNumImages` (P2-6).
 * 6. Strict **Cancel-Then-Recreate** lifecycle and ordered shutdown (`Conversation` -> `Engine`).
 * 7. Monotonic elapsed-time telemetry + native heap / PSS memory sampling (P2-6).
 */
class LocalModelRuntime(
    private val backend: LocalInferenceBackend,
    private val cacheDir: File,
    private val onMeasuredPerformance: (MeasuredPerformanceSnapshot) -> Unit = {},
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    private val inferenceDispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hadafmand-LocalAI-Runtime").apply { isDaemon = true }
    }.asCoroutineDispatcher(),
    private val wallClockUtcMs: () -> Long = { System.currentTimeMillis() },
    private val memorySampler: RuntimeMemorySampler = defaultMemorySampler(),
    private val maxNumImagesPerSession: Int = RuntimeInitConfig.DEFAULT_MAX_NUM_IMAGES
) : Closeable {

    private val runtimeMutex = Mutex()
    private val cancellationRequested = AtomicBoolean(false)
    private val isGenerating = AtomicBoolean(false)

    private val _state = MutableStateFlow(LocalRuntimeState())
    val stateFlow: StateFlow<LocalRuntimeState> = _state.asStateFlow()
    val isFullyUnloaded: Boolean
        get() = _state.value.phase == RuntimePhase.UNLOADED &&
            _state.value.loadedModelId == null &&
            !backend.isEngineInitialized &&
            !backend.isSessionAlive

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var loadedModelFilePath: String? = null

    @Volatile
    private var loadedAcceleratorPreference: AcceleratorPreference? = null

    @Volatile
    private var loadedMaxNumTokens: Int? = null

    @Volatile
    private var loadedMaxNumImages: Int? = null

    @Volatile
    private var loadedSupportsVision: Boolean? = null

    @Volatile
    private var activeConversationId: String? = null

    @Volatile
    private var activeSystemInstructionHash: String? = null

    @Volatile
    private var sessionNeedsRecreation: Boolean = true

    @Volatile
    private var imagesSentInActiveSession: Int = 0

    @Volatile
    private var lastLoadDurationMs: Long = 0L

    /**
     * Ensures the requested model is lazily initialized with the exact requested configuration.
     * Reloads the engine cleanly when model identity, path, [acceleratorPreference], [maxNumTokens],
     * or vision capability changes.
     */
    suspend fun ensureModelLoaded(
        record: InstalledModelRecord,
        modelFile: File,
        acceleratorPreference: AcceleratorPreference,
        maxNumTokens: Int = 4096,
        maxNumImages: Int = maxNumImagesPerSession
    ): Result<RuntimeInitResult> = runtimeMutex.withLock {
        withContext(inferenceDispatcher) {
            ensureModelLoadedLocked(record, modelFile, acceleratorPreference, maxNumTokens, maxNumImages)
        }
    }

    private fun ensureModelLoadedLocked(
        record: InstalledModelRecord,
        modelFile: File,
        acceleratorPreference: AcceleratorPreference,
        maxNumTokens: Int,
        maxNumImages: Int
    ): Result<RuntimeInitResult> {
        val effectiveMaxImages = maxNumImages.coerceAtLeast(1)
        val configMatchesLoaded = backend.isEngineInitialized &&
            loadedModelId == record.modelId &&
            loadedModelFilePath == modelFile.absolutePath &&
            loadedAcceleratorPreference == acceleratorPreference &&
            loadedMaxNumTokens == maxNumTokens &&
            loadedMaxNumImages == effectiveMaxImages &&
            loadedSupportsVision == record.supportsVision

        if (configMatchesLoaded) {
            return Result.success(
                RuntimeInitResult(
                    textAccelerator = _state.value.textAccelerator ?: ActiveAccelerator.CPU,
                    visionAccelerator = _state.value.visionAccelerator,
                    loadDurationMs = lastLoadDurationMs
                )
            )
        }

        if (backend.isEngineInitialized || backend.isSessionAlive || loadedModelId != null) {
            try {
                unloadModelLocked("model_switch_or_config_change")
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                return Result.failure(error)
            }
        }

        _state.value = LocalRuntimeState(
            phase = RuntimePhase.LOADING,
            loadedModelNameFa = record.displayNameFa
        )

        val initResult = try {
            val result = backend.initializeEngine(
                RuntimeInitConfig(
                    modelId = record.modelId,
                    modelFile = modelFile,
                    cacheDir = cacheDir,
                    supportsVision = record.supportsVision,
                    maxNumTokens = maxNumTokens,
                    acceleratorPreference = acceleratorPreference,
                    maxNumImages = effectiveMaxImages
                )
            )
            if (!backend.isEngineInitialized) {
                throw IllegalStateException("موتور پس از گزارش موفقیت بارگذاری، آماده نیست.")
            }
            result
        } catch (ce: CancellationException) {
            _state.value = LocalRuntimeState(
                phase = RuntimePhase.ERROR,
                loadedModelNameFa = record.displayNameFa,
                lastErrorFa = ce.message ?: "بارگذاری مدل لغو شد."
            )
            throw ce
        } catch (error: Throwable) {
            clearLoadedModelMetadata()
            LocalAiSafeLogger.error(
                component = "LocalModelRuntime",
                event = "engine_load_failed",
                throwable = error,
                metadata = mapOf("modelId" to record.modelId)
            )
            _state.value = LocalRuntimeState(
                phase = RuntimePhase.ERROR,
                loadedModelNameFa = record.displayNameFa,
                lastErrorFa = error.message ?: "بارگذاری مدل در حافظه با خطا مواجه شد."
            )
            return Result.failure(error)
        }

        loadedModelId = record.modelId
        loadedModelFilePath = modelFile.absolutePath
        loadedAcceleratorPreference = acceleratorPreference
        loadedMaxNumTokens = maxNumTokens
        loadedMaxNumImages = effectiveMaxImages
        loadedSupportsVision = record.supportsVision
        activeConversationId = null
        activeSystemInstructionHash = null
        imagesSentInActiveSession = 0
        sessionNeedsRecreation = true
        lastLoadDurationMs = initResult.loadDurationMs

        _state.value = LocalRuntimeState(
            phase = RuntimePhase.READY,
            loadedModelId = record.modelId,
            loadedModelNameFa = record.displayNameFa,
            loadedAcceleratorPreference = acceleratorPreference,
            loadedMaxNumTokens = maxNumTokens,
            textAccelerator = initResult.textAccelerator,
            visionAccelerator = initResult.visionAccelerator,
            activeConversationId = null,
            sessionNeedsRecreation = true
        )
        return Result.success(initResult)
    }

    /**
     * Streams a response token-by-token on the dedicated single-thread runtime dispatcher.
     * Automatically recreates the native Conversation session if:
     * - The conversation ID changed,
     * - The systemInstruction changed (e.g., AI memory toggled/edited/deleted, P1-3),
     * - A previous generation was cancelled (`sessionNeedsRecreation == true`),
     * - The native session is no longer alive (`!backend.isSessionAlive`).
     */
    fun generateStream(
        record: InstalledModelRecord,
        modelFile: File,
        acceleratorPreference: AcceleratorPreference,
        sessionConfig: SessionCreateConfig,
        prompt: InferencePrompt,
        maxNumTokens: Int = 4096,
        maxNumImages: Int = maxNumImagesPerSession
    ): Flow<String> = flow {
        runtimeMutex.withLock {
            val loaded = ensureModelLoadedLocked(
                record = record,
                modelFile = modelFile,
                acceleratorPreference = acceleratorPreference,
                maxNumTokens = maxNumTokens,
                maxNumImages = maxNumImages
            )
            loaded.getOrElse { err -> throw err }

            if (prompt.imageBytes != null && !backend.isVisionBackendReady) {
                throw UnsupportedOperationException(
                    "مدل فعال فعلی از تحلیل تصویر (Vision) پشتیبانی نمی‌کند."
                )
            }

            cancellationRequested.set(false)
            isGenerating.set(true)

            var firstTokenMs: Long? = null
            var emittedChars = 0

            try {
                val effectiveMaxImages = (loadedMaxNumImages ?: maxNumImagesPerSession).coerceAtLeast(1)
                val exceedsSessionImageBudget = prompt.imageBytes != null && imagesSentInActiveSession >= effectiveMaxImages
                val requestedInstructionHash = sha256Hex(sessionConfig.systemInstruction)
                val mustRecreate = sessionNeedsRecreation ||
                    activeConversationId != sessionConfig.conversationId ||
                    activeSystemInstructionHash != requestedInstructionHash ||
                    exceedsSessionImageBudget ||
                    !backend.isSessionAlive

                if (mustRecreate) {
                    backend.closeConversationSession()
                    backend.createConversationSession(sessionConfig)
                    activeConversationId = sessionConfig.conversationId
                    activeSystemInstructionHash = requestedInstructionHash
                    imagesSentInActiveSession = 0
                    sessionNeedsRecreation = false
                }

                if (prompt.imageBytes != null) {
                    imagesSentInActiveSession++
                }

                _state.value = _state.value.copy(
                    phase = RuntimePhase.GENERATING,
                    activeConversationId = sessionConfig.conversationId,
                    sessionNeedsRecreation = false,
                    lastErrorFa = null
                )

                val genStartMs = clockMs()
                backend.streamResponse(prompt).collect { chunk ->
                    if (cancellationRequested.get()) {
                        throw CancellationException("Generation cancelled by user")
                    }
                    if (chunk.isNotEmpty()) {
                        if (firstTokenMs == null) {
                            firstTokenMs = (clockMs() - genStartMs).coerceAtLeast(1L)
                        }
                        emittedChars += chunk.length
                        emit(chunk)
                    }
                }
                val totalMs = (clockMs() - genStartMs).coerceAtLeast(1L)
                val durationSec = totalMs / 1000.0
                val measuredCharsPerSecond = emittedChars / durationSec
                val approxTokens = (emittedChars / 4.0).coerceAtLeast(1.0)
                val estimatedTps = approxTokens / durationSec
                val memSample = memorySampler.sample()
                val activeBackendLabel = _state.value.textAccelerator?.name ?: ActiveAccelerator.CPU.name

                onMeasuredPerformance(
                    MeasuredPerformanceSnapshot(
                        modelId = record.modelId,
                        backendUsed = activeBackendLabel,
                        modelLoadTimeMs = lastLoadDurationMs,
                        timeToFirstTokenMs = firstTokenMs,
                        tokensPerSecond = estimatedTps,
                        peakHeapDeltaBytes = memSample.jvmHeapUsedBytes,
                        measuredAtUtcMillis = wallClockUtcMs(),
                        totalGenerationDurationMs = totalMs,
                        emittedCharacters = emittedChars,
                        measuredCharsPerSecond = measuredCharsPerSecond,
                        estimatedTokensPerSecond = estimatedTps,
                        isTokenSpeedEstimated = true,
                        nativeHeapBytes = memSample.nativeHeapBytes,
                        processPssBytes = memSample.processPssBytes
                    )
                )
            } catch (ce: CancellationException) {
                // Cancel-Then-Recreate: after cancellation, the native conversation is invalid.
                backend.cancelActiveProcess()
                backend.closeConversationSession()
                activeSystemInstructionHash = null
                imagesSentInActiveSession = 0
                sessionNeedsRecreation = true
                LocalAiSafeLogger.info(
                    component = "LocalModelRuntime",
                    event = "generation_cancelled_session_invalidated",
                    metadata = mapOf("conversationId" to sessionConfig.conversationId)
                )
                throw ce
            } catch (t: Throwable) {
                try {
                    backend.closeConversationSession()
                } catch (cleanupError: Throwable) {
                    if (cleanupError !== t) t.addSuppressed(cleanupError)
                    LocalAiSafeLogger.error(
                        component = "LocalModelRuntime",
                        event = "generation_session_cleanup_failed",
                        throwable = cleanupError,
                        metadata = mapOf("modelId" to record.modelId)
                    )
                }
                activeSystemInstructionHash = null
                imagesSentInActiveSession = 0
                sessionNeedsRecreation = true
                LocalAiSafeLogger.error(
                    component = "LocalModelRuntime",
                    event = "generation_failed",
                    throwable = t,
                    metadata = mapOf("modelId" to record.modelId)
                )
                _state.value = _state.value.copy(
                    phase = RuntimePhase.ERROR,
                    sessionNeedsRecreation = true,
                    lastErrorFa = t.message ?: "خطا هنگام تولید پاسخ محلی."
                )
                throw t
            } finally {
                isGenerating.set(false)
                val currentPhase = _state.value.phase
                if (currentPhase == RuntimePhase.GENERATING || currentPhase == RuntimePhase.CANCELLING) {
                    _state.value = _state.value.copy(
                        phase = if (backend.isEngineInitialized) RuntimePhase.READY else RuntimePhase.UNLOADED,
                        sessionNeedsRecreation = sessionNeedsRecreation
                    )
                }
            }
        }
    }.flowOn(inferenceDispatcher)

    /**
     * Immediately interrupts active generation without blocking the UI thread.
     * Triggers Cancel-Then-Recreate so the invalidated native session is closed and safely
     * recreated from persisted history on the next user message.
     */
    fun cancelActiveGeneration() {
        cancellationRequested.set(true)
        sessionNeedsRecreation = true
        if (isGenerating.get()) {
            _state.value = _state.value.copy(
                phase = RuntimePhase.CANCELLING,
                sessionNeedsRecreation = true
            )
            backend.cancelActiveProcess()
        }
    }

    /**
     * Invalidates only the active conversation session (e.g., on conversation switch,
     * history clear, or AI memory update/delete) while keeping the heavy Engine loaded.
     */
    suspend fun resetConversationSession() {
        cancellationRequested.set(true)
        if (isGenerating.get()) {
            backend.cancelActiveProcess()
        }
        runtimeMutex.withLock {
            withContext(inferenceDispatcher) {
                backend.closeConversationSession()
                activeConversationId = null
                activeSystemInstructionHash = null
                imagesSentInActiveSession = 0
                sessionNeedsRecreation = true
                _state.value = _state.value.copy(
                    activeConversationId = null,
                    sessionNeedsRecreation = true,
                    phase = if (backend.isEngineInitialized) RuntimePhase.READY else RuntimePhase.UNLOADED
                )
            }
        }
    }

    /**
     * Unloads both Conversation and Engine in strict order to reclaim native RAM.
     */
    suspend fun unloadModel(reason: String) {
        cancellationRequested.set(true)
        if (isGenerating.get()) {
            try {
                backend.cancelActiveProcess()
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                throw recordUnloadFailure(reason, error)
            }
        }
        runtimeMutex.withLock {
            withContext(inferenceDispatcher) {
                unloadModelLocked(reason)
            }
        }
    }

    /**
     * Runs another on-device model engine under the same lock used by LiteRT-LM.
     * The external engine cannot start until this runtime is fully unloaded, and no
     * LiteRT-LM engine can load until [block] has completed.
     */
    suspend fun <T> withExclusiveExternalEngine(
        reason: String,
        block: suspend () -> T
    ): T {
        cancellationRequested.set(true)
        if (isGenerating.get()) {
            try {
                backend.cancelActiveProcess()
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                throw recordUnloadFailure(reason, error)
            }
        }

        runtimeMutex.lock()
        try {
            withContext(inferenceDispatcher) {
                if (!isFullyUnloaded) {
                    unloadModelLocked(reason)
                }
            }
            if (!isFullyUnloaded) {
                throw recordUnloadFailure(
                    reason,
                    IllegalStateException("موتور LiteRT-LM پس از تخلیه همچنان فعال است.")
                )
            }
            return block()
        } finally {
            runtimeMutex.unlock()
        }
    }

    private fun unloadModelLocked(reason: String) {
        _state.value = _state.value.copy(phase = RuntimePhase.CANCELLING, lastErrorFa = null)
        try {
            backend.closeConversationSession()
            backend.closeEngine()
            if (backend.isSessionAlive || backend.isEngineInitialized) {
                throw IllegalStateException("موتور یا جلسه پس از درخواست بستن همچنان فعال است.")
            }
        } catch (ce: CancellationException) {
            recordUnloadFailure(reason, ce)
            throw ce
        } catch (error: Throwable) {
            throw recordUnloadFailure(reason, error)
        }

        clearLoadedModelMetadata()
        _state.value = LocalRuntimeState(
            phase = RuntimePhase.UNLOADED,
            sessionNeedsRecreation = true
        )
        LocalAiSafeLogger.info(
            component = "LocalModelRuntime",
            event = "model_unloaded",
            metadata = mapOf("reason" to reason)
        )
    }

    private fun recordUnloadFailure(reason: String, error: Throwable): IllegalStateException {
        val messageFa = "آزادسازی کامل مدل قبلی ناموفق بود؛ مدل جدید بارگذاری نشد. " +
            (error.message?.takeIf { it.isNotBlank() } ?: "خطای نامشخص هنگام بستن موتور یا جلسه.")
        _state.value = _state.value.copy(
            phase = RuntimePhase.ERROR,
            lastErrorFa = messageFa
        )
        LocalAiSafeLogger.error(
            component = "LocalModelRuntime",
            event = "model_unload_failed",
            throwable = error,
            metadata = mapOf("reason" to reason)
        )
        return IllegalStateException(messageFa, error)
    }

    private fun clearLoadedModelMetadata() {
        loadedModelId = null
        loadedModelFilePath = null
        loadedAcceleratorPreference = null
        loadedMaxNumTokens = null
        loadedMaxNumImages = null
        loadedSupportsVision = null
        activeConversationId = null
        activeSystemInstructionHash = null
        imagesSentInActiveSession = 0
        sessionNeedsRecreation = true
    }

    override fun close() {
        cancellationRequested.set(true)
        backend.cancelActiveProcess()
        backend.closeConversationSession()
        backend.closeEngine()
        (inferenceDispatcher as? Closeable)?.let { runCatching { it.close() } }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                append("%02x".format(b))
            }
        }
    }

    companion object {
        internal fun defaultMonotonicClockMs(): Long {
            return runCatching { SystemClock.elapsedRealtime() }
                .getOrElse { System.nanoTime() / 1_000_000L }
        }

        internal fun defaultMemorySampler(): RuntimeMemorySampler = RuntimeMemorySampler {
            val jvmHeap = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
                .coerceAtLeast(0L)
            val nativeHeap = runCatching {
                Debug.getNativeHeapAllocatedSize().takeIf { it > 0L }
            }.getOrNull()
            val processPss = runCatching {
                val memInfo = Debug.MemoryInfo()
                Debug.getMemoryInfo(memInfo)
                memInfo.totalPss.takeIf { it > 0 }?.toLong()?.times(1024L)
            }.getOrNull()
            RuntimeMemorySample(
                jvmHeapUsedBytes = jvmHeap,
                nativeHeapBytes = nativeHeap,
                processPssBytes = processPss
            )
        }
    }
}
