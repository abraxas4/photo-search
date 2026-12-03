package com.photosearch.location

import android.content.Context
import com.photosearch.utils.AppLogger
import android.util.JsonReader
import android.util.JsonToken
import com.photosearch.utils.MemStats
import kotlin.math.*

/**
 * GPS-based landmark finder with spatial grid index
 * Finds nearest landmarks within configured distance radius
 */
class LandmarkFinder(context: Context) {
    
    companion object {
        // LIMIT: Maximum distance to tag a landmark (in km)
        // User approved: 2.0 km (2026-12-03)
        // Logs LANDMARK_TOO_FAR when no landmarks within radius
        const val LANDMARK_DISTANCE_KM = 2.0
        
        // Spatial grid size in degrees (approx 1 degree = 111km)
        private const val GRID_SIZE = 1.0

        @Volatile private var shared: LandmarkFinder? = null

        /** One process-wide instance: the POI index is large, so it must never be loaded twice. */
        fun shared(context: Context): LandmarkFinder =
            shared ?: synchronized(this) {
                shared ?: LandmarkFinder(context.applicationContext).also { shared = it }
            }
    }
    
    // Compact storage (v1.0.7). The previous version read the whole 60 MB pois_data.json into a String,
    // built an org.json tree and then ~410k Landmark objects + grouped lists: ~600 MB of heap, which throws
    // OutOfMemoryError on a phone. Same data and same search results, now parsed as a stream into arrays.
    private var count = 0

    /** Number of landmarks loaded (for logs and tests). */
    val size: Int get() = count
    private var names: Array<String> = emptyArray()
    private var namesKo: Array<String> = emptyArray()
    private var lats = DoubleArray(0)
    private var lons = DoubleArray(0)
    private var countries: Array<String> = emptyArray()
    private var types: Array<String> = emptyArray()
    private val spatialGrid = HashMap<Long, IntList>()

    data class Landmark(
        val name: String,
        val nameKo: String,
        val lat: Double,
        val lon: Double,
        val countryCode: String,
        val type: String
    )

    private class IntList {
        var a = IntArray(4)
        var n = 0
        fun add(v: Int) {
            if (n == a.size) a = a.copyOf(n * 2)
            a[n++] = v
        }
    }

    private fun cellKey(gridLat: Int, gridLon: Int): Long = (gridLat.toLong() shl 32) xor (gridLon.toLong() and 0xffffffffL)

    private fun add(name: String, ko: String, lat: Double, lon: Double, country: String, type: String, intern: HashMap<String, String>) {
        if (count == names.size) {
            val cap = if (count == 0) 1024 else count * 2
            names = names.copyOf(cap) as Array<String>
            namesKo = namesKo.copyOf(cap) as Array<String>
            lats = lats.copyOf(cap)
            lons = lons.copyOf(cap)
            countries = countries.copyOf(cap) as Array<String>
            types = types.copyOf(cap) as Array<String>
        }
        names[count] = name
        namesKo[count] = if (ko == name) name else ko
        lats[count] = lat
        lons[count] = lon
        countries[count] = intern.getOrPut(country) { country }
        types[count] = intern.getOrPut(type) { type }
        val key = cellKey((lat / GRID_SIZE).toInt(), (lon / GRID_SIZE).toInt())
        spatialGrid.getOrPut(key) { IntList() }.add(count)
        count++
    }

    private fun reset() {
        count = 0
        names = emptyArray(); namesKo = emptyArray(); lats = DoubleArray(0); lons = DoubleArray(0)
        countries = emptyArray(); types = emptyArray()
        spatialGrid.clear()
    }

    /** Streams {"<arrayName>":[{name, ko, lat, lon, country, type}, ...]} without building a tree. */
    private fun parseStream(context: Context, asset: String, arrayName: String, fixedType: String?) {
        val intern = HashMap<String, String>()
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).use { br ->
            val r = JsonReader(br)
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != arrayName) { r.skipValue(); continue }
                r.beginArray()
                while (r.hasNext()) {
                    var name: String? = null
                    var ko: String? = null
                    var lat = 0.0
                    var lon = 0.0
                    var country: String? = null
                    var type: String? = null
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "name" -> name = r.nextString()
                            "ko" -> if (r.peek() == JsonToken.NULL) r.skipValue() else ko = r.nextString()
                            "lat" -> lat = r.nextDouble()
                            "lon" -> lon = r.nextDouble()
                            "country" -> country = r.nextString()
                            "type" -> type = r.nextString()
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    val n = name ?: throw IllegalStateException("POI without name")
                    add(n, ko ?: n, lat, lon, country ?: throw IllegalStateException("POI without country"),
                        fixedType ?: type ?: throw IllegalStateException("POI without type"), intern)
                }
                r.endArray()
            }
            r.endObject()
        }
    }

    init {
        // Try to load full POI dataset first, fall back to curated landmarks
        val t0 = System.currentTimeMillis()
        try {
            parseStream(context, "pois_data.json", "pois", null)
            AppLogger.i("LandmarkFinder", "Loaded full POI dataset: $count landmarks, ${spatialGrid.size} grid cells in ${System.currentTimeMillis() - t0} ms (${MemStats.describe()})")
        } catch (e: Throwable) {
            // Throwable on purpose: an OutOfMemoryError is an Error and used to escape silently, killing the whole re-scan.
            AppLogger.e("LandmarkFinder", "LANDMARK_DATA_FALLBACK: failed to load POI dataset (${e.javaClass.simpleName}: ${e.message}); using curated list (${MemStats.describe()})", e)
            reset()
            parseStream(context, "landmarks.json", "landmarks", "LANDMARK")
            AppLogger.i("LandmarkFinder", "Loaded curated landmarks: $count landmarks (${MemStats.describe()})")
        }
    }

    /**
     * Find nearest landmarks within LANDMARK_DISTANCE_KM radius
     * Uses spatial grid index for efficient lookup
     * Returns list of landmarks (may be empty if none within radius)
     */
    fun findNearestLandmarks(latitude: Double, longitude: Double): List<Landmark> {
        if (count == 0) {
            AppLogger.w("LandmarkFinder", "LANDMARK_NO_DATA: No landmark data loaded")
            return emptyList()
        }

        // Get the grid cell for the query point
        val gridLat = (latitude / GRID_SIZE).toInt()
        val gridLon = (longitude / GRID_SIZE).toInt()

        // Search in the query cell and 8 neighboring cells (same order as before, so ties resolve the same way)
        val cellsToSearch = listOf(
            Pair(gridLat, gridLon),
            Pair(gridLat - 1, gridLon - 1), Pair(gridLat - 1, gridLon), Pair(gridLat - 1, gridLon + 1),
            Pair(gridLat, gridLon - 1), Pair(gridLat, gridLon + 1),
            Pair(gridLat + 1, gridLon - 1), Pair(gridLat + 1, gridLon), Pair(gridLat + 1, gridLon + 1)
        )

        val hits = ArrayList<Pair<Int, Double>>()
        for ((cl, co) in cellsToSearch) {
            val list = spatialGrid[cellKey(cl, co)] ?: continue
            for (k in 0 until list.n) {
                val idx = list.a[k]
                val distance = haversineDistance(latitude, longitude, lats[idx], lons[idx])
                if (distance <= LANDMARK_DISTANCE_KM) hits.add(Pair(idx, distance))
            }
        }

        // All landmarks within radius, sorted by distance (stable), top 10 nearest (existing behaviour)
        val nearbyLandmarks = hits
            .sortedBy { (_, distance) -> distance }
            .take(10)
            .map { (idx, distance) ->
                val landmark = Landmark(names[idx], namesKo[idx], lats[idx], lons[idx], countries[idx], types[idx])
                AppLogger.d("LandmarkFinder", "LANDMARK_FOUND: ${landmark.name} (${landmark.type}) at ${String.format("%.2f", distance)}km from lat=$latitude, lon=$longitude")
                landmark
            }

        if (nearbyLandmarks.isEmpty()) {
            AppLogger.d("LandmarkFinder", "LANDMARK_TOO_FAR: No landmarks within ${LANDMARK_DISTANCE_KM}km of lat=$latitude, lon=$longitude")
        }
        
        return nearbyLandmarks
    }
    
    /**
     * Calculate Haversine distance between two points in kilometers
     */
    private fun haversineDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6371.0 // Earth radius in km
        
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        
        val a = sin(dLat / 2).pow(2) + 
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * 
                sin(dLon / 2).pow(2)
        
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        
        return earthRadius * c
    }
}
