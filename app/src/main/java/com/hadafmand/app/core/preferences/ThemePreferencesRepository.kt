package com.hadafmand.app.core.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class AppThemeMode(val storageValue: String) {
    SYSTEM("SYSTEM"),
    LIGHT("LIGHT"),
    DARK("DARK");

    companion object {
        fun fromStorageValue(value: String?): AppThemeMode =
            entries.firstOrNull { it.storageValue == value } ?: SYSTEM
    }
}

private val Context.hadafmandPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_ui_preferences"
)

/**
 * Local-only DataStore Preferences repository for Phase 1 UI appearance settings.
 */
class ThemePreferencesRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("app_theme_mode")
    }

    val themeModeFlow: Flow<AppThemeMode> =
        context.hadafmandPreferencesDataStore.data.map { prefs ->
            AppThemeMode.fromStorageValue(prefs[Keys.THEME_MODE])
        }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.hadafmandPreferencesDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.storageValue
        }
    }
}
