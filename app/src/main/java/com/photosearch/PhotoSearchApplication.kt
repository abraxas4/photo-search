package com.photosearch

import android.app.Application
import com.photosearch.utils.AppLogger

class PhotoSearchApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        
        // Initialize logger with global exception handler
        AppLogger.initialize(this)
        AppLogger.i("PhotoSearchApplication", "Application started")
        // v1.0.20: the update check opens the DB, so it runs off the main thread; workers wait for it (UpdateGuard.awaitReady).
        com.photosearch.utils.UpdateGuard.startInBackground(this)
    }
}
