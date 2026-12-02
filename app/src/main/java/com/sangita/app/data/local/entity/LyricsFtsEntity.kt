package com.sangita.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4

/**
 * Standalone FTS4 virtual table indexing cached plain-text lyrics for fast "Search by Line".
 */
@Fts4
@Entity(tableName = "lyrics_fts")
data class LyricsFtsEntity(
    @ColumnInfo(name = "track_id")
    val trackId: String,

    @ColumnInfo(name = "title")
    val title: String = "",

    @ColumnInfo(name = "artist")
    val artist: String = "",

    @ColumnInfo(name = "lyrics_plain")
    val lyricsPlain: String
)
