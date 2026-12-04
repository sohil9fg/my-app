package com.hadafmand.app.core.localai.runtime

import android.content.ComponentCallbacks2
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates memory-pressure and app-lifecycle reactions for [LocalModelRuntime].
 * Releases native model buffers cleanly on low-memory callbacks and sustained background
 * transitions without blocking the main thread, crashing mid-generation, or prematurely
 * unloading during brief system picker (Photo Picker / SAF) hops.
 */
class ModelLifecycleManager(
    private val runtime: LocalModelRuntime,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val backgroundUnloadGraceMs: Long = DEFAULT_BACKGROUND_UNLOAD_GRACE_MS
) {
    private val lock = Any()

    @Volatile
    private var pendingBackgroundUnloadJob: Job? = null

    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        val shouldUnload = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> true
            else -> false
        }
        if (shouldUnload && runtime.stateFlow.value.phase != RuntimePhase.UNLOADED) {
            cancelPendingBackgroundUnload()
            LocalAiSafeLogger.warn(
                component = "ModelLifecycleManager",
                event = "trim_memory_unload",
                metadata = mapOf("level" to level)
            )
            scope.launch {
                runtime.unloadModel("trim_memory_$level")
            }
        }
    }

    fun onLowMemory() {
        cancelPendingBackgroundUnload()
        LocalAiSafeLogger.warn(
            component = "ModelLifecycleManager",
            event = "low_memory_unload"
        )
        scope.launch {
            runtime.unloadModel("on_low_memory")
        }
    }

    /**
     * Schedules model unload after [backgroundUnloadGraceMs] when all app activities stop.
     * Cancelled automatically if the user returns via [onAppForegrounded] (e.g., returning
     * from Photo Picker or SAF file picker).
     */
    fun onAppBackgrounded() {
        if (runtime.stateFlow.value.phase == RuntimePhase.UNLOADED) return
        synchronized(lock) {
            pendingBackgroundUnloadJob?.cancel()
            LocalAiSafeLogger.info(
                component = "ModelLifecycleManager",
                event = "app_backgrounded_unload_scheduled",
                metadata = mapOf("graceMs" to backgroundUnloadGraceMs)
            )
            pendingBackgroundUnloadJob = scope.launch {
                if (backgroundUnloadGraceMs > 0L) {
                    delay(backgroundUnloadGraceMs)
                }
                if (runtime.stateFlow.value.phase != RuntimePhase.UNLOADED) {
                    runtime.unloadModel("app_backgrounded")
                }
            }
        }
    }

    /**
     * Cancels any pending background unload when the app returns to the foreground.
     */
    fun onAppForegrounded() {
        val cancelled = cancelPendingBackgroundUnload()
        if (cancelled) {
            LocalAiSafeLogger.info(
                component = "ModelLifecycleManager",
                event = "app_foregrounded_unload_cancelled"
            )
        }
    }

    suspend fun unloadForModelSwitchOrDelete(modelId: String) {
        cancelPendingBackgroundUnload()
        if (runtime.stateFlow.value.loadedModelId == modelId || runtime.stateFlow.value.phase != RuntimePhase.UNLOADED) {
            runtime.unloadModel("model_switch_or_delete")
        }
    }

    private fun cancelPendingBackgroundUnload(): Boolean = synchronized(lock) {
        val job = pendingBackgroundUnloadJob
        pendingBackgroundUnloadJob = null
        if (job != null && job.isActive) {
            job.cancel()
            true
        } else {
            false
        }
    }

    companion object {
        const val DEFAULT_BACKGROUND_UNLOAD_GRACE_MS = 60_000L
    }
}
