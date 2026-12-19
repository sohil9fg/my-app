package com.hadafmand.app.core.localai.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelDownloadSourceId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.localAiPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_local_ai_preferences"
)

/**
 * Independent attachment retention policy (Setting C, separated from History and Memory).
 */
enum class AttachmentRetentionPolicy(val labelFa: String) {
    KEEP_WITH_CONVERSATION("نگهداری همراه مکالمه تا زمان حذف"),
    DELETE_AFTER_SEND("حذف خودکار پیوست پس از ارسال"),
    MANUAL_ONLY("حذف صرفاً با دستور دستی کاربر")
}

/**
 * Lightweight user preferences for Hadafmand Local AI.
 * Security rule: NEVER stores conversation messages, extracted document text, or model binaries.
 */
data class LocalAiPreferences(
    val selectionMode: ModelSelectionMode = ModelSelectionMode.AUTOMATIC,
    val activeModelId: String? = null,
    val manualModelId: String? = null,
    val acceleratorPreference: AcceleratorPreference = AcceleratorPreference.AUTO,
    /** Setting A: Conversation history retention. */
    val saveConversationHistory: Boolean = true,
    /** Setting B: Long-term AI conversational memory (opt-in, separated from history). */
    val aiConversationalMemoryEnabled: Boolean = false,
    /** Setting C: Local attachment retention policy. */
    val attachmentRetentionPolicy: AttachmentRetentionPolicy = AttachmentRetentionPolicy.KEEP_WITH_CONVERSATION,
    val wifiOnlyDownloads: Boolean = true,
    val preferredDownloadSource: ModelDownloadSourceId = ModelDownloadSourceId.HUGGING_FACE,
    val mirrorDownloadsEnabled: Boolean = false,
    val starterOfferDismissed: Boolean = false,
    val contextTurnLimit: Int = DEFAULT_CONTEXT_TURN_LIMIT
) {
    companion object {
        const val MIN_CONTEXT_TURN_LIMIT = 4
        const val MAX_CONTEXT_TURN_LIMIT = 24
        const val DEFAULT_CONTEXT_TURN_LIMIT = 12
    }
}

class LocalAiPreferencesRepository(
    private val dataStore: DataStore<Preferences>
) {
    constructor(context: Context) : this(context.applicationContext.localAiPreferencesDataStore)

    private object Keys {
        val SELECTION_MODE = stringPreferencesKey("local_ai_selection_mode")
        val ACTIVE_MODEL_ID = stringPreferencesKey("local_ai_active_model_id")
        val MANUAL_MODEL_ID = stringPreferencesKey("local_ai_manual_model_id")
        val ACCELERATOR = stringPreferencesKey("local_ai_accelerator")
        val SAVE_HISTORY = booleanPreferencesKey("local_ai_save_history")
        val AI_MEMORY_ENABLED = booleanPreferencesKey("local_ai_memory_enabled")
        val ATTACHMENT_RETENTION = stringPreferencesKey("local_ai_attachment_retention")
        val WIFI_ONLY = booleanPreferencesKey("local_ai_wifi_only")
        val CONTEXT_TURN_LIMIT = intPreferencesKey("local_ai_context_turn_limit")
        val DOWNLOAD_SOURCE = stringPreferencesKey("local_ai_download_source")
        val MIRROR_ENABLED = booleanPreferencesKey("local_ai_mirror_enabled")
        val STARTER_DISMISSED = booleanPreferencesKey("local_ai_starter_dismissed")
    }

    val preferencesFlow: Flow<LocalAiPreferences> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            LocalAiPreferences(
                selectionMode = prefs[Keys.SELECTION_MODE]
                    ?.let { runCatching { ModelSelectionMode.valueOf(it) }.getOrNull() }
                    ?: ModelSelectionMode.AUTOMATIC,
                activeModelId = prefs[Keys.ACTIVE_MODEL_ID]?.takeIf { it.isNotBlank() },
                manualModelId = prefs[Keys.MANUAL_MODEL_ID]?.takeIf { it.isNotBlank() },
                acceleratorPreference = prefs[Keys.ACCELERATOR]
                    ?.let { runCatching { AcceleratorPreference.valueOf(it) }.getOrNull() }
                    ?: AcceleratorPreference.AUTO,
                saveConversationHistory = prefs[Keys.SAVE_HISTORY] ?: true,
                aiConversationalMemoryEnabled = prefs[Keys.AI_MEMORY_ENABLED] ?: false,
                attachmentRetentionPolicy = prefs[Keys.ATTACHMENT_RETENTION]
                    ?.let { runCatching { AttachmentRetentionPolicy.valueOf(it) }.getOrNull() }
                    ?: AttachmentRetentionPolicy.KEEP_WITH_CONVERSATION,
                wifiOnlyDownloads = prefs[Keys.WIFI_ONLY] ?: true,
                preferredDownloadSource = prefs[Keys.DOWNLOAD_SOURCE]?.let { runCatching { ModelDownloadSourceId.valueOf(it) }.getOrNull() } ?: ModelDownloadSourceId.HUGGING_FACE,
                mirrorDownloadsEnabled = prefs[Keys.MIRROR_ENABLED] ?: false,
                starterOfferDismissed = prefs[Keys.STARTER_DISMISSED] ?: false,
                contextTurnLimit = (prefs[Keys.CONTEXT_TURN_LIMIT] ?: LocalAiPreferences.DEFAULT_CONTEXT_TURN_LIMIT)
                    .coerceIn(LocalAiPreferences.MIN_CONTEXT_TURN_LIMIT, LocalAiPreferences.MAX_CONTEXT_TURN_LIMIT)
            )
        }

    suspend fun currentPreferences(): LocalAiPreferences = preferencesFlow.first()

    suspend fun setSelectionMode(mode: ModelSelectionMode) {
        dataStore.edit { it[Keys.SELECTION_MODE] = mode.name }
    }

    suspend fun setActiveModelId(modelId: String?) {
        dataStore.edit { prefs ->
            if (modelId.isNullOrBlank()) {
                prefs.remove(Keys.ACTIVE_MODEL_ID)
            } else {
                prefs[Keys.ACTIVE_MODEL_ID] = modelId
            }
        }
    }

    suspend fun setManualModelId(modelId: String?) {
        dataStore.edit { prefs ->
            if (modelId.isNullOrBlank()) {
                prefs.remove(Keys.MANUAL_MODEL_ID)
            } else {
                prefs[Keys.MANUAL_MODEL_ID] = modelId
            }
        }
    }

    suspend fun setAcceleratorPreference(pref: AcceleratorPreference) {
        dataStore.edit { it[Keys.ACCELERATOR] = pref.name }
    }

    suspend fun setSaveConversationHistory(enabled: Boolean) {
        dataStore.edit { it[Keys.SAVE_HISTORY] = enabled }
    }

    suspend fun setAiConversationalMemoryEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.AI_MEMORY_ENABLED] = enabled }
    }

    suspend fun setAttachmentRetentionPolicy(policy: AttachmentRetentionPolicy) {
        dataStore.edit { it[Keys.ATTACHMENT_RETENTION] = policy.name }
    }

    suspend fun setWifiOnlyDownloads(enabled: Boolean) {
        dataStore.edit { it[Keys.WIFI_ONLY] = enabled }
    }

    suspend fun setDownloadSource(source: ModelDownloadSourceId) { dataStore.edit { it[Keys.DOWNLOAD_SOURCE] = source.name } }

    suspend fun setMirrorDownloadsEnabled(enabled: Boolean) { dataStore.edit { it[Keys.MIRROR_ENABLED] = enabled } }

    suspend fun setStarterOfferDismissed(dismissed: Boolean) { dataStore.edit { it[Keys.STARTER_DISMISSED] = dismissed } }

    suspend fun setContextTurnLimit(limit: Int) {
        val clamped = limit.coerceIn(
            LocalAiPreferences.MIN_CONTEXT_TURN_LIMIT,
            LocalAiPreferences.MAX_CONTEXT_TURN_LIMIT
        )
        dataStore.edit { it[Keys.CONTEXT_TURN_LIMIT] = clamped }
    }
}
