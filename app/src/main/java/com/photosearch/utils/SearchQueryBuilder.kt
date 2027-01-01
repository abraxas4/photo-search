package com.photosearch.utils

import com.photosearch.location.PlaceAliases

/**
 * v1.0.16: Converts raw user search text into safe FTS4 queries + LIKE fallback terms.
 * - Normalizes NFC + punctuation via [TextNormalizer]
 * - Strips common Korean particles (와, 과, 의, 에서, 으로, 를, 을, etc.) while keeping original terms
 * - Expands bidirectional YOLO Korean/English synonyms via [KoreanTagSynonyms]
 * - Expands modern/legacy place names via [PlaceAliases]
 * - Detects '명함' / 'business card' so it matches isBusinessCard=1 OR text
 * - Wraps tokens safely for FTS4 prefix matching ("token*") so malformed MATCH expressions cannot occur
 */
object SearchQueryBuilder {

    /** Multi-char particles checked before 1-char particles. */
    private val PARTICLES = listOf(
        "에서", "으로", "하고", "부터", "까지", "에게", "한테", "처럼", "보다",
        "와", "과", "의", "를", "을", "은", "는", "이", "가", "에", "도", "로", "만"
    )

    private val BUSINESS_CARD_TERMS = setOf("명함", "명함들")

    /** Characters that have special meaning in SQLite FTS4 MATCH syntax. */
    private val FTS_UNSAFE = Regex("[\"*()^:+-]")

    data class QueryPlan(
        val rawQuery: String,
        val normalizedQuery: String,
        /** Safe FTS4 MATCH expression for all terms (null if no searchable tokens). */
        val ftsQuery: String?,
        /** True when the user asked for 명함 / business card. */
        val isBusinessCardQuery: Boolean,
        /** Safe FTS4 MATCH expression for the remaining terms after removing '명함' (null if query was only '명함'). */
        val businessCardRemainingFts: String?,
        /** Per-term variant groups for SQL LIKE fallback (AND across groups, OR within each group). */
        val likeGroups: List<List<String>>,
        /** Per-term variant groups for remaining terms when isBusinessCardQuery is true. */
        val businessCardRemainingLikeGroups: List<List<String>>,
        /** True if normalization, particle stripping, synonym/place expansion, or business card mapping occurred. */
        val wasExpanded: Boolean
    )

    fun build(rawQuery: String): QueryPlan {
        val normalized = TextNormalizer.normalizeQuery(rawQuery)
        if (normalized.isEmpty()) {
            return QueryPlan(rawQuery, "", null, false, null, emptyList(), emptyList(), false)
        }
        val rawTokens = normalized.split(' ').filter { it.isNotBlank() }
        val lowerNormalized = normalized.lowercase()
        val hasBusinessCardPhrase = lowerNormalized.contains("business card")
        var isBusinessCard = hasBusinessCardPhrase
        val allGroups = ArrayList<List<String>>()
        val remainingGroups = ArrayList<List<String>>()
        var expanded = normalized != rawQuery.trim()

        var i = 0
        while (i < rawTokens.size) {
            val tok = rawTokens[i]
            val lower = tok.lowercase()
            // Check 2-word "business card(s)"
            if (lower == "business" && i + 1 < rawTokens.size && rawTokens[i + 1].lowercase().startsWith("card")) {
                isBusinessCard = true
                expanded = true
                allGroups.add(listOf("business card", "명함"))
                i += 2
                continue
            }
            val stripped = stripParticle(tok)
            val isBcTerm = tok in BUSINESS_CARD_TERMS || stripped in BUSINESS_CARD_TERMS
            val variants = expandSingleTerm(tok, stripped)
            if (variants.size > 1 || stripped != null) expanded = true
            allGroups.add(variants)
            if (isBcTerm) {
                isBusinessCard = true
                expanded = true
            } else {
                remainingGroups.add(variants)
            }
            i++
        }

        val fts = buildFtsExpression(allGroups)
        val remainingFts = if (isBusinessCard && remainingGroups.isNotEmpty()) buildFtsExpression(remainingGroups) else null
        return QueryPlan(
            rawQuery = rawQuery,
            normalizedQuery = normalized,
            ftsQuery = fts,
            isBusinessCardQuery = isBusinessCard,
            businessCardRemainingFts = remainingFts,
            likeGroups = allGroups,
            businessCardRemainingLikeGroups = remainingGroups,
            wasExpanded = expanded
        )
    }

    /** Strips one trailing Korean particle if the term is not itself a known synonym and the stem is valid. */
    fun stripParticle(term: String): String? {
        if (term.length < 2) return null
        if (KoreanTagSynonyms.isKnownKoreanSynonym(term)) return null
        if (PlaceAliases.OLD_TO_MODERN_KO.containsKey(term)) return null
        for (p in PARTICLES) {
            if (term.endsWith(p) && term.length > p.length) {
                val stem = term.dropLast(p.length)
                // Allow 1-char stem only if it is a known Korean synonym (e.g. 개와 -> 개, 소를 -> 소)
                if (stem.length >= 2 || KoreanTagSynonyms.isKnownKoreanSynonym(stem)) {
                    return stem
                }
            }
        }
        return null
    }

    private fun expandSingleTerm(original: String, stripped: String?): List<String> {
        val out = LinkedHashSet<String>()
        val seeds = if (stripped != null) listOf(original, stripped) else listOf(original)
        for (s in seeds) {
            out.add(s)
            KoreanTagSynonyms.expandTerm(s).forEach { out.add(it) }
            PlaceAliases.expandQueryTerm(s).forEach { out.add(it) }
        }
        return out.toList()
    }

    private fun sanitizeFtsToken(token: String): String =
        FTS_UNSAFE.replace(token, " ").trim().replace(Regex("\\s+"), " ")

    private fun formatFtsVariant(variant: String): String? {
        val clean = sanitizeFtsToken(variant)
        if (clean.isEmpty()) return null
        // Multi-word phrase (e.g. "cell phone"): phrase match; single word: prefix match ("token*")
        return if (clean.contains(' ')) "\"$clean\"" else "\"$clean*\""
    }

    private fun buildFtsExpression(groups: List<List<String>>): String? {
        val parts = groups.mapNotNull { variants ->
            val formatted = variants.mapNotNull { formatFtsVariant(it) }.distinct()
            when {
                formatted.isEmpty() -> null
                formatted.size == 1 -> formatted[0]
                else -> "(" + formatted.joinToString(" OR ") + ")"
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }
}
