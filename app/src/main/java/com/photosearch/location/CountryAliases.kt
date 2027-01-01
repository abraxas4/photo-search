package com.photosearch.location

import android.content.Context
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * v1.0.11: extra searchable names for a photo's country, from the bundled offline table
 * assets/country_aliases.json (ISO 3166 alpha-2/alpha-3 codes, common English names, Korean names; built by
 * tools/country_aliases/build.py). For the UK the constituent country (England/Scotland/Wales/Northern Ireland)
 * comes from the nearest UK city in GeoNames cities15000.
 *
 * The aliases are appended to locationTags after "; " ("London/런던, United Kingdom/영국; UK GB GBR Britain ..."),
 * so FTS finds "uk"; the detail screen shows only the part before "; ".
 */
object CountryAliases {
    /** Bump when the table changes: existing photos get their aliases rewritten once (no re-index). */
    const val TABLE_VERSION = 1
    const val SEPARATOR = "; "
    private const val PREF = "country_alias_version"

    class Table(
        val aliases: Map<String, Pair<String, List<String>>>,   // code -> (alpha3, names en+ko)
        val byName: Map<String, String>,                       // lowercase en/ko name -> code
        val regions: Map<String, List<String>>,
        val gbCities: List<Triple<Double, Double, String>>
    )

    @Volatile private var table: Table? = null
    private val passLock = Mutex()

    fun table(context: Context): Table = table ?: synchronized(this) {
        table ?: load(context).also { table = it }
    }

    private fun load(context: Context): Table {
        val j = JSONObject(context.assets.open("country_aliases.json").bufferedReader().use { it.readText() })
        val cs = j.getJSONObject("countries")
        val aliases = HashMap<String, Pair<String, List<String>>>()
        val byName = HashMap<String, String>()
        for (code in cs.keys()) {
            val o = cs.getJSONObject(code)
            val names = ArrayList<String>()
            for (k in listOf("en", "ko")) { val a = o.getJSONArray(k); for (i in 0 until a.length()) names.add(a.getString(i)) }
            aliases[code] = o.getString("a3") to names
            names.forEach { byName.putIfAbsent(it.lowercase(), code) }
        }
        // The geocoder's own country names (geocoding_data.json; some English ones are just the code, e.g. "AD")
        val geo = JSONObject(context.assets.open("geocoding_data.json").bufferedReader().use { it.readText() }).getJSONArray("countries")
        for (i in 0 until geo.length()) {
            val c = geo.getJSONObject(i)
            byName[c.getString("en").lowercase()] = c.getString("code")
            byName.putIfAbsent(c.getString("ko").lowercase(), c.getString("code"))
        }
        val rj = j.getJSONObject("gb_regions")
        val regions = rj.keys().asSequence().associateWith { k -> rj.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) } } }
        val g = j.getJSONArray("gb_cities")
        val gb = (0 until g.length()).map { val r = g.getJSONArray(it); Triple(r.getDouble(0), r.getDouble(1), r.getString(2)) }
        AppLogger.i("CountryAliases", "COUNTRY_ALIAS_TABLE: ${aliases.size} countries, ${gb.size} UK cities for England/Scotland/Wales/Northern Ireland (offline, version $TABLE_VERSION)")
        return Table(aliases, byName, regions, gb)
    }

    /** Alias words for a country code (+ UK region from lat/lon), without names already in [existing]. */
    fun aliasesFor(t: Table, code: String, lat: Double?, lon: Double?, existing: String = ""): String {
        val (a3, names) = t.aliases[code] ?: return ""
        val words = ArrayList<String>()
        words.add(code); words.add(a3); words.addAll(names)
        if (code == "GB" && lat != null && lon != null && t.gbCities.isNotEmpty()) {
            val near = t.gbCities.minBy { (la, lo) -> val dx = (lo - lon) * Math.cos(Math.toRadians(lat)); dx * dx + (la - lat) * (la - lat) }
            t.regions[near.third]?.let { words.addAll(it) }
        }
        val have = existing.lowercase()
        val seen = HashSet<String>()
        return words.filter { w -> val l = w.lowercase(); seen.add(l) && !Regex("(^|[\\s/,;])" + Regex.escape(l) + "($|[\\s/,;])").containsMatchIn(have) }
            .joinToString(" ")
    }

    fun withAliases(t: Table, base: String, code: String?, lat: Double?, lon: Double?): String {
        if (base.isBlank() || code == null) return base
        val a = aliasesFor(t, code, lat, lon, base)
        return if (a.isEmpty()) base else base + SEPARATOR + a
    }

    fun withAliases(context: Context, base: String, code: String?, lat: Double?, lon: Double?): String =
        withAliases(table(context), base, code, lat, lon)

    /** Part shown to the user. */
    fun display(locationTags: String) = locationTags.substringBefore(SEPARATOR)

    /** Country code from a stored "City/도시, Country/국가" string, or null. */
    fun codeFromTags(t: Table, locationTags: String): String? {
        val country = display(locationTags).substringAfterLast(", ", "").trim()
        if (country.isEmpty()) return null
        val en = country.substringBefore("/").trim().lowercase()
        val ko = country.substringAfter("/", "").trim().lowercase()
        return t.byName[en] ?: t.byName[ko]
    }

    /**
     * Rewrites aliases of already indexed photos from their stored country (and stored lat/lon for the UK region),
     * once per [TABLE_VERSION]. No re-index: only the locationTags column changes; Room's FTS triggers update search.
     * Resumable: rows already correct are skipped, the version is saved only when the pass finishes.
     */
    suspend fun applyToExisting(context: Context, db: PhotoDatabase = PhotoDatabase.getInstance(context), force: Boolean = false): Int = passLock.withLock {
        val prefs = context.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        val done = prefs.getInt(PREF, 0)
        if (!force && done >= TABLE_VERSION) return@withLock 0
        val t = table(context)
        val dao = db.photoDao()
        val rows = dao.getLocationRows()
        val perCountry = java.util.TreeMap<String, Int>()
        var unknown = 0; var changed = 0
        val unknownSamples = LinkedHashSet<String>()
        for (r in rows) {
            val base = display(r.locationTags)
            val code = codeFromTags(t, base)
            if (code == null) { unknown++; if (unknownSamples.size < 5) unknownSamples.add(base); continue }
            val updated = withAliases(t, base, code, r.latitude, r.longitude)
            if (updated != r.locationTags) {
                dao.updateLocationTags(r.contentUri, updated)
                changed++
                perCountry[code] = (perCountry[code] ?: 0) + 1
                AppLogger.d("CountryAliases", "COUNTRY_ALIAS_PHOTO: ${r.contentUri} $code -> '${updated.substringAfter(SEPARATOR)}'")
            }
        }
        prefs.edit().putInt(PREF, TABLE_VERSION).apply()
        // v1.0.20: keep the search-only searchText in sync with changed location tags.
        try { com.photosearch.utils.TextNormalizer.refreshSearchText(db, "country aliases") } catch (e: Exception) { AppLogger.w("TextNormalizer", "SEARCH_TEXT_REFRESH failed: ${e.message}") }
        AppLogger.i("CountryAliases", "COUNTRY_ALIAS_APPLIED: $changed of ${rows.size} photos with a place updated (table v$TABLE_VERSION, no re-index): " +
            perCountry.entries.joinToString(", ") { (c, n) -> "$c=$n (${t.aliases[c]?.first})" })
        if (unknown > 0) AppLogger.w("CountryAliases", "COUNTRY_ALIAS_UNKNOWN: $unknown photos whose country name is not in the table, left unchanged, e.g. ${unknownSamples.joinToString(" | ")}")
        changed
    }
}
