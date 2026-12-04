package com.hadafmand.app.core.localai

import android.util.Log

/**
 * Redacted structured logger for Hadafmand Local AI.
 *
 * Security rule: NEVER log user prompt text, assistant replies, extracted document text,
 * personal file names, or image bytes. Only operational event codes, non-sensitive model IDs,
 * byte sizes, and exception class names are emitted.
 */
object LocalAiSafeLogger {
    private const val TAG = "HadafmandLocalAI"

    @Volatile
    private var sink: ((level: Int, tag: String, message: String) -> Unit)? = null

    internal fun setTestSink(customSink: ((level: Int, tag: String, message: String) -> Unit)?) {
        sink = customSink
    }

    fun info(component: String, event: String, metadata: Map<String, Any?> = emptyMap()) {
        emit(Log.INFO, format(component, event, metadata))
    }

    fun warn(component: String, event: String, metadata: Map<String, Any?> = emptyMap()) {
        emit(Log.WARN, format(component, event, metadata))
    }

    fun error(
        component: String,
        event: String,
        throwable: Throwable? = null,
        metadata: Map<String, Any?> = emptyMap()
    ) {
        val safeMeta = if (throwable != null) {
            metadata + ("errorType" to throwable.javaClass.simpleName)
        } else {
            metadata
        }
        emit(Log.ERROR, format(component, event, safeMeta))
    }

    private fun format(component: String, event: String, metadata: Map<String, Any?>): String {
        val sanitized = metadata.entries.joinToString(separator = ", ") { (k, v) ->
            val safeKey = k.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val safeVal = sanitizeValue(safeKey, v)
            "$safeKey=$safeVal"
        }
        return if (sanitized.isEmpty()) "[$component] $event" else "[$component] $event {$sanitized}"
    }

    private fun sanitizeValue(key: String, value: Any?): String {
        val lower = key.lowercase()
        if (
            lower.contains("prompt") ||
            lower.contains("message") ||
            lower.contains("content") ||
            lower.contains("text") ||
            lower.contains("reply") ||
            lower.contains("token") ||
            lower.contains("secret") ||
            lower.contains("password") ||
            lower.contains("filename")
        ) {
            return "<REDACTED>"
        }
        val raw = value?.toString() ?: "null"
        return raw.replace('\n', ' ').replace('\r', ' ').take(96)
    }

    private fun emit(level: Int, message: String) {
        val custom = sink
        if (custom != null) {
            custom(level, TAG, message)
            return
        }
        runCatching {
            when (level) {
                Log.ERROR -> Log.e(TAG, message)
                Log.WARN -> Log.w(TAG, message)
                else -> Log.i(TAG, message)
            }
        }
    }
}
