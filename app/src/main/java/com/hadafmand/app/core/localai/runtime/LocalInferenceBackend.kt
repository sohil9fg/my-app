package com.hadafmand.app.core.localai.runtime

import com.hadafmand.app.core.localai.model.AcceleratorPreference
import kotlinx.coroutines.flow.Flow
import java.io.File

enum class ActiveAccelerator(val labelFa: String) {
    CPU("پردازنده مرکزی (CPU)"),
    GPU("پردازنده گرافیکی (GPU)")
}

data class RuntimeInitConfig(
    val modelId: String,
    val modelFile: File,
    val cacheDir: File,
    val supportsVision: Boolean,
    val maxNumTokens: Int = 4096,
    val acceleratorPreference: AcceleratorPreference = AcceleratorPreference.AUTO,
    val maxNumImages: Int = DEFAULT_MAX_NUM_IMAGES
) {
    companion object {
        const val DEFAULT_MAX_NUM_IMAGES = 4
    }
}

data class RuntimeInitResult(
    val textAccelerator: ActiveAccelerator,
    val visionAccelerator: ActiveAccelerator?,
    val loadDurationMs: Long
)

data class HistorySeedMessage(
    val isUser: Boolean,
    val text: String
)

data class SessionCreateConfig(
    val conversationId: String,
    val systemInstruction: String,
    val initialHistory: List<HistorySeedMessage>,
    val temperature: Double = 0.65,
    val topK: Int = 40,
    val topP: Double = 0.90,
    val maxOutputTokens: Int = 1024
)

data class InferencePrompt(
    val text: String,
    val imageBytes: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InferencePrompt) return false
        return text == other.text && imageBytes.contentEquals(other.imageBytes)
    }

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Abstraction over the native on-device LLM inference backend (LiteRT-LM).
 * Allows production execution via [LiteRtLmRuntimeAdapter] and deterministic JVM/Robolectric
 * lifecycle testing without requiring a physical ARM64 NPU/GPU device.
 */
interface LocalInferenceBackend {
    val isEngineInitialized: Boolean
    val isSessionAlive: Boolean
    val isVisionBackendReady: Boolean

    fun initializeEngine(config: RuntimeInitConfig): RuntimeInitResult

    fun createConversationSession(config: SessionCreateConfig)

    fun streamResponse(prompt: InferencePrompt): Flow<String>

    fun cancelActiveProcess()

    fun closeConversationSession()

    fun closeEngine()
}
