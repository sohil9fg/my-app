package com.hadafmand.app.core.localai.runtime

import android.content.ComponentCallbacks2
import com.hadafmand.app.core.localai.LocalAiSafeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Coordinates memory-pressure and app-lifecycle reactions for [LocalModelRuntime].
 * Releases native model buffers cleanly on low-memory callbacks and background transitions
 * without blocking the main thread or crashing mid-generation.
 */
class ModelLifecycleManager(
    private val runtime: LocalModelRuntime,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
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
        LocalAiSafeLogger.warn(
            component = "ModelLifecycleManager",
            event = "low_memory_unload"
        )
        scope.launch {
            runtime.unloadModel("on_low_memory")
        }
    }

    fun onAppBackgrounded() {
        if (runtime.stateFlow.value.phase != RuntimePhase.UNLOADED) {
            scope.launch {
                runtime.unloadModel("app_backgrounded")
            }
        }
    }

    suspend fun unloadForModelSwitchOrDelete(modelId: String) {
        if (runtime.stateFlow.value.loadedModelId == modelId || runtime.stateFlow.value.phase != RuntimePhase.UNLOADED) {
            runtime.unloadModel("model_switch_or_delete")
        }
    }
}
