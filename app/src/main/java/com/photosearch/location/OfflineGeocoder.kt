package com.photosearch.location

import android.content.Context
import com.photosearch.utils.AppLogger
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
        val (citiesList, countriesMap) = try {
            // Load curated dataset first for countries and modern Korean city name overrides (v1.0.16)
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

            val curatedCityKo = HashMap<Pair<String, String>, String>()
            val curatedCities = curated.optJSONArray("cities")
            if (curatedCities != null) {
                for (i in 0 until curatedCities.length()) {
                    val c = curatedCities.getJSONObject(i)
                    val en = c.getString("name").lowercase()
                    val cc = c.getString("country")
                    val ko = c.optString("ko", "")
                    if (ko.isNotEmpty()) curatedCityKo[en to cc] = ko
                }
            }

            val fullJson = context.assets.open("geocoding_data_full.json").bufferedReader().use { it.readText() }
            val full = JSONObject(fullJson)
            val citiesArray = full.getJSONArray("cities")
            val loadedCities = (0 until citiesArray.length()).map { i ->
                val city = citiesArray.getJSONObject(i)
                val nameEn = city.getString("name")
                val cc = city.getString("country")
                val rawKo = curatedCityKo[nameEn.lowercase() to cc] ?: city.optString("ko", nameEn)
                val modernKo = PlaceAliases.modernizeCityKo(nameEn, rawKo)
                City(
                    name = nameEn,
                    nameKo = modernKo,
                    lat = city.getDouble("lat"),
                    lon = city.getDouble("lon"),
                    countryCode = cc,
                    population = 15000
                )
            }

            AppLogger.i("OfflineGeocoder", "Loaded full GeoNames dataset: ${loadedCities.size} cities, ${loadedCountries.size} countries (with ${curatedCityKo.size} curated modern Korean overrides)")
            Pair(loadedCities, loadedCountries)
        } catch (e: Exception) {
            AppLogger.w("OfflineGeocoder", "Failed to load full dataset, using curated: ${e.message}")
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
                val nameEn = city.getString("name")
                City(
                    name = nameEn,
                    nameKo = PlaceAliases.modernizeCityKo(nameEn, city.getString("ko")),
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

        AppLogger.d("OfflineGeocoder", "GEOCODED: lat=$latitude, lon=$longitude -> ${nearestCity.name}/${nearestCity.nameKo}, ${country.nameEn} (${distance.toInt()}km)")
        return GeoLocation(
            cityEn = nearestCity.name,
            cityKo = nearestCity.nameKo,
            countryEn = country.nameEn,
            countryKo = country.nameKo,
            countryCode = country.code
        )
    }

    private fun haversineDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadius = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).pow(2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return earthRadius * c
    }
}
