package com.photosearch.utils

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Full re-index generation and rotated-only re-index flag.
 * "Index Now" raises the target; every photo whose indexGen is below it gets the
 * full pipeline again (one photo at a time, persisted per photo, so a kill resumes where it stopped).
 */
object IndexPrefs {
    private const val PREFS = "indexing"
    private const val KEY_TARGET_GEN = "full_reindex_target_gen"
    private const val KEY_ROTATED_REINDEX = "rotated_only_reindex_pending"
    private const val KEY_PLACE_ALIAS_VER = "place_alias_version"
    private const val KEY_COUNTRY_ALIAS_VER = "country_alias_version"
    private const val KEY_TEXT_NORM_VER = "text_norm_backfill_version"

    private val _target = MutableStateFlow(-1)
    private val _rotatedPending = MutableStateFlow(false)

    fun targetGen(context: Context): Int {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_TARGET_GEN, 0)
        if (_target.value != v) _target.value = v
        return v
    }

    fun targetFlow(context: Context): StateFlow<Int> { targetGen(context); return _target }

    /** Returns the new target generation. */
    fun requestFullReindex(context: Context, currentMaxGen: Int): Int {
        val next = maxOf(targetGen(context), currentMaxGen) + 1
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_TARGET_GEN, next).commit()
        _target.value = next
        return next
    }

    /**
     * v1.0.18: Syncs targetGen to the restored DB's MAX(indexGen) and resets cheap idempotent
     * backfill flags so restoring a backup never auto-triggers a full re-index.
     */
    fun syncAfterRestore(context: Context, restoredMaxGen: Int) {
        val safeGen = maxOf(0, restoredMaxGen)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_TARGET_GEN, safeGen)
            .putBoolean(KEY_ROTATED_REINDEX, false)
            .putInt(KEY_PLACE_ALIAS_VER, 0)
            .putInt(KEY_COUNTRY_ALIAS_VER, 0)
            .putInt(KEY_TEXT_NORM_VER, 0)
            .commit()
        // v1.0.22: while a restore holds the DB lock, do not notify observers yet. They would query the DB on the
        // main thread during the restore, fail with DatabaseBusyException and stop. Published by publishAfterRestore().
        if (com.photosearch.data.PhotoDatabase.isRestoreInProgress) {
            pendingTargetPublish = true
            pendingTargetValue = safeGen
            AppLogger.i("IndexPrefs", "RESTORE_TARGET_PUBLISH_DEFERRED: full_reindex_target_gen=$safeGen saved; observers are notified after the restore unlocks")
        } else {
            _target.value = safeGen
        }
        _rotatedPending.value = false
    }

    /** v1.0.24: snapshot of the indexing preferences that syncAfterRestore changes. */
    fun snapshotForRestore(context: Context): Map<String, Any?> {
        val all = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        return listOf(KEY_TARGET_GEN, KEY_ROTATED_REINDEX, KEY_PLACE_ALIAS_VER, KEY_COUNTRY_ALIAS_VER, KEY_TEXT_NORM_VER)
            .associateWith { all[it] }
    }

    /** v1.0.24: puts back the indexing preferences after an automatic rollback. Still published only after unlock. */
    fun rollbackRestore(context: Context, snapshot: Map<String, Any?>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ed = prefs.edit()
        for ((k, v) in snapshot) {
            when (v) {
                null -> ed.remove(k)
                is Int -> ed.putInt(k, v)
                is Boolean -> ed.putBoolean(k, v)
                else -> AppLogger.w("IndexPrefs", "FACE_DB_RESTORE_ROLLBACK_PREF_SKIPPED: unexpected type for $k")
            }
        }
        ed.commit()
        pendingTargetValue = prefs.getInt(KEY_TARGET_GEN, 0)
        pendingTargetPublish = true
        _rotatedPending.value = prefs.getBoolean(KEY_ROTATED_REINDEX, false)
        AppLogger.i("IndexPrefs", "FACE_DB_RESTORE_ROLLBACK_PREFS: previous indexing preferences restored (full_reindex_target_gen=$pendingTargetValue)")
    }

    @Volatile private var pendingTargetPublish = false
    @Volatile private var pendingTargetValue = 0

    /** v1.0.22: called after the restore lock is released; notifies target observers (they re-subscribe to the new DB). */
    fun publishAfterRestore() {
        if (!pendingTargetPublish) return
        pendingTargetPublish = false
        val v = pendingTargetValue
        _target.value = v
        AppLogger.i("IndexPrefs", "RESTORE_TARGET_PUBLISHED: full_reindex_target_gen=$v published after restore unlock")
    }

    /** v1.0.18: Queue a pass that re-analyzes ONLY photos with non-zero EXIF rotation/flip. */
    fun requestRotatedReindex(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ROTATED_REINDEX, true)
            .commit()
        _rotatedPending.value = true
    }

    fun isRotatedReindexPending(context: Context): Boolean {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ROTATED_REINDEX, false)
        if (_rotatedPending.value != v) _rotatedPending.value = v
        return v
    }

    fun clearRotatedReindex(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ROTATED_REINDEX, false)
            .commit()
        _rotatedPending.value = false
    }
}
