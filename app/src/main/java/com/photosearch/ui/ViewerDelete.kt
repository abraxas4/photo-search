package com.photosearch.ui

import com.photosearch.utils.AppLogger

/** v1.0.15: which photo the full-screen viewer shows after the current one was deleted (pure, unit-tested). */
object ViewerDelete {
    data class Result<T>(val items: List<T>, val index: Int) {
        val closed: Boolean get() = items.isEmpty()
    }

    /**
     * Removes the item at [current] from [items]. The next item takes its place; if it was the last item, the
     * previous one is shown; if nothing is left, the result is closed. Logs PHOTO_VIEWER_DELETE_NEXT.
     */
    fun <T> afterDelete(items: List<T>, current: Int, key: (T) -> String): Result<T> {
        if (current !in items.indices) return Result(items, current.coerceIn(0, maxOf(0, items.size - 1)))
        val from = key(items[current])
        val rest = items.filterIndexed { i, _ -> i != current }
        val index = if (current < rest.size) current else rest.size - 1
        val to = if (rest.isEmpty()) "closed" else key(rest[index])
        AppLogger.i("Viewer", "PHOTO_VIEWER_DELETE_NEXT: from $from to $to (${rest.size} photos left in the viewer)")
        return Result(rest, maxOf(0, index))
    }
}
