package com.example.scamguard

import android.app.Application

/**
 * Application entry point that applies the user's persisted Light / Dark / System
 * theme immediately before any Activity or splash surface is rendered.
 */
class ScamGuardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeManager.applySavedTheme(this)
    }
}
