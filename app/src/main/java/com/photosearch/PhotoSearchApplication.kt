package com.photosearch

import android.app.Application
import com.photosearch.utils.AppLogger

class PhotoSearchApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        
        // Initialize logger with global exception handler
        AppLogger.initialize(this)
        AppLogger.i("PhotoSearchApplication", "Application started")
        try { com.photosearch.utils.UpdateGuard.onAppStart(this) }
        catch (e: Exception) { AppLogger.e("PhotoSearchApplication", "UPDATE_CHECK failed: ${e.message}", e) }
    }
}
