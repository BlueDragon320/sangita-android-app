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

        return null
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
