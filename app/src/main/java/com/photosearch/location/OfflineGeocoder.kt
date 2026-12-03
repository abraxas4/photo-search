package com.photosearch.location

import android.content.Context
import com.photosearch.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

data class GeoLocation(
    val cityEn: String,
    val cityKo: String,
    val countryEn: String,
    val countryKo: String,
    val countryCode: String
)

class OfflineGeocoder(context: Context) {

    companion object {
        @Volatile private var shared: OfflineGeocoder? = null

        /** One process-wide instance so the city dataset is parsed once, not once per worker run. */
        fun shared(context: Context): OfflineGeocoder =
            shared ?: synchronized(this) {
                shared ?: OfflineGeocoder(context.applicationContext).also { shared = it }
            }
    }
    
    private val cities: List<City>
    private val countries: Map<String, Country>
    
    data class City(
        val name: String,
        val nameKo: String,
        val lat: Double,
        val lon: Double,
        val countryCode: String,
        val population: Int
    )
    
    data class Country(
        val code: String,
        val nameEn: String,
        val nameKo: String
    )
    
    init {
        // Try to load full GeoNames data first, fall back to curated dataset
        val (citiesList, countriesMap) = try {
            val fullJson = context.assets.open("geocoding_data_full.json").bufferedReader().use { it.readText() }
            val full = JSONObject(fullJson)
            val citiesArray = full.getJSONArray("cities")
            val loadedCities = (0 until citiesArray.length()).map { i ->
                val city = citiesArray.getJSONObject(i)
                City(
                    name = city.getString("name"),
                    nameKo = city.optString("ko", city.getString("name")), // Use English if no Korean
                    lat = city.getDouble("lat"),
                    lon = city.getDouble("lon"),
                    countryCode = city.getString("country"),
                    population = 15000 // GeoNames cities15000 baseline
                )
            }
            
            // Load countries from curated set (has Korean names)
            val curatedJson = context.assets.open("geocoding_data.json").bufferedReader().use { it.readText() }
            val curated = JSONObject(curatedJson)
            val countriesArray = curated.getJSONArray("countries")
            val loadedCountries = (0 until countriesArray.length()).map { i ->
                val country = countriesArray.getJSONObject(i)
                val code = country.getString("code")
                code to Country(
                    code = code,
                    nameEn = country.getString("en"),
                    nameKo = country.getString("ko")
                )
            }.toMap()
            
            AppLogger.i("OfflineGeocoder", "Loaded full GeoNames dataset: ${loadedCities.size} cities, ${loadedCountries.size} countries")
            Pair(loadedCities, loadedCountries)
        } catch (e: Exception) {
            AppLogger.w("OfflineGeocoder", "Failed to load full dataset, using curated: ${e.message}")
            // Fall back to curated dataset
            val jsonString = context.assets.open("geocoding_data.json").bufferedReader().use { it.readText() }
            val json = JSONObject(jsonString)
            
            val countriesArray = json.getJSONArray("countries")
            val loadedCountries = (0 until countriesArray.length()).map { i ->
                val country = countriesArray.getJSONObject(i)
                val code = country.getString("code")
                code to Country(
                    code = code,
                    nameEn = country.getString("en"),
                    nameKo = country.getString("ko")
                )
            }.toMap()
            
            val citiesArray = json.getJSONArray("cities")
            val loadedCities = (0 until citiesArray.length()).map { i ->
                val city = citiesArray.getJSONObject(i)
                City(
                    name = city.getString("name"),
                    nameKo = city.getString("ko"),
                    lat = city.getDouble("lat"),
                    lon = city.getDouble("lon"),
                    countryCode = city.getString("country"),
                    population = 15000
                )
            }
            
            AppLogger.i("OfflineGeocoder", "Loaded curated dataset: ${loadedCities.size} cities, ${loadedCountries.size} countries")
            Pair(loadedCities, loadedCountries)
        }
        
        cities = citiesList
        countries = countriesMap
    }
    
    fun reverseGeocode(latitude: Double, longitude: Double): GeoLocation? {
        if (cities.isEmpty()) {
            AppLogger.w("OfflineGeocoder", "GEOCODE_NO_DATA: No city data loaded")
            return null
        }
        
        // Find nearest city using Haversine distance
        val nearestCity = cities.minByOrNull { city ->
            haversineDistance(latitude, longitude, city.lat, city.lon)
        }
        
        if (nearestCity == null) {
            AppLogger.w("OfflineGeocoder", "GEOCODE_NO_MATCH: Could not find nearest city for lat=$latitude, lon=$longitude")
            return null
        }
        
        val distance = haversineDistance(latitude, longitude, nearestCity.lat, nearestCity.lon)
        
        val country = countries[nearestCity.countryCode]
        if (country == null) {
            AppLogger.w("OfflineGeocoder", "GEOCODE_NO_COUNTRY: Country ${nearestCity.countryCode} not found for city ${nearestCity.name}")
            return null
        }
        
        AppLogger.d("OfflineGeocoder", "GEOCODED: lat=$latitude, lon=$longitude -> ${nearestCity.name}, ${country.nameEn} (${distance.toInt()}km)")
        
        return GeoLocation(
            cityEn = nearestCity.name,
            cityKo = nearestCity.nameKo,
            countryEn = country.nameEn,
            countryKo = country.nameKo,
            countryCode = country.code
        )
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
