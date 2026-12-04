package com.photosearch.utils

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Full re-index generation. "Index Now" raises the target; every photo whose indexGen is below it gets the
 * full pipeline again (one photo at a time, persisted per photo, so a kill resumes where it stopped).
 */
object IndexPrefs {
    private const val PREFS = "indexing"
    private const val KEY_TARGET_GEN = "full_reindex_target_gen"
    private val _target = MutableStateFlow(-1)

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
}
