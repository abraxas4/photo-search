package com.photosearch.utils

import android.content.Context
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.TextNormRow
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
    const val BACKFILL_VERSION = 5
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
     * Removes spaces between digits and Hangul ("3 월" -> "3월", "2024 제주" -> "2024제주").
     * v1.0.21: used ONLY to build the derived, search-only photos.searchText. Never applied to stored/display
     * columns (v1.0.20 applied it to stored OCR text and destroyed original spacing such as "02-123-4567 홍길동").
     */
    fun joinDigitHangul(text: String): String {
        if (text.isEmpty()) return text
        return digitSpaceHangul.replace(text, "$1")
    }

    private val digitHangulAttached = Regex("(\\d)(?=[\\uAC00-\\uD7A3\\u3131-\\u318E])")

    /** v1.0.21: derived form with a space inserted between an attached digit and Hangul ("2024제주" -> "2024 제주"). Search-only. */
    fun splitDigitHangul(text: String): String {
        if (text.length < 2) return text
        return digitHangulAttached.replace(text, "$1 ")
    }

    /** v1.0.21: query-side join only for a standalone date unit: "3 월" -> "3월", "2024 년" -> "2024년"; "2024 제주" stays spaced. */
    private val queryDateUnitJoin = Regex("(\\d+) +(년|월|일)(?=\\s|$)")

    fun joinDateUnitsInQuery(text: String): String {
        if (text.isEmpty()) return text
        val joined = queryDateUnitJoin.replace(text, "$1$2")
        if (joined != text) AppLogger.d("TextNormalizer", "SEARCH_QUERY_DATE_UNIT_JOINED: '$text' -> '$joined' (only standalone 년/월/일 after a number)")
        return joined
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

    /**
     * Normalizes a search query (NFC + punctuation cleanup + single spaces).
     * v1.0.21: "3 월" -> "3월" only when 년/월/일 stands alone; "2024 제주" stays two words (v1.0.20 glued it to "2024제주" -> 0 results).
     */
    fun normalizeQuery(query: String): String {
        if (query.isBlank()) return ""
        return joinDateUnitsInQuery(anyWhitespace.replace(normalize(query), " ").trim())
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
     * v1.0.21: also the digit<->Hangul joined form ("2024 제주" -> "2024제주") and spaced form ("2024제주" -> "2024 제주"),
     * so a spaced query and an unspaced query both find spaced and unspaced stored text. Derived only; sources untouched.
     */
    fun buildSearchText(ocrText: String, locationTags: String, landmarkTags: String, personNames: String, dateTags: String): String {
        val parts = ArrayList<String>()
        for (col in listOf(ocrText, locationTags, landmarkTags, personNames, dateTags)) {
            if (col.isBlank()) continue
            parts.add(col)
            // v1.0.21: rows stored before normalization existed (NFD Hangul, full-width punctuation) are searchable
            // through their normalized form in searchText; the stored column itself is not rewritten.
            val norm = normalize(col)
            if (norm.isNotBlank() && norm != col) parts.add(norm)
            val split = splitScriptBoundaries(col)
            if (split != col) parts.add(split)
            // v1.0.22: only the JOINED digit-Hangul form is derived. The spaced form ("3개" -> "3 개") made the
            // single-syllable counter a token, so English synonyms like dog->"개", bottle->"병", cup->"잔", boat->"배"
            // matched "3개", "2병", "1잔", "3배". A spaced query ("2024 제주") is two AND terms and finds "2024제주" by
            // substring, so the spaced form is not needed.
            for (base in listOf(col, split).distinct()) {
                val joined = joinDigitHangul(base)
                if (joined != base) parts.add(joined)
            }
        }
        return parts.joinToString(" ")
    }

    /**
     * One-time DB backfill for already indexed photos (no ML re-run; Room FTS4 triggers update photos_fts).
     * v4 (v1.0.21): NEVER modifies stored/display columns (ocrText, locationTags, landmarkTags, personNames).
     * Only dateTags may get the derived "<year>년" tag appended (same as v3). searchText is rebuilt from the stored columns,
     * adding Latin<->Hangul split forms and digit<->Hangul joined/spaced forms.
     * v1.0.20 (backfill v3) had rejoined digit-Hangul spaces in stored columns; that spacing cannot be recovered
     * (TEXT_RAW_SPACING_NOT_RECOVERABLE). Phones that skipped v1.0.20 still have their original text.
     */
    suspend fun applyToExisting(
        context: Context,
        db: PhotoDatabase = PhotoDatabase.getInstance(context),
        force: Boolean = false
    ): Int = passLock.withLock {
        val prefs = context.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        val done = prefs.getInt(PREF, 0)
        if (!force && done >= BACKFILL_VERSION) return@withLock 0
        if (done >= 3) {
            AppLogger.w("TextNormalizer", "TEXT_RAW_SPACING_NOT_RECOVERABLE: previous backfill v$done (v1.0.20) may have removed original digit-space-Hangul spacing from stored text; v$BACKFILL_VERSION does not modify stored text and rebuilds only searchText")
        }
        // v1.0.22: batched by rowid (SEARCH_TEXT_REBUILD_BATCH_ROWS) so all rows are never held in memory at once.
        val sdb = db.openHelper.writableDatabase
        val batchSize = Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS
        var rows = 0
        var changed = 0
        var yearAdded = 0
        var boundarySplit = 0
        var digitHangulDerived = 0
        var lastRowId = -1L
        var batchNo = 0
        while (true) {
            val batch = ArrayList<Pair<Long, TextNormRow>>()
            batchNo++
            var batchChanged = 0
            // v1.0.23: read and write each batch in one transaction, so indexing cannot change rows between read and write.
            sdb.beginTransaction()
            try {
            sdb.query(
                "SELECT rowid, contentUri, ocrText, locationTags, landmarkTags, personNames, dateTags, searchText FROM photos WHERE rowid > ? ORDER BY rowid LIMIT ?",
                arrayOf<Any>(lastRowId, batchSize)
            ).use { c ->
                while (c.moveToNext()) {
                    batch.add(c.getLong(0) to TextNormRow(c.getString(1), c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "", c.getString(6) ?: "", c.getString(7) ?: ""))
                }
            }
                for ((rowId, r) in batch) {
                    rows++
                    lastRowId = rowId
                    // Stored columns are kept exactly as they are (no normalize, no join).
                    val nDate = withKoreanYear(r.dateTags)
                    if (nDate != r.dateTags) yearAdded++
                    val st = buildSearchText(r.ocrText, r.locationTags, r.landmarkTags, r.personNames, nDate)
                    val joinedAll = "${r.ocrText} ${r.locationTags} ${r.landmarkTags} ${r.personNames} ${r.dateTags}"
                    if (splitScriptBoundaries(joinedAll) != joinedAll) boundarySplit++
                    if (joinDigitHangul(joinedAll) != joinedAll) digitHangulDerived++
                    if (nDate != r.dateTags || st != r.searchText) {
                        sdb.execSQL(
                            "UPDATE photos SET dateTags = ?, searchText = ? WHERE rowid = ?",
                            arrayOf<Any>(nDate, st, rowId)
                        )
                        changed++
                        batchChanged++
                    }
                }
                sdb.setTransactionSuccessful()
            } finally {
                sdb.endTransaction()
            }
            if (batch.isEmpty()) { batchNo--; break }
            AppLogger.i("TextNormalizer", "SEARCH_TEXT_REBUILD_BATCH: backfill v$BACKFILL_VERSION batch $batchNo: ${batch.size} rows (rowid<=$lastRowId), $batchChanged updated (batch size $batchSize, approved 2027-01-02 09:02 KST)")
            if (batch.size < batchSize) break
        }
        AppLogger.i("TextNormalizer", "TEXT_STORED_KEPT_ORIGINAL: stored OCR/location/landmark/person text of $rows photos left unchanged; digit-Hangul joined forms written only to searchText ($digitHangulDerived photos have spaced digit-Hangul) (v$BACKFILL_VERSION)")
        AppLogger.i("TextNormalizer", "DATE_YEAR_KO_BACKFILL: $yearAdded of $rows existing photos got '<year>년' added to dateTags (v$BACKFILL_VERSION, no ML re-run)")
        AppLogger.i("TextNormalizer", "TEXT_SCRIPT_BOUNDARY_BACKFILL: $boundarySplit of $rows existing photos have Latin/Hangul boundaries; split form written to search-only searchText, original kept for display (v$BACKFILL_VERSION)")
        prefs.edit().putInt(PREF, BACKFILL_VERSION).apply()
        AppLogger.i("TextNormalizer", "TEXT_NORM_BACKFILL: updated $changed of $rows existing photos (v$BACKFILL_VERSION)")
        changed
    }

    /** Recomputes photos.searchText where it is out of date (after alias passes). Returns number of rows updated. */
    suspend fun refreshSearchText(db: PhotoDatabase, reason: String): Int {
        // v1.0.22: batched by rowid like the backfill (SEARCH_TEXT_REBUILD_BATCH_ROWS).
        val sdb = db.openHelper.writableDatabase
        val batchSize = Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS
        var n = 0
        var lastRowId = -1L
        var batchNo = 0
        while (true) {
            val batch = ArrayList<Triple<Long, String, String>>() // rowid, contentUri, current searchText
            val built = HashMap<Long, String>()
            batchNo++
            var batchChanged = 0
            // v1.0.23: read and write each batch in one transaction.
            sdb.beginTransaction()
            try {
            sdb.query(
                "SELECT rowid, contentUri, ocrText, locationTags, landmarkTags, personNames, dateTags, searchText FROM photos WHERE rowid > ? ORDER BY rowid LIMIT ?",
                arrayOf<Any>(lastRowId, batchSize)
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    batch.add(Triple(id, c.getString(1), c.getString(7) ?: ""))
                    built[id] = buildSearchText(c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "", c.getString(6) ?: "")
                }
            }
                for ((id, uri, old) in batch) {
                    lastRowId = id
                    val st = built[id] ?: continue
                    if (st != old) { sdb.execSQL("UPDATE photos SET searchText = ? WHERE contentUri = ?", arrayOf<Any>(st, uri)); n++; batchChanged++ }
                }
                sdb.setTransactionSuccessful()
            } finally {
                sdb.endTransaction()
            }
            if (batch.isEmpty()) { batchNo--; break }
            if (batchChanged > 0) AppLogger.i("TextNormalizer", "SEARCH_TEXT_REBUILD_BATCH: refresh ($reason) batch $batchNo: ${batch.size} rows, $batchChanged updated (batch size $batchSize, approved 2027-01-02 09:02 KST)")
            if (batch.size < batchSize) break
        }
        if (n > 0) AppLogger.i("TextNormalizer", "SEARCH_TEXT_REFRESHED: $n photos ($reason)")
        return n
    }
}
