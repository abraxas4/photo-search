package com.photosearch.utils

import android.content.Context
import com.photosearch.data.PhotoDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Normalizer

/**
 * v1.0.16, updated v1.0.17, v1.0.19, v1.0.20: Unicode NFC and punctuation normalization for both indexed text and
 * search queries, plus one-time DB backfill for existing photos (no ML re-run; Room FTS triggers refresh photos_fts).
 *
 * v1.0.20: the stored/display columns keep the ORIGINAL text. The Latin<->Hangul split form is written only to the
 * search-only column photos.searchText (together with the original attached token). Digit<->Hangul and digit<->Latin
 * boundaries are never split (v1.0.19 split "3월" into "3" + "월" and broke date search).
 */
object TextNormalizer {

    /**
     * v3 (v1.0.20): stored columns keep the original text (display); only Latin<->Hangul boundaries are split, and only
     * into the search-only column photos.searchText (which also keeps the original attached token, e.g. "LG전자 LG 전자").
     * Spaces that v1.0.19 inserted between a digit and Hangul are removed again (TEXT_DIGIT_HANGUL_REJOINED).
     * dateTags also get "<year>년" (DATE_YEAR_KO_BACKFILL).
     */
    const val BACKFILL_VERSION = 3
    private const val PREF = "text_norm_backfill_version"
    private val passLock = Mutex()

    private val punctuationMap = mapOf(
        '\u3000' to ' ',
        '\u00A0' to ' ',
        '\u2018' to '\'',
        '\u2019' to '\'',
        '\u201C' to '"',
        '\u201D' to '"',
        '\u2013' to '-',
        '\u2014' to '-',
        '\u2010' to '-',
        '\u2011' to '-',
        '\uFF0C' to ',',
        '\uFF0E' to '.',
        '\uFF1A' to ':',
        '\uFF1B' to ';',
        '\uFF01' to '!',
        '\uFF1F' to '?',
        '\uFF08' to '(',
        '\uFF09' to ')',
        '\uFF3B' to '[',
        '\uFF3D' to ']',
        '\u3010' to '[',
        '\u3011' to ']',
        '\uFF0F' to '/'
    )

    private val horizontalSpaces = Regex("[ \\t]+")
    private val anyWhitespace = Regex("\\s+")

    private fun charClass(ch: Char): Int = when {
        ch in '0'..'9' -> 1
        ch in 'a'..'z' || ch in 'A'..'Z' -> 2
        ch in '\uAC00'..'\uD7A3' || ch in '\u3131'..'\u318E' -> 3
        else -> 0
    }

    /**
     * v1.0.20: inserts a space ONLY at Latin<->Hangul boundaries (LG전자 -> LG 전자, iPhone으로 -> iPhone 으로).
     * Digit<->Hangul (3월, 2024년) and digit<->Latin (A4, iPhone12) stay attached. Idempotent.
     */
    fun splitScriptBoundaries(text: String): String {
        if (text.length < 2) return text
        val sb = StringBuilder(text.length + 8)
        var prevClass = 0
        for (ch in text) {
            val c = charClass(ch)
            if ((prevClass == 2 && c == 3) || (prevClass == 3 && c == 2)) sb.append(' ')
            sb.append(ch)
            prevClass = c
        }
        return sb.toString()
    }

    private val digitSpaceHangul = Regex("(\\d) +(?=[\\uAC00-\\uD7A3\\u3131-\\u318E])")

    /**
     * v1.0.20: removes spaces between digits and Hangul ("3 월" -> "3월", "2024 년" -> "2024년").
     * Used to undo the v1.0.19 digit split in stored rows and to treat a typed "3 월" like "3월".
     */
    fun joinDigitHangul(text: String): String {
        if (text.isEmpty()) return text
        // Only digit + space + Hangul: a Hangul + space + digit gap can be a real space ("전자 3층"),
        // while v1.0.19's inserted gaps in dates/units are digit followed by Hangul ("3 월", "2024 년", "3 층").
        return digitSpaceHangul.replace(text, "$1")
    }

    /** Normalizes stored/display text (NFC + punctuation cleanup, preserves newlines). v1.0.20: NO script split. */
    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            sb.append(punctuationMap[ch] ?: ch)
        }
        return horizontalSpaces.replace(sb.toString(), " ").trim()
    }

    /** Normalizes a search query (NFC + punctuation cleanup + single spaces; "3 월" -> "3월"). */
    fun normalizeQuery(query: String): String {
        if (query.isBlank()) return ""
        return joinDigitHangul(anyWhitespace.replace(normalize(query), " ").trim())
    }

    private val yearToken = Regex("(?<![0-9])((?:19|20)\\d{2})(?![0-9년])")

    /** v1.0.20: adds "<year>년" for every 4-digit year (1900-2099) in [dateTags] not already followed by 년. */
    fun withKoreanYear(dateTags: String): String {
        if (dateTags.isBlank()) return dateTags
        val add = LinkedHashSet<String>()
        for (m in yearToken.findAll(dateTags)) {
            val y = m.groupValues[1] + "년"
            if (!dateTags.contains(y)) add.add(y)
        }
        return if (add.isEmpty()) dateTags else dateTags + ", " + add.joinToString(", ")
    }

    /**
     * v1.0.20: search-only text for photos.searchText. For every column: the stored text plus, when a Latin<->Hangul
     * boundary exists, the split form, so both the attached token ("LG전자", "Tom아빠") and its parts ("LG", "전자") are indexed.
     */
    fun buildSearchText(ocrText: String, locationTags: String, landmarkTags: String, personNames: String, dateTags: String): String {
        val parts = ArrayList<String>()
        for (col in listOf(ocrText, locationTags, landmarkTags, personNames, dateTags)) {
            if (col.isBlank()) continue
            parts.add(col)
            val split = splitScriptBoundaries(col)
            if (split != col) parts.add(split)
        }
        return parts.joinToString(" ")
    }

    /**
     * One-time DB backfill for already indexed photos (no ML re-run; Room FTS4 triggers update photos_fts).
     * v3: rejoin digit-Hangul spaces in stored columns, add "<year>년" to dateTags, rebuild searchText.
     */
    suspend fun applyToExisting(
        context: Context,
        db: PhotoDatabase = PhotoDatabase.getInstance(context),
        force: Boolean = false
    ): Int = passLock.withLock {
        val prefs = context.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        val done = prefs.getInt(PREF, 0)
        if (!force && done >= BACKFILL_VERSION) return@withLock 0
        val dao = db.photoDao()
        val rows = dao.getTextNormRows()
        var changed = 0
        var rejoined = 0
        var yearAdded = 0
        var boundarySplit = 0
        for (r in rows) {
            val bOcr = normalize(r.ocrText); val bLoc = normalize(r.locationTags); val bLm = normalize(r.landmarkTags)
            val bPerson = normalize(r.personNames); val bDate = normalize(r.dateTags)
            val nOcr = joinDigitHangul(bOcr)
            val nLoc = joinDigitHangul(bLoc)
            val nLm = joinDigitHangul(bLm)
            val nPerson = joinDigitHangul(bPerson)
            val nDate0 = joinDigitHangul(bDate)
            val nDate = withKoreanYear(nDate0)
            if (nOcr != bOcr || nLoc != bLoc || nLm != bLm || nPerson != bPerson || nDate0 != bDate) rejoined++
            if (nDate != nDate0) yearAdded++
            val st = buildSearchText(nOcr, nLoc, nLm, nPerson, nDate)
            val joinedAll = "$nOcr $nLoc $nLm $nPerson"
            if (splitScriptBoundaries(joinedAll) != joinedAll) boundarySplit++
            if (nOcr != r.ocrText || nLoc != r.locationTags || nLm != r.landmarkTags || nPerson != r.personNames || nDate != r.dateTags || st != r.searchText) {
                dao.updateNormalizedText(r.contentUri, nOcr, nLoc, nLm, nPerson, nDate, st)
                changed++
            }
        }
        AppLogger.i("TextNormalizer", "TEXT_DIGIT_HANGUL_REJOINED: $rejoined of ${rows.size} existing photos had v1.0.19 digit-Hangul spaces removed from stored text (v$BACKFILL_VERSION)")
        AppLogger.i("TextNormalizer", "DATE_YEAR_KO_BACKFILL: $yearAdded of ${rows.size} existing photos got '<year>년' added to dateTags (v$BACKFILL_VERSION, no ML re-run)")
        AppLogger.i("TextNormalizer", "TEXT_SCRIPT_BOUNDARY_BACKFILL: $boundarySplit of ${rows.size} existing photos have Latin/Hangul boundaries; split form written to search-only searchText, original kept for display (v$BACKFILL_VERSION)")
        prefs.edit().putInt(PREF, BACKFILL_VERSION).apply()
        AppLogger.i("TextNormalizer", "TEXT_NORM_BACKFILL: updated $changed of ${rows.size} existing photos (v$BACKFILL_VERSION)")
        changed
    }

    /** Recomputes photos.searchText where it is out of date (after alias passes). Returns number of rows updated. */
    suspend fun refreshSearchText(db: PhotoDatabase, reason: String): Int {
        val dao = db.photoDao()
        var n = 0
        for (r in dao.getTextNormRows()) {
            val st = buildSearchText(r.ocrText, r.locationTags, r.landmarkTags, r.personNames, r.dateTags)
            if (st != r.searchText) { dao.updateSearchText(r.contentUri, st); n++ }
        }
        if (n > 0) AppLogger.i("TextNormalizer", "SEARCH_TEXT_REFRESHED: $n photos ($reason)")
        return n
    }
}
