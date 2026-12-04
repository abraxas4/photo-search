package com.photosearch

import com.photosearch.ui.DetailPager
import com.photosearch.ui.ResultListDebounce
import com.photosearch.ui.ResultListDebounce.throttleLatest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DetailPagerAndDebounceTest {
    data class P(val uri: String)

    @Test
    fun pagerUsesResultOrderAndStartsAtTappedPhoto() {
        val results = listOf(P("c"), P("a"), P("e"), P("b"))   // search result order (not sorted)
        val s = DetailPager.open(results, P("e")) { it.uri }
        assertEquals(listOf("c", "a", "e", "b"), s.items.map { it.uri })
        assertEquals(2, s.startIndex)
        // next/previous swipe = neighbours in the result list
        assertEquals("b", s.items[s.startIndex + 1].uri)
        assertEquals("a", s.items[s.startIndex - 1].uri)
    }

    @Test
    fun pagerSnapshotDoesNotChangeWhenResultsUpdate() {
        val results = mutableListOf(P("x"), P("y"), P("z"))
        val s = DetailPager.open(results, P("y")) { it.uri }
        results.add(0, P("new"))
        assertEquals(listOf("x", "y", "z"), s.items.map { it.uri })
        assertEquals(1, s.startIndex)
    }

    @Test
    fun pagerWithPhotoNotInResultsShowsOnlyThatPhoto() {
        val s = DetailPager.open(listOf(P("a")), P("q")) { it.uri }
        assertEquals(listOf("q"), s.items.map { it.uri }); assertEquals(0, s.startIndex)
    }

    @Test
    fun resultUpdatesAreCoalescedButLatestAlwaysArrives() = runTest {
        val coalesced = mutableListOf<Int>()
        // first list at t=0, then an update every 90 ms (like one indexed photo after another) for 3 s
        val source = flow {
            emit(0)
            for (i in 1..30) { delay(90); emit(i) }
        }
        val out = source.throttleLatest(ResultListDebounce.RESULTS_DEBOUNCE_MS) { coalesced.add(it) }.toList()
        assertEquals(0, out.first())          // first list shows immediately
        assertEquals(30, out.last())          // nothing is lost: the latest list is delivered
        assertEquals(listOf(0, 22, 30), out)  // at most one list per 2 s
        assertEquals(listOf(22, 8), coalesced)
    }
}
