package com.photosearch.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

/**
 * While indexing, Room re-emits the whole result list after every indexed photo, which made the grid flicker.
 * The first list of a query/filter is shown at once; after that, updates are coalesced: at most one new list
 * every RESULTS_DEBOUNCE_MS (always the latest one, nothing is dropped for good). Applies to every path
 * (empty query = all photos, text search, Business Cards, Tags).
 */
object ResultListDebounce {
    /** PROVISIONAL (user approved debouncing in principle, value ~2 s not yet confirmed). Logs RESULTS_DEBOUNCED. */
    const val RESULTS_DEBOUNCE_MS = 2000L

    /** Emits the first value immediately, then the latest value at most once per [periodMs]. */
    fun <T> Flow<T>.throttleLatest(periodMs: Long = RESULTS_DEBOUNCE_MS, onCoalesced: (Int) -> Unit = {}): Flow<T> = channelFlow {
        var pending: Any? = NONE
        var coalesced = 0
        var cooling: Job? = null
        fun startCooldown() {
            cooling = launch {
                while (true) {
                    delay(periodMs)
                    if (pending === NONE) { cooling = null; break }
                    @Suppress("UNCHECKED_CAST") val v = pending as T
                    val n = coalesced
                    pending = NONE
                    coalesced = 0
                    send(v)
                    if (n > 1) onCoalesced(n)
                }
            }
        }
        collect { v ->
            if (cooling == null) {
                send(v)
                startCooldown()
            } else {
                pending = v
                coalesced++
            }
        }
    }

    private val NONE = Any()
}

/** Detail pager session: the ordered result list the user tapped from (snapshot) + the start page. */
data class DetailSession<T>(val items: List<T>, val startIndex: Int)

object DetailPager {
    /** Snapshot of [results] in their on-screen order, starting at the tapped item (matched by [key]). */
    fun <T, K> open(results: List<T>, tapped: T, key: (T) -> K): DetailSession<T> {
        val snapshot = results.toList()
        val k = key(tapped)
        val idx = snapshot.indexOfFirst { key(it) == k }
        return if (idx >= 0) DetailSession(snapshot, idx) else DetailSession(listOf(tapped), 0)
    }
}
