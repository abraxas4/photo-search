package com.photosearch.location

import android.content.Context
import com.photosearch.utils.AppLogger
import org.json.JSONObject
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
    }
    
    private val landmarks: List<Landmark>
    private val spatialGrid: Map<Pair<Int, Int>, List<Landmark>>
    
    data class Landmark(
        val name: String,
        val nameKo: String,
        val lat: Double,
        val lon: Double,
        val countryCode: String,
        val type: String
    )
    
    init {
        // Try to load full POI dataset first, fall back to curated landmarks
        val (landmarkList, gridMap) = try {
            val poisJson = context.assets.open("pois_data.json").bufferedReader().use { it.readText() }
            val pois = JSONObject(poisJson)
            val poisArray = pois.getJSONArray("pois")
            
            val loadedPois = (0 until poisArray.length()).map { i ->
                val poi = poisArray.getJSONObject(i)
                Landmark(
                    name = poi.getString("name"),
                    nameKo = poi.optString("ko", poi.getString("name")),
                    lat = poi.getDouble("lat"),
                    lon = poi.getDouble("lon"),
                    countryCode = poi.getString("country"),
                    type = poi.getString("type")
                )
            }
            
            // Build spatial grid index for fast lookup
            val grid = loadedPois.groupBy { landmark ->
                val gridLat = (landmark.lat / GRID_SIZE).toInt()
                val gridLon = (landmark.lon / GRID_SIZE).toInt()
                Pair(gridLat, gridLon)
            }
            
            AppLogger.i("LandmarkFinder", "Loaded full POI dataset: ${loadedPois.size} landmarks, ${grid.size} grid cells")
            Pair(loadedPois, grid)
        } catch (e: Exception) {
            AppLogger.w("LandmarkFinder", "Failed to load POI dataset, using curated: ${e.message}")
            
            // Fall back to curated landmarks
            val jsonString = context.assets.open("landmarks.json").bufferedReader().use { it.readText() }
            val json = JSONObject(jsonString)
            
            val landmarksArray = json.getJSONArray("landmarks")
            val loadedLandmarks = (0 until landmarksArray.length()).map { i ->
                val landmark = landmarksArray.getJSONObject(i)
                Landmark(
                    name = landmark.getString("name"),
                    nameKo = landmark.getString("ko"),
                    lat = landmark.getDouble("lat"),
                    lon = landmark.getDouble("lon"),
                    countryCode = landmark.getString("country"),
                    type = "LANDMARK"
                )
            }
            
            val grid = loadedLandmarks.groupBy { landmark ->
                val gridLat = (landmark.lat / GRID_SIZE).toInt()
                val gridLon = (landmark.lon / GRID_SIZE).toInt()
                Pair(gridLat, gridLon)
            }
            
            AppLogger.i("LandmarkFinder", "Loaded curated landmarks: ${loadedLandmarks.size} landmarks")
            Pair(loadedLandmarks, grid)
        }
        
        landmarks = landmarkList
        spatialGrid = gridMap
    }
    
    /**
     * Find nearest landmarks within LANDMARK_DISTANCE_KM radius
     * Uses spatial grid index for efficient lookup
     * Returns list of landmarks (may be empty if none within radius)
     */
    fun findNearestLandmarks(latitude: Double, longitude: Double): List<Landmark> {
        if (landmarks.isEmpty()) {
            AppLogger.w("LandmarkFinder", "LANDMARK_NO_DATA: No landmark data loaded")
            return emptyList()
        }
        
        // Get the grid cell for the query point
        val gridLat = (latitude / GRID_SIZE).toInt()
        val gridLon = (longitude / GRID_SIZE).toInt()
        
        // Search in the query cell and 8 neighboring cells
        val cellsToSearch = listOf(
            Pair(gridLat, gridLon),
            Pair(gridLat - 1, gridLon - 1), Pair(gridLat - 1, gridLon), Pair(gridLat - 1, gridLon + 1),
            Pair(gridLat, gridLon - 1), Pair(gridLat, gridLon + 1),
            Pair(gridLat + 1, gridLon - 1), Pair(gridLat + 1, gridLon), Pair(gridLat + 1, gridLon + 1)
        )
        
        // Collect candidates from grid cells
        val candidates = cellsToSearch.flatMap { cell ->
            spatialGrid[cell] ?: emptyList()
        }
        
        // Find all landmarks within radius, sorted by distance
        val nearbyLandmarks = candidates
            .map { landmark ->
                val distance = haversineDistance(latitude, longitude, landmark.lat, landmark.lon)
                Pair(landmark, distance)
            }
            .filter { (_, distance) -> distance <= LANDMARK_DISTANCE_KM }
            .sortedBy { (_, distance) -> distance }
            .take(10) // Limit to top 10 nearest
            .map { (landmark, distance) -> 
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
