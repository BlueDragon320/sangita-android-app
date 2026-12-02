package com.sangita.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4

/**
 * FTS4 virtual table backed by [CatalogTrackEntity] for instant off-thread local catalog search.
 */
@Fts4(contentEntity = CatalogTrackEntity::class)
@Entity(tableName = "catalog_tracks_fts")
data class CatalogTrackFtsEntity(
    @ColumnInfo(name = "title")
    val title: String,

    @ColumnInfo(name = "artist")
    val artist: String,

    @ColumnInfo(name = "album")
    val album: String,

    @ColumnInfo(name = "source_playlist")
    val sourcePlaylist: String
)
