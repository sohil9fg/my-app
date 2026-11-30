package com.hadafmand.app

import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.ui.navigation.HadafmandDestination
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM unit tests for Phase 1 Hadafmand navigation metadata and theme mode preferences.
 */
class HadafmandUnitTest {

    @Test
    fun navigationDestinations_containsExactlyFiveUniqueRoutesInOrder() {
        val routes = HadafmandDestination.entries.map { it.route }
        assertEquals(
            listOf("home", "calendar", "assignments", "smart", "profile"),
            routes
        )
        assertEquals(5, routes.toSet().size)
    }

    @Test
    fun appThemeMode_parsesValidValuesAndDefaultsToSystem() {
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageValue("SYSTEM"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromStorageValue("LIGHT"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromStorageValue("DARK"))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageValue(null))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromStorageValue("UNKNOWN"))
    }
}
