package com.photosearch

import com.photosearch.ui.ViewerDelete
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])

class ViewerDeleteTest {
    private val k: (String) -> String = { it }

    @Test
    fun middleGoesToNext() {
        val r = ViewerDelete.afterDelete(listOf("a", "b", "c", "d"), 1, k)
        assertEquals(listOf("a", "c", "d"), r.items)
        assertEquals(1, r.index)            // c
    }

    @Test
    fun lastGoesToPrevious() {
        val r = ViewerDelete.afterDelete(listOf("a", "b", "c"), 2, k)
        assertEquals(listOf("a", "b"), r.items)
        assertEquals(1, r.index)            // b
    }

    @Test
    fun onlyPhotoCloses() {
        val r = ViewerDelete.afterDelete(listOf("a"), 0, k)
        assertTrue(r.closed)
    }

    @Test
    fun firstOfTwoGoesToNext() {
        val r = ViewerDelete.afterDelete(listOf("a", "b"), 0, k)
        assertEquals(listOf("b"), r.items)
        assertEquals(0, r.index)
    }
}
