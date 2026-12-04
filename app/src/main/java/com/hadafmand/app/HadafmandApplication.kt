package com.hadafmand.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.hadafmand.app.di.AppContainer

/**
 * Custom Application class for Hadafmand.
 * Initializes and owns the offline [AppContainer] for the lifetime of the app process,
 * triggers non-blocking IO loading of the official holiday pack at startup, and forwards
 * process foreground/background & memory pressure callbacks to the lazy Local AI lifecycle manager.
 */
class HadafmandApplication : Application() {

    lateinit var container: AppContainer
        private set

    private var startedActivityCount: Int = 0
    private var isActivityChangingConfigurations: Boolean = false

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
        registerActivityLifecycleCallbacks(appForegroundObserver)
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

    private val appForegroundObserver = object : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit

        override fun onActivityStarted(activity: Activity) {
            val wasBackgrounded = startedActivityCount == 0 && !isActivityChangingConfigurations
            startedActivityCount++
            isActivityChangingConfigurations = false
            if (wasBackgrounded && ::container.isInitialized) {
                container.handleAppForegrounded()
            }
        }

        override fun onActivityStopped(activity: Activity) {
            isActivityChangingConfigurations = activity.isChangingConfigurations
            startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
            if (startedActivityCount == 0 && !isActivityChangingConfigurations && ::container.isInitialized) {
                container.handleAppBackgrounded()
            }
        }
    }
}
