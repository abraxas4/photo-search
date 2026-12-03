package com.photosearch.utils

import android.os.Debug

/** One-line memory description for log lines ("heap 123/512 MB, native 45 MB"). */
object MemStats {
    fun describe(): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) shr 20
        val maxMb = rt.maxMemory() shr 20
        val nativeMb = try { Debug.getNativeHeapAllocatedSize() shr 20 } catch (e: Throwable) { -1L }
        return "heap ${usedMb}/${maxMb} MB, native ${nativeMb} MB"
    }
}
