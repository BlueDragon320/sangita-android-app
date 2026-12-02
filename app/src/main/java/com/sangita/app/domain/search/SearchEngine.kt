package com.sangita.app.domain.search

import java.text.Normalizer
import kotlin.math.abs

data class SearchRank(
    val tier: Int,
    val matchLength: Int
)

data class SecondarySearchFields(
    val artist: String? = null,
    val album: String? = null,
    val description: String? = null,
    val curator: String? = null,
    val owner: String? = null,
    val folder: String? = null,
    val path: String? = null,
    val keyword: String? = null
)

object SearchEngine {

    private val TRANSLITERATION_RULES = listOf(
        "aa" to "a",
        "ee" to "i",
        "oo" to "u",
        "ph" to "f",
        "kh" to "k",
        "gh" to "g",
        "sh" to "s"
    )

    /**
     * Normalizes search string:
     * 1. NFD Unicode decomposition
     * 2. Strip ONLY Latin diacritics (\p{InCombiningDiacriticalMarks}+), preserving Indic combining characters (Kannada \u0C80-\u0CFF)
     * 3. Re-normalize with NFC
     * 4. Normalize punctuation to spaces (aligns with web engine)
     * 5. Collapse whitespace and lowercase
     */
    fun normalizeSearchText(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
        val latinStripped = nfd.replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
        val nfc = Normalizer.normalize(latinStripped, Normalizer.Form.NFC)
        val punctNormalized = nfc.replace(Regex("[-_.,!?'\"()\\[\\]{}/\\\\:;]"), " ")
        return punctNormalized.replace(Regex("\\s+"), " ").trim().lowercase()
    }

    /**
     * Folds common Romanized Indic spelling variants (aa->a, ee->i, oo->u, ph->f, kh->k, gh->g, sh->s).
     */
    fun foldTransliteration(normText: String?): String {
        if (normText.isNullOrBlank()) return ""
        var folded: String = normText
        for ((from, to) in TRANSLITERATION_RULES) {
            folded = folded.replace(from, to)
        }
        return folded
    }

    /**
     * Formats a user query into a safe SQLite FTS4 prefix MATCH expression.
     */
    fun buildFtsQuery(query: String): String {
        val tokens = tokenizeSearchText(query)
        if (tokens.isEmpty()) return ""
        return tokens.mapNotNull { token ->
            val sanitized = token.replace(Regex("[\"*:()\\-]"), "").trim()
            if (sanitized.isEmpty()) null else "$sanitized*"
        }.joinToString(" ")
    }

    fun maxFuzzyEditDistance(wordLength: Int): Int = when {
        wordLength >= 7 -> 2
        wordLength >= 4 -> 1
        else -> 0
    }

    /**
     * Bounded Levenshtein edit distance with early exit when distance exceeds [maxDist].
     */
    fun boundedLevenshtein(a: String, b: String, maxDist: Int): Int {
        if (a == b) return 0
        if (maxDist <= 0) return maxDist + 1
        if (abs(a.length - b.length) > maxDist) return maxDist + 1
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = curr[0]
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val insertCost = curr[j - 1] + 1
                val deleteCost = prev[j] + 1
                val replaceCost = prev[j - 1] + cost
                val cell = minOf(insertCost, deleteCost, replaceCost)
                curr[j] = cell
                if (cell < rowMin) rowMin = cell
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    fun tokenizeNormalizedText(norm: String?): List<String> {
        if (norm.isNullOrBlank()) return emptyList()
        return norm.split(" ").filter { it.isNotEmpty() }
    }

    fun tokenizeSearchText(text: String?): List<String> {
        val norm = normalizeSearchText(text)
        return tokenizeNormalizedText(norm)
    }

    private fun matchOrderedTokens(queryTokens: List<String>, targetTokens: List<String>): Boolean {
        var targetIdx = 0
        for (qToken in queryTokens) {
            var matched = false
            while (targetIdx < targetTokens.size) {
                val tToken = targetTokens[targetIdx]
                targetIdx++
                if (tToken.startsWith(qToken)) {
                    matched = true
                    break
                }
            }
            if (!matched) return false
        }
        return true
    }

    /**
     * Evaluates match tier using pre-normalized query and fields.
     */
    fun rankMatchNormalized(
        normQuery: String,
        queryTokens: List<String>,
        normPrimary: String,
        primaryTokens: List<String>,
        normArtist: String = "",
        artistTokens: List<String> = emptyList(),
        otherNormalizedFields: List<String> = emptyList()
    ): SearchRank? {
        if (normQuery.isEmpty()) {
            return SearchRank(tier = 0, matchLength = 0)
        }

        // Tier 1: Exact match on Primary Title
        if (normPrimary.isNotEmpty() && normPrimary == normQuery) {
            return SearchRank(tier = 1, matchLength = normPrimary.length)
        }

        // Tier 2: Word Prefix Match on Primary Title
        if (normPrimary.isNotEmpty()) {
            if (normPrimary.startsWith(normQuery)) {
                return SearchRank(tier = 2, matchLength = normPrimary.length)
            }
            if (primaryTokens.any { it.startsWith(normQuery) }) {
                return SearchRank(tier = 2, matchLength = normPrimary.length)
            }
        }

        // Tier 3: Ordered Token Match on Primary Title
        if (queryTokens.size > 1 && primaryTokens.size >= queryTokens.size) {
            if (matchOrderedTokens(queryTokens, primaryTokens)) {
                return SearchRank(tier = 3, matchLength = normPrimary.length)
            }
        }

        // Tier 4: Contiguous Substring Match on Primary Title
        if (normPrimary.isNotEmpty() && normPrimary.contains(normQuery)) {
            return SearchRank(tier = 4, matchLength = normPrimary.length)
        }

        // Tier 5: Secondary Match: Artist
        if (normArtist.isNotEmpty()) {
            if (normArtist == normQuery || normArtist.startsWith(normQuery) || artistTokens.any { it.startsWith(normQuery) }) {
                return SearchRank(tier = 5, matchLength = normArtist.length)
            }
            if (normArtist.contains(normQuery)) {
                return SearchRank(tier = 5, matchLength = normArtist.length)
            }
            if (queryTokens.size > 1) {
                val combinedTokens = artistTokens + primaryTokens
                val combinedAlt = primaryTokens + artistTokens
                if (matchOrderedTokens(queryTokens, combinedTokens) || matchOrderedTokens(queryTokens, combinedAlt)) {
                    return SearchRank(tier = 5, matchLength = normArtist.length + normPrimary.length)
                }
            }
        }

        // Tier 6: Secondary Match: Other metadata
        for (normField in otherNormalizedFields) {
            if (normField.isEmpty()) continue
            val fieldTokens = tokenizeNormalizedText(normField)

            if (normField == normQuery || normField.startsWith(normQuery) || fieldTokens.any { it.startsWith(normQuery) }) {
                return SearchRank(tier = 6, matchLength = normField.length)
            }
            if (normField.contains(normQuery)) {
                return SearchRank(tier = 6, matchLength = normField.length)
            }
            if (queryTokens.size > 1 && matchOrderedTokens(queryTokens, fieldTokens)) {
                return SearchRank(tier = 6, matchLength = normField.length)
            }
        }

        // Multi-field token match
        if (queryTokens.isNotEmpty()) {
            val allTokens = mutableListOf<String>()
            allTokens.addAll(primaryTokens)
            allTokens.addAll(artistTokens)
            for (f in otherNormalizedFields) {
                allTokens.addAll(tokenizeNormalizedText(f))
            }
            val allQueryTokensMatched = queryTokens.all { qToken ->
                allTokens.any { tToken -> tToken.startsWith(qToken) || tToken.contains(qToken) }
            }
            if (allQueryTokensMatched) {
                return SearchRank(tier = 6, matchLength = normPrimary.length)
            }
        }

        // Transliteration folding + space-stripped compound fallback
        val foldedQuery = foldTransliteration(normQuery)
        val foldedQueryTokens = tokenizeNormalizedText(foldedQuery)
        val compactQuery = foldedQuery.replace(" ", "")

        if (normPrimary.isNotEmpty() && matchesFoldedField(foldedQuery, foldedQueryTokens, compactQuery, normPrimary)) {
            return SearchRank(tier = 4, matchLength = normPrimary.length)
        }
        if (normArtist.isNotEmpty() && matchesFoldedField(foldedQuery, foldedQueryTokens, compactQuery, normArtist)) {
            return SearchRank(tier = 5, matchLength = normArtist.length)
        }
        for (normField in otherNormalizedFields) {
            if (normField.isNotEmpty() && matchesFoldedField(foldedQuery, foldedQueryTokens, compactQuery, normField)) {
                return SearchRank(tier = 6, matchLength = normField.length)
            }
        }

        // Bounded Levenshtein fuzzy fallback (queries >= 4 chars)
        if (normQuery.length >= 4 && queryTokens.any { it.length >= 4 }) {
            if (normPrimary.isNotEmpty() && matchesFuzzyTokens(foldedQueryTokens, primaryTokens, normPrimary)) {
                return SearchRank(tier = 7, matchLength = normPrimary.length)
            }
            if (normArtist.isNotEmpty() && matchesFuzzyTokens(foldedQueryTokens, artistTokens, normArtist)) {
                return SearchRank(tier = 7, matchLength = normArtist.length)
            }
            val combinedTokens = primaryTokens + artistTokens
            if (combinedTokens.isNotEmpty() && matchesFuzzyTokens(foldedQueryTokens, combinedTokens, "")) {
                return SearchRank(tier = 7, matchLength = normPrimary.length)
            }
        }

        return null
    }

    private fun matchesFoldedField(
        foldedQuery: String,
        foldedQueryTokens: List<String>,
        compactQuery: String,
        normField: String
    ): Boolean {
        val foldedField = foldTransliteration(normField)
        val foldedFieldTokens = tokenizeNormalizedText(foldedField)
        val compactField = foldedField.replace(" ", "")

        if (foldedField == foldedQuery || (compactQuery.length >= 3 && compactField == compactQuery)) {
            return true
        }
        if (foldedField.startsWith(foldedQuery) || foldedFieldTokens.any { it.startsWith(foldedQuery) }) {
            return true
        }
        if (compactQuery.length >= 4 && (compactField.startsWith(compactQuery) || compactField.contains(compactQuery))) {
            return true
        }
        if (foldedQueryTokens.size > 1 && foldedFieldTokens.size >= foldedQueryTokens.size) {
            if (matchOrderedTokens(foldedQueryTokens, foldedFieldTokens)) {
                return true
            }
        }
        return foldedField.contains(foldedQuery)
    }

    private fun matchesFuzzyTokens(
        foldedQueryTokens: List<String>,
        targetTokens: List<String>,
        normField: String
    ): Boolean {
        if (foldedQueryTokens.isEmpty() || targetTokens.isEmpty()) return false
        val foldedTargetTokens = targetTokens.map { foldTransliteration(it) }

        if (foldedQueryTokens.size == 1 && normField.isNotEmpty()) {
            val fq = foldedQueryTokens[0]
            val compactField = foldTransliteration(normField).replace(" ", "")
            val maxDistWhole = maxFuzzyEditDistance(fq.length)
            if (maxDistWhole > 0 && boundedLevenshtein(fq, compactField, maxDistWhole) <= maxDistWhole) {
                return true
            }
        }

        return foldedQueryTokens.all { fq ->
            val maxDist = maxFuzzyEditDistance(fq.length)
            if (maxDist == 0) {
                foldedTargetTokens.any { it.startsWith(fq) || it.contains(fq) }
            } else {
                foldedTargetTokens.any { ft ->
                    ft.startsWith(fq) || boundedLevenshtein(fq, ft, maxDist) <= maxDist
                }
            }
        }
    }

    /**
     * Evaluates match tier for a query against a primary text and secondary metadata.
     * Tier 1: Exact match on primary text
     * Tier 2: Word prefix match on primary text
     * Tier 3: Ordered token match on primary text
     * Tier 4: Contiguous substring match on primary text
     * Tier 5: Secondary match: Artist
     * Tier 6: Secondary match: Other metadata (album, description, curator, folder, path)
     */
    fun rankMatch(
        query: String,
        primaryText: String?,
        secondaryFields: SecondarySearchFields = SecondarySearchFields()
    ): SearchRank? {
        val normQuery = normalizeSearchText(query)
        if (normQuery.isEmpty()) {
            return SearchRank(tier = 0, matchLength = 0)
        }

        val queryTokens = tokenizeNormalizedText(normQuery)
        val normPrimary = normalizeSearchText(primaryText)
        val primaryTokens = tokenizeNormalizedText(normPrimary)

        val artistText = secondaryFields.artist ?: ""
        val normArtist = normalizeSearchText(artistText)
        val artistTokens = tokenizeNormalizedText(normArtist)

        val otherFields = listOfNotNull(
            secondaryFields.album,
            secondaryFields.description,
            secondaryFields.curator,
            secondaryFields.owner,
            secondaryFields.folder,
            secondaryFields.path,
            secondaryFields.keyword
        ).map { normalizeSearchText(it) }

        return rankMatchNormalized(
            normQuery = normQuery,
            queryTokens = queryTokens,
            normPrimary = normPrimary,
            primaryTokens = primaryTokens,
            normArtist = normArtist,
            artistTokens = artistTokens,
            otherNormalizedFields = otherFields
        )
    }

    /**
     * Deterministic tie-breaker comparator.
     */
    fun compareSearchResults(
        tierA: Int, titleA: String, idA: String,
        tierB: Int, titleB: String, idB: String,
        normQuery: String
    ): Int {
        if (tierA != tierB) return tierA.compareTo(tierB)

        val normA = normalizeSearchText(titleA)
        val normB = normalizeSearchText(titleB)

        val lenDiffA = abs(normA.length - normQuery.length)
        val lenDiffB = abs(normB.length - normQuery.length)
        if (lenDiffA != lenDiffB) return lenDiffA.compareTo(lenDiffB)

        val titleCmp = normA.compareTo(normB)
        if (titleCmp != 0) return titleCmp

        return idA.compareTo(idB)
    }

    fun matchIndividualLetters(query: String, vararg fields: String?): Boolean {
        if (query.isBlank()) return true
        val validFields = fields.filterNotNull().filter { it.isNotBlank() }
        if (validFields.isEmpty()) return false

        val primary = validFields[0]
        val secondary = SecondarySearchFields(
            artist = validFields.getOrNull(1),
            album = validFields.getOrNull(2),
            description = validFields.getOrNull(3),
            curator = validFields.getOrNull(4),
            owner = validFields.getOrNull(5)
        )

        val result = rankMatch(query, primary, secondary)
        if (result != null) return true

        for (i in 1 until validFields.size) {
            val altResult = rankMatch(query, validFields[i], SecondarySearchFields(artist = primary))
            if (altResult != null) return true
        }

        return false
    }
}
