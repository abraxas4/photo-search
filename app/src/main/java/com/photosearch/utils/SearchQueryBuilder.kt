package com.photosearch.utils

import com.photosearch.location.PlaceAliases

/**
 * v1.0.17: Converts raw user search text into per-term flat FTS4 queries (no parens, no explicit AND)
 * and LIKE variants (always unioned per term, then intersected across terms in Kotlin).
 *
 * Key rules:
 * - Normalizes NFC + punctuation via [TextNormalizer]
 * - Strips trailing Korean particles only when term is not a known person name / synonym / legacy place
 *   and stem length >= 2 (or 1-char known Korean YOLO synonym). Keeps BOTH original and stripped terms.
 * - Prefix '*' is applied ONLY to user's own typed terms (and stripped stems) of length >= 2.
 * - Korean synonyms use exact FTS tokens (no '*') to avoid false positives (개* -> 개인정보, 배* -> 배송, 잔* -> 잔액).
 * - English YOLO labels use column-scoped exact tokens (tags:"car", no '*') to avoid false positives (car* -> card, bus* -> business).
 * - Phone numbers match both with and without hyphens (010-1234-5678 <-> 01012345678).
 * - Detects '명함' / 'business card' so it matches isBusinessCard=1 OR text.
 */
object SearchQueryBuilder {

    /** Multi-char particles checked before 1-char particles. */
    private val PARTICLES = listOf(
        "에서", "으로", "하고", "부터", "까지", "에게", "한테", "처럼", "보다",
        "와", "과", "의", "를", "을", "은", "는", "이", "가", "에", "도", "로", "만"
    )

    /** Minimum stem length when stripping Korean particles (unless 1-char known YOLO synonym). */
    const val MIN_PARTICLE_STEM_LEN = 2

    /** Minimum length for FTS prefix '*' matching on user-typed terms. */
    const val MIN_PREFIX_TERM_LEN = 2

    private val BUSINESS_CARD_TERMS = setOf("명함", "명함들")

    /** Characters that have special meaning in SQLite FTS4 MATCH syntax (replaced with spaces, never deleted). */
    private val FTS_UNSAFE = Regex("[\"*()^:+-]")

    /** Matches phone-number-like tokens containing digits and optional hyphens (at least 7 digits). */
    private val PHONE_LIKE = Regex("^[0-9][0-9-]{6,}$")

    data class TermGroup(
        val rawTerm: String,
        /** Flat FTS4 MATCH expression for this single term (OR-only, NO parentheses, NO explicit AND). */
        val ftsQuery: String?,
        /** LIKE substring variants for this term (user terms, >=2 char stems/place aliases, phone variants; excludes short synonyms/English tags). */
        val likeTerms: List<String>,
        /** Exact English YOLO COCO labels matched strictly against the JSON tags column (e.g. "label":"car"). */
        val tagLabels: List<String> = emptyList()
    )

    data class QueryPlan(
        val rawQuery: String,
        val normalizedQuery: String,
        /** Per-term query groups (FTS union LIKE within each group; AND-intersect across groups). */
        val termGroups: List<TermGroup>,
        /** True when the user asked for 명함 / business card. */
        val isBusinessCardQuery: Boolean,
        /** Remaining term groups after removing '명함' / 'business card'. */
        val remainingTermGroups: List<TermGroup>,
        /** True if normalization, particle stripping, synonym/place expansion, or business card mapping occurred. */
        val wasExpanded: Boolean
    ) {
        /** Joined summary string for logging/diagnostics. */
        val ftsQuery: String?
            get() = termGroups.mapNotNull { it.ftsQuery }.takeIf { it.isNotEmpty() }?.joinToString(" | ")

        /** Remaining FTS summary string for logging/diagnostics. */
        val businessCardRemainingFts: String?
            get() = if (isBusinessCardQuery) remainingTermGroups.mapNotNull { it.ftsQuery }.takeIf { it.isNotEmpty() }?.joinToString(" | ") else null

        /** Per-term LIKE variant groups (convenience accessor). */
        val likeGroups: List<List<String>>
            get() = termGroups.map { it.likeTerms }.filter { it.isNotEmpty() }

        val businessCardRemainingLikeGroups: List<List<String>>
            get() = remainingTermGroups.map { it.likeTerms }.filter { it.isNotEmpty() }
    }

    fun build(rawQuery: String, knownPersonNames: Set<String> = emptySet()): QueryPlan {
        val normalized = TextNormalizer.normalizeQuery(rawQuery)
        if (normalized.isEmpty()) {
            return QueryPlan(rawQuery, "", emptyList(), false, emptyList(), false)
        }
        val knownNamesLower = knownPersonNames.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toHashSet()
        val rawTokens = normalized.split(' ').filter { it.isNotBlank() }
        val lowerNormalized = normalized.lowercase()
        var isBusinessCard = lowerNormalized.contains("business card")
        val allGroups = ArrayList<TermGroup>()
        val remainingGroups = ArrayList<TermGroup>()
        var expanded = normalized != rawQuery.trim()

        var i = 0
        while (i < rawTokens.size) {
            val tok = rawTokens[i]
            val lower = tok.lowercase()
            // Check 2-word "business card(s)"
            if (lower == "business" && i + 1 < rawTokens.size && rawTokens[i + 1].lowercase().startsWith("card")) {
                isBusinessCard = true
                expanded = true
                allGroups.add(
                    TermGroup(
                        rawTerm = "business card",
                        ftsQuery = "\"business card\" OR \"명함\"",
                        likeTerms = listOf("business card", "명함")
                    )
                )
                i += 2
                continue
            }
            val stripped = stripParticle(tok, knownNamesLower)
            val isBcTerm = tok in BUSINESS_CARD_TERMS || stripped in BUSINESS_CARD_TERMS
            val group = buildTermGroup(tok, stripped)
            if (stripped != null || group.ftsQuery != formatUserFts(tok) || group.likeTerms.size > 1) {
                expanded = true
            }
            allGroups.add(group)
            if (isBcTerm) {
                isBusinessCard = true
                expanded = true
            } else {
                remainingGroups.add(group)
            }
            i++
        }

        return QueryPlan(
            rawQuery = rawQuery,
            normalizedQuery = normalized,
            termGroups = allGroups,
            isBusinessCardQuery = isBusinessCard,
            remainingTermGroups = remainingGroups,
            wasExpanded = expanded
        )
    }

    /**
     * Strips one trailing Korean particle if the term is not a known person name, known Korean synonym,
     * or legacy place name, and the resulting stem is >= [MIN_PARTICLE_STEM_LEN] (or a 1-char known Korean YOLO synonym).
     */
    fun stripParticle(term: String, knownPersonNamesLower: Set<String> = emptySet()): String? {
        if (term.length < 2) return null
        if (term.lowercase() in knownPersonNamesLower) return null
        if (KoreanTagSynonyms.isKnownKoreanSynonym(term)) return null
        if (PlaceAliases.OLD_TO_MODERN_KO.containsKey(term)) return null
        for (p in PARTICLES) {
            if (term.endsWith(p) && term.length > p.length) {
                val stem = term.dropLast(p.length)
                if (stem.length >= MIN_PARTICLE_STEM_LEN || KoreanTagSynonyms.isKnownKoreanSynonym(stem)) {
                    return stem
                }
            }
        }
        return null
    }

    private fun buildTermGroup(original: String, stripped: String?): TermGroup {
        val ftsParts = LinkedHashSet<String>()
        val likeParts = LinkedHashSet<String>()
        val tagLabelParts = LinkedHashSet<String>()

        // 1. User's own typed term (prefix '*' only if length >= MIN_PREFIX_TERM_LEN)
        formatUserFts(original)?.let { ftsParts.add(it) }
        likeParts.add(original)

        // 2. Stripped particle stem (kept alongside original; prefix '*' only if stem length >= MIN_PREFIX_TERM_LEN)
        if (stripped != null) {
            formatUserFts(stripped)?.let { ftsParts.add(it) }
            if (stripped.length >= MIN_PARTICLE_STEM_LEN) {
                likeParts.add(stripped)
            }
        }

        // 3. Phone number variants (match both with and without hyphens)
        addPhoneVariants(original, ftsParts, likeParts)

        // 4. Synonyms & place aliases (NO '*' on synonyms; English YOLO labels scoped to tags: column)
        val seeds = if (stripped != null) listOf(original, stripped) else listOf(original)
        for (seed in seeds) {
            val lower = seed.lowercase()
            // Korean -> English YOLO labels: exact JSON label match in tags column (no false positives in OCR)
            for (enLabel in KoreanTagSynonyms.getEnglishLabels(lower)) {
                tagLabelParts.add(enLabel)
            }
            // English -> Korean synonyms: exact token (no '*')
            for (koSyn in KoreanTagSynonyms.getKoreanSynonyms(lower)) {
                formatExactFts(koSyn)?.let { ftsParts.add(it) }
                if (koSyn.length >= MIN_PREFIX_TERM_LEN) {
                    likeParts.add(koSyn)
                }
            }
            // Simple English plural -> singular YOLO label
            if (lower.length > 3 && lower.endsWith("s") && KoreanTagSynonyms.getKoreanSynonyms(lower).isEmpty()) {
                val singular = lower.dropLast(1)
                val koSyns = KoreanTagSynonyms.getKoreanSynonyms(singular)
                if (koSyns.isNotEmpty()) {
                    tagLabelParts.add(singular)
                    for (koSyn in koSyns) {
                        formatExactFts(koSyn)?.let { ftsParts.add(it) }
                        if (koSyn.length >= MIN_PREFIX_TERM_LEN) {
                            likeParts.add(koSyn)
                        }
                    }
                }
            }
            // Place aliases (modern <-> archaic): exact FTS token + LIKE if >= 2 chars
            for (place in PlaceAliases.expandQueryTerm(seed)) {
                if (!place.equals(seed, ignoreCase = true)) {
                    formatExactFts(place)?.let { ftsParts.add(it) }
                    if (place.length >= MIN_PREFIX_TERM_LEN) {
                        likeParts.add(place)
                    }
                }
            }
        }

        val ftsQuery = ftsParts.takeIf { it.isNotEmpty() }?.joinToString(" OR ")
        return TermGroup(
            rawTerm = original,
            ftsQuery = ftsQuery,
            likeTerms = likeParts.toList(),
            tagLabels = tagLabelParts.toList()
        )
    }

    private fun addPhoneVariants(token: String, ftsParts: MutableSet<String>, likeParts: MutableSet<String>) {
        if (!PHONE_LIKE.matches(token)) return
        val digits = token.filter { it.isDigit() }
        if (digits.length < 7) return
        // Digits-only form (matches normalized phoneNumbers column and unhyphenated OCR)
        ftsParts.add("\"$digits*\"")
        likeParts.add(digits)
        // Hyphen-split space form (matches FTS tokenization of hyphenated phone numbers like 010-1234-5678)
        if (token.contains('-')) {
            val spaced = token.replace('-', ' ').trim().replace(Regex("\\s+"), " ")
            if (spaced.isNotEmpty()) {
                ftsParts.add("\"$spaced\"")
            }
            likeParts.add(token)
        } else {
            // Also generate common Korean hyphenated format so digits-only query matches hyphenated OCR via LIKE/FTS
            val formatted = formatKoreanPhoneIfApplicable(digits)
            if (formatted != null) {
                val spaced = formatted.replace('-', ' ')
                ftsParts.add("\"$spaced\"")
                likeParts.add(formatted)
            }
        }
    }

    private fun formatKoreanPhoneIfApplicable(digits: String): String? = when {
        digits.length == 11 && digits.startsWith("01") ->
            "${digits.substring(0, 3)}-${digits.substring(3, 7)}-${digits.substring(7)}"
        digits.length == 10 && digits.startsWith("02") ->
            "${digits.substring(0, 2)}-${digits.substring(2, 6)}-${digits.substring(6)}"
        digits.length == 9 && digits.startsWith("02") ->
            "${digits.substring(0, 2)}-${digits.substring(2, 5)}-${digits.substring(5)}"
        digits.length == 10 && digits.startsWith("0") ->
            "${digits.substring(0, 3)}-${digits.substring(3, 6)}-${digits.substring(6)}"
        else -> null
    }

    private fun sanitizeFtsToken(token: String): String =
        FTS_UNSAFE.replace(token, " ").trim().replace(Regex("\\s+"), " ")

    /** User's own term: prefix '*' ONLY if single word of length >= MIN_PREFIX_TERM_LEN; otherwise exact. */
    private fun formatUserFts(term: String): String? {
        val clean = sanitizeFtsToken(term)
        if (clean.isEmpty()) return null
        return when {
            clean.contains(' ') -> "\"$clean\""
            clean.length >= MIN_PREFIX_TERM_LEN -> "\"$clean*\""
            else -> "\"$clean\""
        }
    }

    /** Exact FTS token (no '*'): used for Korean synonyms and place aliases. */
    private fun formatExactFts(term: String): String? {
        val clean = sanitizeFtsToken(term)
        if (clean.isEmpty()) return null
        return "\"$clean\""
    }

    /** Column-scoped exact FTS token in the tags column (no '*'): used for English YOLO COCO labels. */
    private fun formatTagsColumnExactFts(label: String): String? {
        val clean = sanitizeFtsToken(label)
        if (clean.isEmpty()) return null
        return "tags:\"$clean\""
    }
}
