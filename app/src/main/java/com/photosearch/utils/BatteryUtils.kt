package com.photosearch.utils

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

object BatteryUtils {
    
    private const val MIN_BATTERY_PERCENT = 50
    
    fun shouldIndexBasedOnBattery(context: Context): Boolean {
        val batteryStatus = getBatteryStatus(context)
        val isCharging = batteryStatus.isCharging
        val batteryPercent = batteryStatus.batteryPercent
        
        // Index if charging OR battery >= 50%
        return isCharging || batteryPercent >= MIN_BATTERY_PERCENT
    }
    
    fun getBatteryStatus(context: Context): BatteryStatus {
        return try {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            
            val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL
            
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            
            val batteryPercent = if (level >= 0 && scale > 0) {
                (level.toFloat() / scale.toFloat() * 100).toInt()
            } else {
                com.photosearch.utils.AppLogger.w("BatteryUtils", "Unknown battery level, defaulting to 100%")
                100 // Default to 100 if unknown
            }
            
            BatteryStatus(isCharging, batteryPercent)
        } catch (e: Exception) {
            com.photosearch.utils.AppLogger.e("BatteryUtils", "Failed to get battery status, defaulting to safe values", e)
            BatteryStatus(isCharging = false, batteryPercent = 100)
        }
    }
    
    data class BatteryStatus(
        val isCharging: Boolean,
        val batteryPercent: Int
    )
}
