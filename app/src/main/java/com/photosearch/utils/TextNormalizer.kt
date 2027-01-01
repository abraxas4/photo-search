package com.photosearch.utils

import android.content.Context
import com.photosearch.data.PhotoDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Normalizer

/**
 * v1.0.16, updated v1.0.17: Unicode NFC and punctuation normalization for both indexed text and search queries,
 * plus one-time DB backfill for existing photos (no ML re-run; Room FTS triggers refresh photos_fts).
 */
object TextNormalizer {

    /** v2 (v1.0.19): also splits Latin/Hangul and digit/letter boundaries (LG전자 -> LG 전자, 2024년 -> 2024 년). */
    const val BACKFILL_VERSION = 2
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
     * v1.0.19: inserts a space at Latin<->Hangul and digit<->letter boundaries so the FTS tokenizer
     * (which keeps LG전자 / iPhone으로 / 2024년 as ONE token) indexes LG, 전자, iPhone, 으로, 2024, 년 separately.
     * Idempotent. Word boundaries between Latin words (credit card) are unchanged.
     */
    fun splitScriptBoundaries(text: String): String {
        if (text.length < 2) return text
        val sb = StringBuilder(text.length + 8)
        var prevClass = 0
        for (ch in text) {
            val c = charClass(ch)
            if (prevClass != 0 && c != 0 && prevClass != c) sb.append(' ')
            sb.append(ch)
            prevClass = c
        }
        return sb.toString()
    }

    /** Normalizes stored text (NFC + punctuation cleanup, preserves newlines) + v1.0.19 script-boundary split. */
    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            sb.append(punctuationMap[ch] ?: ch)
        }
        return splitScriptBoundaries(horizontalSpaces.replace(sb.toString(), " ").trim())
    }

    /** Normalizes a search query (NFC + punctuation cleanup + single spaces). */
    fun normalizeQuery(query: String): String {
        if (query.isBlank()) return ""
        return anyWhitespace.replace(normalize(query), " ").trim()
    }

    /**
     * One-time DB backfill for already indexed photos (no ML re-run; Room FTS4 triggers update photos_fts).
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
        var boundarySplit = 0
        for (r in rows) {
            val nOcr = normalize(r.ocrText)
            val nLoc = normalize(r.locationTags)
            val nLm = normalize(r.landmarkTags)
            // v1.0.19: person names and date tags are FTS-indexed too.
            val nPerson = normalize(r.personNames)
            val nDate = normalize(r.dateTags)
            if (nOcr != r.ocrText || nLoc != r.locationTags || nLm != r.landmarkTags || nPerson != r.personNames || nDate != r.dateTags) {
                dao.updateNormalizedText(r.contentUri, nOcr, nLoc, nLm, nPerson, nDate)
                changed++
                if (splitScriptBoundaries(r.ocrText) != r.ocrText || splitScriptBoundaries(r.personNames) != r.personNames ||
                    splitScriptBoundaries(r.locationTags) != r.locationTags || splitScriptBoundaries(r.landmarkTags) != r.landmarkTags ||
                    splitScriptBoundaries(r.dateTags) != r.dateTags) boundarySplit++
            }
        }
        AppLogger.i("TextNormalizer", "TEXT_SCRIPT_BOUNDARY_BACKFILL: $boundarySplit of ${rows.size} existing photos had Latin/Hangul or digit/letter boundaries split (v$BACKFILL_VERSION, no ML re-run)")
        prefs.edit().putInt(PREF, BACKFILL_VERSION).apply()
        AppLogger.i("TextNormalizer", "TEXT_NORM_BACKFILL: updated $changed of ${rows.size} existing photos (v$BACKFILL_VERSION)")
        changed
    }
}
