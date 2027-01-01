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

    const val BACKFILL_VERSION = 1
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

    /** Normalizes stored text (NFC + punctuation cleanup, preserves newlines). */
    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            sb.append(punctuationMap[ch] ?: ch)
        }
        return horizontalSpaces.replace(sb.toString(), " ").trim()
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
        for (r in rows) {
            val nOcr = normalize(r.ocrText)
            val nLoc = normalize(r.locationTags)
            val nLm = normalize(r.landmarkTags)
            if (nOcr != r.ocrText || nLoc != r.locationTags || nLm != r.landmarkTags) {
                dao.updateNormalizedText(r.contentUri, nOcr, nLoc, nLm)
                changed++
            }
        }
        prefs.edit().putInt(PREF, BACKFILL_VERSION).apply()
        AppLogger.i("TextNormalizer", "TEXT_NORM_BACKFILL: updated $changed of ${rows.size} existing photos (v$BACKFILL_VERSION)")
        changed
    }
}
