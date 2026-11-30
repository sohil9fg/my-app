package com.hadafmand.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.navigation.HadafmandAppShell
import com.hadafmand.app.ui.theme.HadafmandTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val themeRepository = (application as HadafmandApplication)
            .container
            .themePreferencesRepository

        setContent {
            val themeMode by themeRepository.themeModeFlow.collectAsStateWithLifecycle(
                initialValue = AppThemeMode.SYSTEM
            )
            val coroutineScope = rememberCoroutineScope()

            val useDarkTheme = when (themeMode) {
                AppThemeMode.SYSTEM -> isSystemInDarkTheme()
                AppThemeMode.LIGHT -> false
                AppThemeMode.DARK -> true
            }

            HadafmandTheme(darkTheme = useDarkTheme, forceRtl = true) {
                HadafmandAppShell(
                    themeMode = themeMode,
                    onThemeModeChange = { newMode ->
                        coroutineScope.launch {
                            themeRepository.setThemeMode(newMode)
                        }
                    }
                )
            }
        }
    }
}
