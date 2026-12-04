package com.hadafmand.app.core.localai.runtime

import android.os.SystemClock
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * Production Google AI Edge LiteRT-LM (`0.20.0`) runtime adapter.
 *
 * Hardening guarantees:
 * - Strictly separates text backend (`backend`) and vision backend (`visionBackend`).
 * - Never initializes `visionBackend` for text-only models.
 * - Explicitly sets `automaticToolCalling = false` and `tools = emptyList()` so the model
 *   can never execute unauthorized app mutations autonomously.
 * - Enforces ordered shutdown: `Conversation.close()` ALWAYS runs before `Engine.close()`.
 * - Uses monotonic elapsed time (`SystemClock.elapsedRealtime` / `System.nanoTime`) for load duration.
 */
class LiteRtLmRuntimeAdapter(
    private val clockElapsedMs: () -> Long = ::defaultMonotonicElapsedMs
) : LocalInferenceBackend {

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var activeVisionAccelerator: ActiveAccelerator? = null

    override val isEngineInitialized: Boolean
        get() = engine?.isInitialized() == true

    override val isSessionAlive: Boolean
        get() = conversation?.isAlive == true

    override val isVisionBackendReady: Boolean
        get() = activeVisionAccelerator != null

    override fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult {
        // Ensure clean slate in strict order
        closeConversationSession()
        closeEngine()

        require(config.modelFile.exists() && config.modelFile.isFile) {
            "فایل مدل محلی برای بارگذاری وجود ندارد."
        }
        if (!config.cacheDir.exists()) {
            config.cacheDir.mkdirs()
        }

        val startMs = clockElapsedMs()
        val candidates = buildBackendCandidates(config.acceleratorPreference, config.supportsVision)
        var lastError: Throwable? = null

        for ((textAcc, visionAcc) in candidates) {
            var candidateEngine: Engine? = null
            try {
                val engineConfig = EngineConfig(
                    modelPath = config.modelFile.absolutePath,
                    backend = toLiteRtBackend(textAcc),
                    visionBackend = visionAcc?.let { toLiteRtBackend(it) },
                    audioBackend = null,
                    maxNumTokens = config.maxNumTokens,
                    maxNumImages = if (visionAcc != null) config.maxNumImages.coerceAtLeast(1) else null,
                    cacheDir = config.cacheDir.absolutePath
                )
                candidateEngine = Engine(engineConfig)
                candidateEngine.initialize()
                engine = candidateEngine
                activeVisionAccelerator = visionAcc
                val duration = (clockElapsedMs() - startMs).coerceAtLeast(1L)
                LocalAiSafeLogger.info(
                    component = "LiteRtLmRuntimeAdapter",
                    event = "engine_initialized",
                    metadata = mapOf(
                        "modelId" to config.modelId,
                        "textBackend" to textAcc.name,
                        "visionBackend" to (visionAcc?.name ?: "NONE"),
                        "loadMs" to duration
                    )
                )
                return RuntimeInitResult(
                    textAccelerator = textAcc,
                    visionAccelerator = visionAcc,
                    loadDurationMs = duration
                )
            } catch (t: Throwable) {
                lastError = t
                runCatching { candidateEngine?.close() }
                LocalAiSafeLogger.warn(
                    component = "LiteRtLmRuntimeAdapter",
                    event = "backend_init_fallback",
                    metadata = mapOf(
                        "modelId" to config.modelId,
                        "textBackend" to textAcc.name,
                        "visionBackend" to (visionAcc?.name ?: "NONE"),
                        "errorType" to t.javaClass.simpleName
                    )
                )
            }
        }

        throw IllegalStateException(
            "بارگذاری موتور محلی LiteRT-LM ناموفق بود.",
            lastError
        )
    }

    override fun createConversationSession(config: SessionCreateConfig) {
        val activeEngine = engine ?: throw IllegalStateException("موتور محلی هنوز بارگذاری نشده است.")
        closeConversationSession()

        val initialMessages = config.initialHistory.map { seed ->
            if (seed.isUser) Message.user(seed.text) else Message.model(seed.text)
        }

        val conversationConfig = ConversationConfig(
            systemInstruction = Contents.of(config.systemInstruction),
            initialMessages = initialMessages,
            tools = emptyList(),
            samplerConfig = SamplerConfig(
                topK = config.topK,
                topP = config.topP,
                temperature = config.temperature
            ),
            automaticToolCalling = false, // Mandatory safety gate: never auto-execute app tools
            maxOutputToken = config.maxOutputTokens
        )

        conversation = activeEngine.createConversation(conversationConfig)
        LocalAiSafeLogger.info(
            component = "LiteRtLmRuntimeAdapter",
            event = "session_created",
            metadata = mapOf(
                "conversationId" to config.conversationId,
                "seedCount" to initialMessages.size
            )
        )
    }

    override fun streamResponse(prompt: InferencePrompt): Flow<String> {
        val activeConversation = conversation
            ?: throw IllegalStateException("جلسه گفت‌وگوی محلی آماده نیست.")

        if (prompt.imageBytes != null && activeVisionAccelerator == null) {
            throw UnsupportedOperationException("مدل فعال فاقد موتور تحلیل تصویر (Vision) است.")
        }

        val contents = if (prompt.imageBytes != null) {
            Contents.of(
                listOf(
                    Content.ImageBytes(prompt.imageBytes),
                    Content.Text(prompt.text)
                )
            )
        } else {
            Contents.of(prompt.text)
        }

        return activeConversation.sendMessageAsync(contents).mapNotNull { message ->
            extractTextChunk(message).takeIf { it.isNotEmpty() }
        }
    }

    override fun cancelActiveProcess() {
        runCatching {
            conversation?.cancelProcess()
        }.onFailure { err ->
            LocalAiSafeLogger.warn(
                component = "LiteRtLmRuntimeAdapter",
                event = "cancel_process_error",
                metadata = mapOf("errorType" to err.javaClass.simpleName)
            )
        }
    }

    override fun closeConversationSession() {
        val current = conversation
        conversation = null
        if (current != null) {
            runCatching { current.close() }.onFailure { err ->
                LocalAiSafeLogger.warn(
                    component = "LiteRtLmRuntimeAdapter",
                    event = "session_close_error",
                    metadata = mapOf("errorType" to err.javaClass.simpleName)
                )
            }
        }
    }

    override fun closeEngine() {
        // Strict ordered shutdown: session MUST close before engine
        closeConversationSession()
        val current = engine
        engine = null
        activeVisionAccelerator = null
        if (current != null) {
            runCatching { current.close() }.onFailure { err ->
                LocalAiSafeLogger.warn(
                    component = "LiteRtLmRuntimeAdapter",
                    event = "engine_close_error",
                    metadata = mapOf("errorType" to err.javaClass.simpleName)
                )
            }
        }
    }

    internal sealed interface StreamContentPart {
        data class Text(val value: String) : StreamContentPart
        data object NonText : StreamContentPart
        data object Unreadable : StreamContentPart
    }

    internal fun extractTextChunk(message: Message): String {
        val contents = runCatching { message.contents.contents }.getOrElse {
            LocalAiSafeLogger.warn(
                component = "LiteRtLmRuntimeAdapter",
                event = "unreadable_stream_message_ignored"
            )
            return ""
        }
        val mapped = contents.map { content ->
            when (content) {
                is Content.Text -> StreamContentPart.Text(content.text)
                else -> StreamContentPart.NonText
            }
        }
        return extractValidatedTextParts(mapped)
    }

    /**
     * Pure validated text extractor for streamed LiteRT-LM message parts.
     * - Concatenates ONLY non-empty [StreamContentPart.Text] parts.
     * - Ignores [StreamContentPart.NonText] and [StreamContentPart.Unreadable] parts.
     * - Never invokes `toString()` on raw SDK objects or arbitrary payload containers.
     */
    internal fun extractValidatedTextParts(parts: List<StreamContentPart>): String {
        if (parts.isEmpty()) return ""
        val sb = StringBuilder()
        for (part in parts) {
            if (part is StreamContentPart.Text && part.value.isNotEmpty()) {
                sb.append(part.value)
            }
        }
        return sb.toString()
    }

    /**
     * Applies the exact filtering contract used by [streamResponse] on extracted stream chunks.
     */
    internal fun filterValidatedStreamChunks(chunks: List<List<StreamContentPart>>): List<String> {
        return chunks.mapNotNull { parts ->
            extractValidatedTextParts(parts).takeIf { it.isNotEmpty() }
        }
    }

    private fun toLiteRtBackend(accelerator: ActiveAccelerator): Backend {
        return when (accelerator) {
            ActiveAccelerator.CPU -> Backend.CPU()
            ActiveAccelerator.GPU -> Backend.GPU()
        }
    }

    /**
     * Resolves ordered `(textBackend, visionBackend)` initialization candidates.
     * - `AUTO`: conservative CPU-first default consistent across text and vision models,
     *   never claiming GPU acceleration unless a GPU backend actually initializes.
     * - `CPU_ONLY`: strictly CPU only.
     * - `GPU_PREFERRED`: attempts experimental GPU first with automatic fallback to CPU.
     */
    internal fun buildBackendCandidates(
        preference: AcceleratorPreference,
        supportsVision: Boolean
    ): List<Pair<ActiveAccelerator, ActiveAccelerator?>> {
        if (!supportsVision) {
            return when (preference) {
                AcceleratorPreference.AUTO,
                AcceleratorPreference.CPU_ONLY -> listOf(ActiveAccelerator.CPU to null)
                AcceleratorPreference.GPU_PREFERRED -> listOf(
                    ActiveAccelerator.GPU to null,
                    ActiveAccelerator.CPU to null
                )
            }
        }
        return when (preference) {
            AcceleratorPreference.CPU_ONLY -> listOf(
                ActiveAccelerator.CPU to ActiveAccelerator.CPU
            )
            AcceleratorPreference.AUTO -> listOf(
                ActiveAccelerator.CPU to ActiveAccelerator.CPU,
                ActiveAccelerator.CPU to ActiveAccelerator.GPU
            )
            AcceleratorPreference.GPU_PREFERRED -> listOf(
                ActiveAccelerator.GPU to ActiveAccelerator.GPU,
                ActiveAccelerator.CPU to ActiveAccelerator.GPU,
                ActiveAccelerator.CPU to ActiveAccelerator.CPU
            )
        }
    }

    companion object {
        internal fun defaultMonotonicElapsedMs(): Long {
            return runCatching { SystemClock.elapsedRealtime() }
                .getOrElse { System.nanoTime() / 1_000_000L }
        }
    }
}
