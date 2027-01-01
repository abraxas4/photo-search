package com.photosearch.utils

import com.photosearch.location.PlaceAliases

/**
 * v1.0.16, refined v1.0.17, v1.0.18:
 * - Splits normalized queries into per-term groups (FTS union LIKE per term, AND across terms in Kotlin).
 * - Preserves user-approved limits isolated in [Limits] ([MIN_PARTICLE_STEM_LEN], [MIN_PREFIX_TERM_LEN]).
 * - Korean/non-Latin terms: prefix '*' if len >= MIN_PREFIX_TERM_LEN + LIKE union on non-tags columns.
 *   Note (#10): unregistered names ending in a Korean particle always keep the original term alongside the
 *   stripped stem, so the original name is never dropped.
 * - v1.0.18 Latin/English terms: NO substring LIKE union, NO FTS '*' prefix wildcard; uses exact
 *   word-boundary FTS scoped to non-tags columns + exact JSON tag label match (`"label":"<term>"`).
 *   Prevents `car` -> `credit card`, `bus` -> `business`, and `label` -> JSON key `"label"`.
 */
object SearchQueryBuilder {

    /** Isolated in [Limits]; awaiting user approval. */
    const val MIN_PARTICLE_STEM_LEN = Limits.MIN_PARTICLE_STEM_LEN

    /** Isolated in [Limits]; awaiting user approval. */
    const val MIN_PREFIX_TERM_LEN = Limits.MIN_PREFIX_TERM_LEN

    private val NON_TAGS_FTS_COLS = listOf(
        "ocrText", "phoneNumbers", "locationTags", "dateTags", "landmarkTags", "personNames", "searchText"
    )

    private val PARTICLES = listOf(
        "에서는", "으로는", "에게는", "한테는", "까지는", "부터는", "에서의", "으로의",
        "에서", "으로", "에게", "한테", "까지", "부터", "처럼", "보다", "하고", "이랑", "이랑은", "마다", "밖에",
        "은", "는", "이", "가", "을", "를", "와", "과", "의", "에", "로", "도", "만", "랑"
    ).sortedByDescending { it.length }

    private val BUSINESS_CARD_TERMS = setOf("명함", "네임카드", "비즈니스카드", "businesscard", "namecard")
    private val FTS_UNSAFE = Regex("""[*"()\[\]{}:^~\\-]+""")
    private val DIGITS_ONLY = Regex("""^\d{7,12}$""")
    private val PHONE_WITH_SEP = Regex("""^[0-9\-\s]{8,15}$""")

    /** True for pure Latin/ASCII word terms (contains A-Z/a-z and no Hangul/CJK). */
    fun isLatinTerm(term: String): Boolean {
        var hasLatin = false
        for (ch in term) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                hasLatin = true
            } else if (ch in '\uAC00'..'\uD7A3' || ch in '\u3131'..'\u318E' || ch in '\u4E00'..'\u9FFF') {
                return false
            }
        }
        return hasLatin
    }

    data class TermGroup(
        val rawTerm: String,
        /** FTS4 MATCH expression for this single term (OR of its variants). Null if none. */
        val ftsQuery: String?,
        /** LIKE substring variants for this single term (non-tags columns only). Empty for pure Latin terms. */
        val likeTerms: List<String>,
        /** Exact JSON YOLO tag labels to match via `tags LIKE '%"label":"<x>"%'`. */
        val tagLabels: List<String> = emptyList(),
        /**
         * v1.0.21: for a month term ("3월", "03월", "3월15일", "1월에"), regex the photo text must match, e.g. (?<!\d)0?3월.
         * LIKE candidates are filtered with it so "3월" finds OCR "2024년3월15일"/"03월" while "1월에" does not find "11월".
         */
        val monthPattern: Regex? = null,
        val literalDigitBoundary: Boolean = false
    )

    data class QueryPlan(
        val rawQuery: String,
        val normalizedQuery: String,
        val termGroups: List<TermGroup>,
        val isBusinessCardQuery: Boolean,
        val remainingTermGroups: List<TermGroup>,
        val wasExpanded: Boolean
    ) {
        /** Diagnostic string (not executed directly against FTS4). */
        val ftsQuery: String
            get() = termGroups.mapNotNull { it.ftsQuery }.joinToString(" AND ")

        val remainingFtsQuery: String?
            get() = remainingTermGroups.mapNotNull { it.ftsQuery }.takeIf { it.isNotEmpty() }?.joinToString(" AND ")

        val businessCardRemainingFts: String?
            get() = remainingFtsQuery

        val likeTerms: List<String>
            get() = termGroups.flatMap { it.likeTerms }.distinct()
    }

    fun build(rawQuery: String, knownPersonNames: Set<String> = emptySet()): QueryPlan {
        val normalized = TextNormalizer.normalizeQuery(rawQuery)
        if (normalized.isEmpty()) {
            return QueryPlan(rawQuery, "", emptyList(), false, emptyList(), false)
        }
        val knownNamesLower = knownPersonNames.map { it.lowercase() }.toHashSet()
        val rawTokens = normalized.split(" ").filter { it.isNotBlank() }

        val allGroups = ArrayList<TermGroup>()
        val remainingGroups = ArrayList<TermGroup>()
        var isBusinessCard = false
        var expanded = false

        var i = 0
        while (i < rawTokens.size) {
            val tok = rawTokens[i]
            val lower = tok.lowercase()
            if (lower == "business" && i + 1 < rawTokens.size && rawTokens[i + 1].lowercase() == "card") {
                isBusinessCard = true
                expanded = true
                allGroups.add(
                    TermGroup(
                        rawTerm = "business card",
                        ftsQuery = formatNonTagsExactFts("business card") + " OR \"명함\"",
                        likeTerms = listOf("명함")
                    )
                )
                i += 2
                continue
            }
            val stripped = stripParticle(tok, knownNamesLower)
            val isBcTerm = tok in BUSINESS_CARD_TERMS || stripped in BUSINESS_CARD_TERMS
            val group = buildTermGroup(tok, stripped)
            val baseFts = if (isLatinTerm(tok)) formatNonTagsExactFts(tok) else formatUserFts(tok)
            if (stripped != null || group.ftsQuery != baseFts || group.likeTerms.size > 1) {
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
     * Note: [buildTermGroup] ALWAYS keeps the original term alongside the stripped stem, so unregistered
     * names ending in a particle are still searched verbatim.
     */
    fun stripParticle(term: String, knownPersonNamesLower: Set<String> = emptySet()): String? {
        if (term.length < 2) return null
        if (isLatinTerm(term)) return null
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

        // 1. User's own typed term
        if (isLatinTerm(original)) {
            // v1.0.18: Word-boundary FTS on non-tags columns (no '*' wildcard, no substring LIKE, never matches JSON key "label").
            formatNonTagsExactFts(original)?.let { ftsParts.add(it) }
            // Exact JSON tag value match ("label":"<term>") so YOLO tags like car/bus/dog still match.
            tagLabelParts.add(original.lowercase())
        } else {
            // Korean / numeric / mixed: prefix '*' only if length >= MIN_PREFIX_TERM_LEN + LIKE on non-tags columns.
            formatUserFts(original)?.let { ftsParts.add(it) }
            likeParts.add(original)
        }

        // 1b. v1.0.20: a token typed attached across Latin and Hangul ("LG전자", "iPhone으로", "Tom아빠") is ONE term:
        //     match the split phrase "LG 전자" (indexed in searchText) OR the original attached token "LG전자".
        //     It is not split into separate AND terms.
        val splitForm = TextNormalizer.splitScriptBoundaries(original)
        if (splitForm != original) {
            ftsParts.add("\"$splitForm\"")
            ftsParts.add("\"$original\"")
            likeParts.add(splitForm)
            likeParts.add(original)
            AppLogger.d("SearchQueryBuilder", "SEARCH_ATTACHED_TOKEN_PHRASE: '$original' searched as phrase \"$splitForm\" OR attached \"$original\" (one term, not AND)")
        }

        // 2. Stripped particle stem (kept alongside original; prefix '*' only if stem length >= MIN_PREFIX_TERM_LEN)
        if (stripped != null) {
            formatUserFts(stripped)?.let { ftsParts.add(it) }
            if (stripped.length >= MIN_PARTICLE_STEM_LEN) {
                likeParts.add(stripped)
            }
        }

        // 3. Phone number variants (match both with and without hyphens)
        addPhoneVariants(original, ftsParts, likeParts)

        // 4. Synonyms & place aliases (NO '*' on synonyms; English YOLO labels via exact JSON tag label match)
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
            // Place aliases (modern <-> archaic)
            for (place in PlaceAliases.expandQueryTerm(seed)) {
                if (!place.equals(seed, ignoreCase = true)) {
                    if (isLatinTerm(place)) {
                        formatNonTagsExactFts(place)?.let { ftsParts.add(it) }
                    } else {
                        formatExactFts(place)?.let { ftsParts.add(it) }
                        if (place.length >= MIN_PREFIX_TERM_LEN) {
                            likeParts.add(place)
                        }
                    }
                }
            }
        }

        // v1.0.21: month terms use FTS tokens PLUS substring LIKE, and the LIKE candidates are filtered by monthPattern
        // (v1.0.20 dropped LIKE, so OCR "2024년3월15일" and "03월" were missed; plain LIKE '%1월%' would match "11월").
        val exactMonthPattern = monthPatternFor(original) ?: stripped?.let { monthPatternFor(it) }
        // v1.0.24: as-typed month-like tokens ("1월초") are not expanded, but must not match inside a longer number ("11월초").
        val boundaryGuard = if (exactMonthPattern == null) monthLeadGuard(original, stripped) else null
        val monthPattern = exactMonthPattern ?: boundaryGuard
        // v1.0.22: spelling variants of month terms as LIKE candidates (then filtered by monthPattern):
        // "03월" also looks for "3월"; "3월15일" also looks for "3월 15일", "03월15일", "3월 15일" ...
        if (monthPattern != null) {
            for (t in listOfNotNull(original, stripped)) for (v in monthLikeVariants(t)) likeParts.add(v)
        }
        val likes = likeParts.toList()
        if (monthPattern != null) {
            AppLogger.d("SearchQueryBuilder", "SEARCH_MONTH_TERM_FILTERED_LIKE: '$original' uses FTS + substring LIKE, LIKE candidates must match /${monthPattern.pattern}/")
        }

        return TermGroup(
            rawTerm = original,
            ftsQuery = ftsParts.takeIf { it.isNotEmpty() }?.joinToString(" OR "),
            likeTerms = likes,
            tagLabels = tagLabelParts.toList(),
            monthPattern = monthPattern,
            literalDigitBoundary = boundaryGuard != null
        )
    }

    /** Month term at the start: "3월", "03월", "3월15일", "1월에" (particle). Group 1 = month number, group 2 = day. */
    private val MONTH_TERM = Regex("""^(\d{1,2})월(?:\s*(\d{1,2})일)?""")

    /** Regex for a month term: not preceded by a digit, optional leading zero, same month (and day if given). Null if not a month term. */
    fun monthPatternFor(term: String): Regex? {
        val m = MONTH_TERM.find(term) ?: return null
        // v1.0.23: only when the whole token is a month (optionally + day). "3월초", "3월호", "3월말", "1월드타워" are not month terms.
        // Particles ("3월에") are handled by the particle stripper: the stripped stem "3월" is checked separately.
        if (m.range.first != 0 || m.range.last != term.lastIndex) {
            AppLogger.d("SearchQueryBuilder", "SEARCH_MONTH_EXPANSION_SKIPPED: '$term' starts like a month but has extra characters; searched as typed only")
            return null
        }
        AppLogger.d("SearchQueryBuilder", "SEARCH_MONTH_EXPANSION: '$term' treated as a month term")
        val month = m.groupValues[1].trimStart('0').ifEmpty { "0" }
        val day = m.groupValues[2]
        val dayPart = if (day.isNotEmpty()) "\\s*0?${day.trimStart('0').ifEmpty { "0" }}일" else ""
        return Regex("(?<!\\d)0?${month}월${dayPart}")
    }

    private val MONTH_LIKE_LEAD = Regex("""^\d+월""")

    /** v1.0.24: digit-boundary filter for a as-typed token that starts with digits + 월 but is not an exact month term. */
    fun monthLeadGuard(term: String, stripped: String? = null): Regex? {
        if (!MONTH_LIKE_LEAD.containsMatchIn(term)) return null
        val forms = listOfNotNull(term, stripped?.takeIf { MONTH_LIKE_LEAD.containsMatchIn(it) }).distinct()
        AppLogger.d("SearchQueryBuilder", "SEARCH_MONTH_LITERAL_BOUNDARY: '$term' searched as typed; matches preceded by a digit will be dropped")
        return Regex("""(?<!\d)(?:""" + forms.joinToString("|") { Regex.escape(it) } + ")", RegexOption.IGNORE_CASE)
    }

    /** v1.0.22: LIKE spellings for a month term: leading zero on month/day toggled, optional space before the day. */
    fun monthLikeVariants(term: String): List<String> {
        val m = MONTH_TERM.find(term) ?: return emptyList()
        if (m.range.first != 0 || m.range.last != term.lastIndex) return emptyList()
        val monthRaw = m.groupValues[1]
        val dayRaw = m.groupValues[2]
        val months = LinkedHashSet<String>().apply { add(monthRaw); add(monthRaw.trimStart('0').ifEmpty { "0" }); if (monthRaw.length == 1 || monthRaw.startsWith("0")) add(monthRaw.trimStart('0').padStart(2, '0')) }
        val out = LinkedHashSet<String>()
        for (mo in months) {
            if (dayRaw.isEmpty()) {
                out.add("${mo}월")
            } else {
                val days = LinkedHashSet<String>().apply { add(dayRaw); add(dayRaw.trimStart('0').ifEmpty { "0" }); add(dayRaw.trimStart('0').padStart(2, '0')) }
                for (d in days) { out.add("${mo}월${d}일"); out.add("${mo}월 ${d}일") }
            }
        }
        out.remove(term)
        return out.toList()
    }

    private fun addPhoneVariants(term: String, ftsParts: MutableSet<String>, likeParts: MutableSet<String>) {
        if (!PHONE_WITH_SEP.matches(term) && !DIGITS_ONLY.matches(term)) return
        val digits = term.filter { it.isDigit() }
        if (digits.length < 7) return
        ftsParts.add("\"$digits\"")
        likeParts.add(digits)
        if (term.contains('-')) {
            val spaced = term.replace('-', ' ').trim()
            if (spaced.isNotEmpty()) ftsParts.add("\"$spaced\"")
            likeParts.add(term)
        } else {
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

    /** User's own non-Latin term: prefix '*' ONLY if single word of length >= MIN_PREFIX_TERM_LEN; otherwise exact. */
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

    /**
     * Exact word-boundary FTS token scoped to non-tags columns (never matches JSON keys like "label" or "confidence" in `tags`).
     */
    private fun formatNonTagsExactFts(term: String): String? {
        val clean = sanitizeFtsToken(term)
        if (clean.isEmpty()) return null
        return if (clean.contains(' ')) "\"$clean\"" else NON_TAGS_FTS_COLS.joinToString(" OR ") { "$it:$clean" }
    }
}
