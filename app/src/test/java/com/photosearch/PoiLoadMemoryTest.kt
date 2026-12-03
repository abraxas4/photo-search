package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.location.LandmarkFinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.*

/**
 * The full 60 MB POI dataset must load inside a phone-sized Java heap (unit tests run with -Xmx384m by default).
 * v1.0.6 threw OutOfMemoryError here (reproduced: "THROWN java.lang.OutOfMemoryError: Java heap space").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PoiLoadMemoryTest {

    @Test
    fun loadFullPoiDatasetInPhoneSizedHeap() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val rt = Runtime.getRuntime()
        System.gc()
        val before = (rt.totalMemory() - rt.freeMemory()) shr 20
        val t0 = System.currentTimeMillis()
        val f = LandmarkFinder(ctx)
        val hits = f.findNearestLandmarks(37.5796, 126.9770) // Gyeongbokgung
        System.gc()
        val after = (rt.totalMemory() - rt.freeMemory()) shr 20
        println("POI_LOAD maxHeapMB=${rt.maxMemory() shr 20} usedBeforeMB=$before usedAfterMB=$after ms=${System.currentTimeMillis() - t0} size=${f.size} first=${hits.firstOrNull()?.name}")
        assertTrue("full dataset expected, not the curated fallback", f.size > 400_000)
        assertTrue(hits.isNotEmpty())
        assertTrue("retained heap should stay far below the old ~600 MB", after - before < 200)
    }

    /** Needs a big heap because it also builds the old org.json tree. Run with TEST_MAX_HEAP=2048m. */
    @Test
    fun resultsIdenticalToOldOrgJsonImplementation() {
        assumeTrue(Runtime.getRuntime().maxMemory() > 1500L * 1024 * 1024)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val arr = JSONObject(ctx.assets.open("pois_data.json").bufferedReader().use { it.readText() }).getJSONArray("pois")
        data class P(val name: String, val ko: String, val lat: Double, val lon: Double, val cc: String, val type: String)
        val pois = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            P(o.getString("name"), o.optString("ko", o.getString("name")), o.getDouble("lat"), o.getDouble("lon"), o.getString("country"), o.getString("type"))
        }
        val grid = pois.groupBy { Pair((it.lat / 1.0).toInt(), (it.lon / 1.0).toInt()) }
        fun hav(a: Double, b: Double, c: Double, d: Double): Double {
            val dLat = Math.toRadians(c - a); val dLon = Math.toRadians(d - b)
            val x = sin(dLat / 2).pow(2) + cos(Math.toRadians(a)) * cos(Math.toRadians(c)) * sin(dLon / 2).pow(2)
            return 6371.0 * 2 * atan2(sqrt(x), sqrt(1 - x))
        }
        fun old(lat: Double, lon: Double): List<String> {
            val gl = (lat / 1.0).toInt(); val go = (lon / 1.0).toInt()
            val cells = listOf(Pair(gl, go), Pair(gl - 1, go - 1), Pair(gl - 1, go), Pair(gl - 1, go + 1), Pair(gl, go - 1), Pair(gl, go + 1), Pair(gl + 1, go - 1), Pair(gl + 1, go), Pair(gl + 1, go + 1))
            return cells.flatMap { grid[it] ?: emptyList() }
                .map { Pair(it, hav(lat, lon, it.lat, it.lon)) }
                .filter { it.second <= 2.0 }.sortedBy { it.second }.take(10)
                .map { "${it.first.name}|${it.first.ko}|${it.first.cc}|${it.first.type}" }
        }
        val f = LandmarkFinder(ctx)
        assertEquals(pois.size, f.size)
        val rnd = java.util.Random(7)
        var nonEmpty = 0
        repeat(600) {
            val p = pois[rnd.nextInt(pois.size)]
            val lat = p.lat + (rnd.nextDouble() - 0.5) * 0.01
            val lon = p.lon + (rnd.nextDouble() - 0.5) * 0.01
            val expected = old(lat, lon)
            val actual = f.findNearestLandmarks(lat, lon).map { "${it.name}|${it.nameKo}|${it.countryCode}|${it.type}" }
            if (expected.isNotEmpty()) nonEmpty++
            assertEquals("at $lat,$lon", expected, actual)
        }
        println("EQUIVALENCE_OK queries=600 nonEmpty=$nonEmpty")
    }
}
