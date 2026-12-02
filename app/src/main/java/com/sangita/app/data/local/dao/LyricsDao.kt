package com.sangita.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.sangita.app.data.local.entity.LyricsCacheEntity
import com.sangita.app.data.local.entity.LyricsFtsEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LyricsDao {
    @Query("SELECT * FROM lyrics_cache WHERE track_id = :trackId LIMIT 1")
    fun observeLyrics(trackId: String): Flow<LyricsCacheEntity?>

    @Query("SELECT * FROM lyrics_cache WHERE track_id = :trackId LIMIT 1")
    suspend fun getLyrics(trackId: String): LyricsCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLyrics(lyrics: LyricsCacheEntity)

    @Query("DELETE FROM lyrics_cache WHERE track_id = :trackId")
    suspend fun deleteLyrics(trackId: String)

    @Query("SELECT * FROM lyrics_fts WHERE lyrics_fts MATCH :ftsQuery")
    suspend fun searchLyricsFts(ftsQuery: String): List<LyricsFtsEntity>

    @Insert
    suspend fun insertLyricsFts(entity: LyricsFtsEntity)

    @Query("DELETE FROM lyrics_fts WHERE track_id = :trackId")
    suspend fun deleteLyricsFts(trackId: String)

    @Transaction
    suspend fun upsertLyricsFts(entity: LyricsFtsEntity) {
        deleteLyricsFts(entity.trackId)
        insertLyricsFts(entity)
    }

    @Query("SELECT track_id FROM lyrics_cache WHERE has_lyrics = 1")
    suspend fun getTrackIdsWithLyrics(): List<String>
}
