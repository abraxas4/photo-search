package com.photosearch.utils

import android.content.Context
import com.photosearch.data.PhotoDatabase

/**
 * v1.0.19: on the first launch after an app update, an unfinished full re-index (Index Now) is NOT resumed
 * automatically. It is held until the user sees a notice and chooses to continue or to keep it paused.
 * Logs UPDATE_FULL_REINDEX_HELD / UPDATE_FULL_REINDEX_DECISION.
 */
object UpdateGuard {
    private const val PREFS = "indexing"
    private const val KEY_LAST_VERSION = "last_seen_version_code"
    private const val KEY_HOLD = "full_reindex_hold_after_update"
    private const val KEY_HOLD_REMAINING = "full_reindex_hold_remaining"

    private val ready = java.util.concurrent.CountDownLatch(1)

    /**
     * v1.0.20: runs [onAppStart] on a background thread. Application.onCreate runs on the main thread, and the
     * check opens the DB (migration + pre-migration backup), which must not run on the main thread.
     * The indexing worker calls [awaitReady] before deciding whether the full re-index is held.
     */
    fun startInBackground(context: Context) {
        val app = context.applicationContext
        Thread({
            try {
                onAppStart(app)
            } catch (e: Exception) {
                AppLogger.e("UpdateGuard", "UPDATE_CHECK failed: ${e.message}", e)
            } finally {
                ready.countDown()
            }
        }, "update-guard").start()
    }

    /** Waits until the background update check has finished (no time limit added). */
    fun awaitReady() {
        ready.await()
    }

    /** Call once from Application.onCreate (before any worker runs). */
    fun onAppStart(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = try {
            context.packageManager.getPackageInfo(context.packageName, 0).let {
                if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else @Suppress("DEPRECATION") it.versionCode
            }
        } catch (e: Exception) {
            AppLogger.w("UpdateGuard", "UPDATE_CHECK: cannot read versionCode: ${e.message}")
            return
        }
        val last = prefs.getInt(KEY_LAST_VERSION, -1)
        if (last == current) return
        // v1.0.21: the new version is saved only AFTER the hold decision is written (v1.0.20 saved it first, so a kill
        // in between made the next launch skip the check and resume an unfinished full re-index without asking).
        if (last > current) {
            prefs.edit().putInt(KEY_LAST_VERSION, current).commit()
            return
        }
        // Updated (or first launch of a version that records it). Hold only if a full re-index is unfinished.
        val target = IndexPrefs.targetGen(context)
        if (target <= 0) {
            AppLogger.i("UpdateGuard", "UPDATE_CHECK: version $last -> $current, no full re-index requested")
            return
        }
        val remaining = try {
            val dbFile = context.getDatabasePath(DbBackup.DB_NAME)
            if (!dbFile.exists()) 0 else PhotoDatabase.getInstance(context).let { db ->
                kotlinx.coroutines.runBlocking { db.photoDao().getUrisBelowGen(target).size }
            }
        } catch (e: Exception) {
            AppLogger.w("UpdateGuard", "UPDATE_CHECK: cannot count unfinished full re-index: ${e.message}")
            0
        }
        if (remaining > 0) {
            prefs.edit().putBoolean(KEY_HOLD, true).putInt(KEY_HOLD_REMAINING, remaining).commit()
            AppLogger.w("UpdateGuard", "UPDATE_FULL_REINDEX_HELD: version $last -> $current; unfinished full re-index (gen $target, $remaining photos left) will NOT resume until the user decides in the notice")
        } else {
            AppLogger.i("UpdateGuard", "UPDATE_CHECK: version $last -> $current, no unfinished full re-index")
        }
        prefs.edit().putInt(KEY_LAST_VERSION, current).commit()
        AppLogger.i("UpdateGuard", "UPDATE_VERSION_SAVED: version $current saved after the update check finished (hold=${isFullReindexHeld(context)})")
    }

    fun isFullReindexHeld(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HOLD, false)

    fun heldRemaining(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_HOLD_REMAINING, 0)

    /** User decision from the notice. [resume] true = continue the unfinished full re-index. */
    fun decide(context: Context, resume: Boolean) {
        // "Later" keeps the hold, so the unfinished full re-index stays paused (the notice shows again next launch).
        if (resume) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_HOLD, false).commit()
        AppLogger.i("UpdateGuard", "UPDATE_FULL_REINDEX_DECISION: user chose ${if (resume) "CONTINUE" else "KEEP PAUSED (hold stays)"} for the unfinished full re-index")
    }
}
