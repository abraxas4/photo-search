package com.photosearch.utils

import java.text.Normalizer

/**
 * v1.0.16: Unicode NFC and punctuation normalization for both indexed text and search queries.
 */
object TextNormalizer {

    private val punctuationMap = mapOf(
        '　' to ' ',
        ' ' to ' ',
        '\u2018' to '\'',
        '\u2019' to '\'',
        '“' to '"',
        '”' to '"',
        '–' to '-',
        '—' to '-',
        '‐' to '-',
        '‑' to '-',
        '，' to ',',
        '．' to '.',
        '：' to ':',
        '；' to ';',
        '！' to '!',
        '？' to '?',
        '（' to '(',
        '）' to ')',
        '［' to '[',
        '］' to ']',
        '【' to '[',
        '】' to ']',
        '／' to '/'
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
}
