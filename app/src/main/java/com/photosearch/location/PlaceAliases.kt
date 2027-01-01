package com.photosearch.location

import android.content.Context
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * v1.0.16: Modern Korean city name normalization (한성 -> 서울, 동경 -> 도쿄, etc.)
 * and district/metro aliases (해운대구/해운대, 강남구/강남, 신주쿠/도쿄, etc.).
 * Logs PLACE_ALIAS_APPLIED whenever a location value is changed.
 */
object PlaceAliases {
    const val TABLE_VERSION = 1
    private const val PREF = "place_alias_version"
    private val passLock = Mutex()

    /** Archaic / GeoNames Korean city names -> modern Korean city names. */
    val OLD_TO_MODERN_KO: Map<String, String> = mapOf(
        "한성" to "서울",
        "동경" to "도쿄",
        "북경" to "베이징",
        "상해" to "상하이",
        "천진" to "톈진",
        "심천" to "선전",
        "항주" to "항저우",
        "天安市" to "천안",
        "레닌그라드" to "상트페테르부르크",
        "싱가폴" to "싱가포르",
        "타이뻬이" to "타이베이",
        "멜번" to "멜버른",
        "상파올루" to "상파울루",
        "플로렌스" to "피렌체",
        "투린" to "토리노",
        "브리스틀" to "브리스톨",
        "아틀랜타" to "애틀랜타",
        "달라스" to "댈러스",
        "로스엔젤레스" to "로스앤젤레스",
        "샌디에고" to "샌디에이고",
        "샌프란" to "샌프란시스코",
        "새너제이" to "산호세",
        "라스베가스" to "라스베이거스",
        "라구스" to "라고스",
        "부산시" to "부산",
        "대전시" to "대전",
        "광주시" to "광주",
        "인천시" to "인천",
        "전주시" to "전주",
        "창원시" to "창원",
        "오사카 시" to "오사카",
        "교토 시" to "교토",
        "후쿠오카 시" to "후쿠오카",
        "삿포로 시" to "삿포로",
        "요코하마 시" to "요코하마",
        "나고야 시" to "나고야",
        "고베 시" to "고베",
        "히로시마 시" to "히로시마",
        "나하 시" to "나하",
        "우한 시" to "우한",
        "둥관 시" to "둥관",
        "충칭 시" to "충칭",
        "청두 시" to "청두",
        "워싱턴 DC" to "워싱턴"
    )

    /** Reverse query lookup: modern name -> legacy names stored in old rows. */
    private val modernToOldQuery: Map<String, List<String>> by lazy {
        val m = LinkedHashMap<String, MutableList<String>>()
        OLD_TO_MODERN_KO.forEach { (old, modern) ->
            m.getOrPut(modern.lowercase()) { mutableListOf() }.add(old)
        }
        m
    }

    /** City/sub-city names -> extra metro / Korean aliases. */
    private val cityExtraAliases: Map<String, List<String>> = mapOf(
        "shinjuku" to listOf("신주쿠", "도쿄", "Tokyo"),
        "shibuya" to listOf("시부야", "도쿄", "Tokyo"),
        "ōkubo" to listOf("오쿠보", "신주쿠", "도쿄", "Tokyo"),
        "ebisu" to listOf("에비스", "시부야", "도쿄", "Tokyo"),
        "minami-aoyama" to listOf("아오야마", "도쿄", "Tokyo"),
        "amagasaki" to listOf("오사카", "Osaka"),
        "izumisano" to listOf("간사이공항", "오사카", "Osaka"),
        "naha" to listOf("나하", "오키나와", "Okinawa"),
        "ara-dong" to listOf("제주", "제주시", "제주도", "Jeju"),
        "ido-dong" to listOf("제주", "제주시", "제주도", "Jeju"),
        "seogwipo" to listOf("서귀포", "서귀포시", "제주", "제주도", "Jeju"),
        "jeju city" to listOf("제주", "제주시", "제주도"),
        "seongnam-si" to listOf("성남", "분당", "판교"),
        "gimpo-si" to listOf("김포"),
        "gijang" to listOf("기장", "부산", "Busan")
    )

    data class DistrictBox(
        val minLat: Double, val maxLat: Double,
        val minLon: Double, val maxLon: Double,
        val aliases: List<String>
    )

    /** Major Korean & Japanese district/area bounding boxes for searchable district-level names. */
    private val districtBoxes = listOf(
        // Seoul districts
        DistrictBox(37.460, 37.535, 127.010, 127.115, listOf("강남구", "강남", "서울", "Seoul")),
        DistrictBox(37.450, 37.520, 126.970, 127.035, listOf("서초구", "서초", "서울", "Seoul")),
        DistrictBox(37.475, 37.540, 127.075, 127.160, listOf("송파구", "송파", "잠실", "서울", "Seoul")),
        DistrictBox(37.565, 37.630, 126.950, 127.020, listOf("종로구", "종로", "서울", "Seoul")),
        DistrictBox(37.550, 37.572, 126.960, 127.025, listOf("중구", "명동", "서울", "Seoul")),
        DistrictBox(37.535, 37.585, 126.870, 126.965, listOf("마포구", "마포", "홍대", "서울", "Seoul")),
        DistrictBox(37.515, 37.555, 126.950, 127.015, listOf("용산구", "용산", "이태원", "서울", "Seoul")),
        DistrictBox(37.500, 37.545, 126.885, 126.945, listOf("영등포구", "영등포", "여의도", "서울", "Seoul")),
        DistrictBox(37.535, 37.570, 127.015, 127.070, listOf("성동구", "성동", "성수", "서울", "Seoul")),
        // Pangyo / Bundang
        DistrictBox(37.340, 37.420, 127.080, 127.160, listOf("분당구", "분당", "판교", "성남")),
        // Incheon Airport
        DistrictBox(37.420, 37.510, 126.380, 126.580, listOf("인천공항", "영종도", "인천")),
        // Busan districts
        DistrictBox(35.140, 35.230, 129.115, 129.220, listOf("해운대구", "해운대", "부산", "Busan")),
        DistrictBox(35.135, 35.180, 129.095, 129.135, listOf("수영구", "광안리", "부산", "Busan")),
        DistrictBox(35.090, 35.125, 129.020, 129.055, listOf("남포동", "부산", "Busan")),
        // Jeju
        DistrictBox(33.380, 33.560, 126.150, 126.980, listOf("제주시", "제주", "제주도", "Jeju")),
        DistrictBox(33.180, 33.380, 126.150, 126.980, listOf("서귀포시", "서귀포", "제주", "제주도", "Jeju")),
        // Tokyo areas
        DistrictBox(35.675, 35.720, 139.675, 139.730, listOf("신주쿠", "도쿄", "Tokyo")),
        DistrictBox(35.645, 35.685, 139.675, 139.720, listOf("시부야", "도쿄", "Tokyo")),
        DistrictBox(35.660, 35.685, 139.755, 139.780, listOf("긴자", "도쿄", "Tokyo")),
        DistrictBox(35.705, 35.725, 139.785, 139.810, listOf("아사쿠사", "도쿄", "Tokyo")),
        // Osaka areas
        DistrictBox(34.650, 34.685, 135.485, 135.525, listOf("난바", "도톤보리", "오사카", "Osaka")),
        DistrictBox(34.690, 34.715, 135.485, 135.515, listOf("우메다", "오사카", "Osaka")),
        DistrictBox(34.655, 34.675, 135.420, 135.445, listOf("유니버설", "오사카", "Osaka")),
        // Fukuoka
        DistrictBox(33.575, 33.610, 130.385, 130.440, listOf("하카타", "텐진", "후쿠오카", "Fukuoka"))
    )

    /** Modernizes a single Korean city name (e.g. "한성" -> "서울", "동경" -> "도쿄"). */
    fun modernizeCityKo(cityEn: String, cityKo: String): String {
        val direct = OLD_TO_MODERN_KO[cityKo]
        if (direct != null) return direct
        if (cityKo.endsWith(" 시")) {
            val trimmed = cityKo.removeSuffix(" 시")
            if (trimmed.isNotEmpty()) return trimmed
        }
        return when (cityEn.lowercase()) {
            "seoul" -> "서울"
            "tokyo" -> "도쿄"
            "beijing" -> "베이징"
            "shanghai" -> "상하이"
            "busan" -> "부산"
            "osaka" -> "오사카"
            "kyoto" -> "교토"
            "fukuoka" -> "후쿠오카"
            "sapporo" -> "삿포로"
            "incheon" -> "인천"
            "daejeon" -> "대전"
            "gwangju" -> "광주"
            "daegu" -> "대구"
            "ulsan" -> "울산"
            else -> cityKo
        }
    }

    /** Returns district & metro aliases for a given city name and optional GPS coordinates. */
    fun extraAliasesFor(cityEn: String, lat: Double?, lon: Double?): List<String> {
        val out = LinkedHashSet<String>()
        cityExtraAliases[cityEn.lowercase()]?.let { out.addAll(it) }
        if (lat != null && lon != null) {
            for (box in districtBoxes) {
                if (lat in box.minLat..box.maxLat && lon in box.minLon..box.maxLon) {
                    out.addAll(box.aliases)
                }
            }
        }
        return out.toList()
    }

    /**
     * Normalizes a full locationTags string ("CityEn/CityKo, CountryEn/CountryKo; aliases..."):
     * - Replaces archaic Korean city names in the display portion (한성 -> 서울, 동경 -> 도쿄, etc.).
     * - Appends district-level and metro aliases after "; " without duplicating existing tokens.
     * - Logs PLACE_ALIAS_APPLIED when changed.
     */
    fun normalizeLocationTags(rawLocationTags: String, lat: Double?, lon: Double?, uriForLog: String? = null): String {
        if (rawLocationTags.isBlank()) return rawLocationTags
        val sep = CountryAliases.SEPARATOR
        val base = rawLocationTags.substringBefore(sep)
        val existingAliases = if (rawLocationTags.contains(sep)) rawLocationTags.substringAfter(sep) else ""

        // Parse "CityEn/CityKo, CountryEn/CountryKo"
        val cityPart = base.substringBefore(", ", base)
        val restPart = if (base.contains(", ")) ", " + base.substringAfter(", ") else ""
        val cityEn = cityPart.substringBefore("/").trim()
        val cityKo = cityPart.substringAfter("/", cityEn).trim()
        val modernKo = modernizeCityKo(cityEn, cityKo)
        val newBase = if (cityPart.contains("/")) "$cityEn/$modernKo$restPart" else base

        val extras = extraAliasesFor(cityEn, lat, lon)
        val combined = if (existingAliases.isBlank()) newBase else newBase + sep + existingAliases
        val have = combined.lowercase()
        val toAdd = extras.filter { w ->
            val l = w.lowercase()
            !Regex("(^|[\\s/,;])" + Regex.escape(l) + "($|[\\s/,;])").containsMatchIn(have)
        }
        val result = when {
            toAdd.isEmpty() -> combined
            existingAliases.isBlank() -> newBase + sep + toAdd.joinToString(" ")
            else -> combined + " " + toAdd.joinToString(" ")
        }
        if (result != rawLocationTags && uriForLog != null) {
            AppLogger.d("PlaceAliases", "PLACE_ALIAS_APPLIED: $uriForLog '$cityKo' -> '$modernKo', added=[${toAdd.joinToString(",")}]")
        }
        return result
    }

    /** Query-time expansion so modern names also find un-backfilled legacy rows (e.g. 서울 -> 한성). */
    fun expandQueryTerm(term: String): List<String> {
        val lower = term.lowercase()
        val out = LinkedHashSet<String>()
        out.add(term)
        OLD_TO_MODERN_KO[term]?.let { out.add(it) }
        modernToOldQuery[lower]?.let { out.addAll(it) }
        return out.toList()
    }

    /**
     * One-time DB backfill for already indexed photos (no image re-index needed; Room FTS triggers update search).
     */
    suspend fun applyToExisting(context: Context, db: PhotoDatabase = PhotoDatabase.getInstance(context), force: Boolean = false): Int = passLock.withLock {
        val prefs = context.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        val done = prefs.getInt(PREF, 0)
        if (!force && done >= TABLE_VERSION) return@withLock 0
        val dao = db.photoDao()
        val rows = dao.getLocationRows()
        var changed = 0
        for (r in rows) {
            val updated = normalizeLocationTags(r.locationTags, r.latitude, r.longitude)
            if (updated != r.locationTags) {
                dao.updateLocationTags(r.contentUri, updated)
                changed++
            }
        }
        prefs.edit().putInt(PREF, TABLE_VERSION).apply()
        // v1.0.20: keep the search-only searchText in sync with changed location tags.
        try { com.photosearch.utils.TextNormalizer.refreshSearchText(db, "place aliases") } catch (e: Exception) { AppLogger.w("TextNormalizer", "SEARCH_TEXT_REFRESH failed: ${e.message}") }
        AppLogger.i("PlaceAliases", "PLACE_ALIAS_APPLIED: updated $changed of ${rows.size} existing photos with modern city/district aliases (table v$TABLE_VERSION)")
        changed
    }
}
