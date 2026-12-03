package com.photosearch

import android.app.Application
import com.photosearch.utils.AppLogger

class PhotoSearchApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        
        // Initialize logger with global exception handler
        AppLogger.initialize(this)
        AppLogger.i("PhotoSearchApplication", "Application started")
    }
}
