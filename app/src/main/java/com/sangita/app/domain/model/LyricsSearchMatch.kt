package com.sangita.app.domain.model

/**
 * Represents a lyric-line search match with timestamp offset for jump-to-line playback.
 */
data class LyricsSearchMatch(
    val trackId: String,
    val title: String,
    val artist: String,
    val snippet: String,
    val startMs: Long = 0L,
    val track: Track? = null
)
