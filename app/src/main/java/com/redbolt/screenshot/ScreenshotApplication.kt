package com.redbolt.screenshot

import android.app.Application
import com.redbolt.screenshot.handler.ScreenshotPreferences

class ScreenshotApplication : Application() {
    lateinit var preferences: ScreenshotPreferences
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = ScreenshotPreferences(this)
    }
}
