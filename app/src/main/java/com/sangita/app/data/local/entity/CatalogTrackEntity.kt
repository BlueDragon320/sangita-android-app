package com.sangita.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import com.sangita.app.domain.model.DownloadStatus
import com.sangita.app.domain.model.Track

@Entity(
    tableName = "catalog_tracks",
    primaryKeys = ["account_key", "track_id"],
    indices = [
        Index(value = ["account_key"])
    ]
)
data class CatalogTrackEntity(
    @ColumnInfo(name = "account_key")
    val accountKey: String,

    @ColumnInfo(name = "track_id")
    val trackId: String,

    @ColumnInfo(name = "source_playlist")
    val sourcePlaylist: String = "Library",

    @ColumnInfo(name = "title")
    val title: String,

    @ColumnInfo(name = "artist")
    val artist: String = "Unknown Artist",

    @ColumnInfo(name = "album", defaultValue = "''")
    val album: String = "",

    @ColumnInfo(name = "duration_seconds")
    val durationSeconds: Double? = null,

    @ColumnInfo(name = "remote_url")
    val remoteUrl: String = ""
) {
    fun toDomain(existingTrack: TrackEntity? = null): Track = Track(
        id = trackId,
        title = title,
        artist = artist,
        playlist = sourcePlaylist,
        durationSeconds = durationSeconds ?: existingTrack?.durationSeconds,
        remoteUrl = remoteUrl,
        localFilePath = existingTrack?.localFilePath,
        isDownloaded = existingTrack?.isDownloaded ?: false,
        downloadStatus = existingTrack?.downloadStatus ?: DownloadStatus.IDLE,
        downloadProgress = existingTrack?.downloadProgress ?: 0,
        fileSizeBytes = existingTrack?.fileSizeBytes ?: 0L,
        isFavorite = existingTrack?.isFavorite ?: false,
        album = album.ifBlank { existingTrack?.album.orEmpty() },
        isAvailable = true
    )
}
