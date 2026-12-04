package com.hadafmand.app

import android.app.Application
import com.hadafmand.app.di.AppContainer

/**
 * Custom Application class for Hadafmand.
 * Initializes and owns the offline [AppContainer] for the lifetime of the app process
 * and triggers non-blocking IO loading of the official holiday pack at startup.
 */
class HadafmandApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
        container.initializeOfficialHolidayPackAsync()
        container.initializeSchoolTimeZoneAsync()
        container.initializeProfileSyncRecoveryAsync()
        container.initializeBackgroundMaintenanceAsync()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized) {
            container.handleTrimMemory(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::container.isInitialized) {
            container.handleLowMemory()
        }
    }
}
