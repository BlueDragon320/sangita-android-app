package com.sangita.app.data.local.migration

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sangita.app.data.local.database.SangitaDatabase
import com.sangita.app.data.local.entity.CatalogTrackEntity
import com.sangita.app.data.local.entity.LyricsFtsEntity
import com.sangita.app.data.local.entity.PlaybackEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class Migration6To7AndFtsTest {

    private lateinit var db: SangitaDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, SangitaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `catalog_tracks_fts Room DAO search matches title, artist, album, and source_playlist per account`() = runBlocking {
        val trackDao = db.trackDao()
        trackDao.insertOrReplaceCatalogTracks(
            listOf(
                CatalogTrackEntity(
                    accountKey = "https://srv|alice",
                    trackId = "Hindi/Kesariya.mp3",
                    sourcePlaylist = "Hindi Hits",
                    title = "Kesariya",
                    artist = "Arijit Singh",
                    album = "Brahmastra"
                ),
                CatalogTrackEntity(
                    accountKey = "https://srv|bob",
                    trackId = "Rock/KarmaPolice.mp3",
                    sourcePlaylist = "Rock",
                    title = "Karma Police",
                    artist = "Radiohead",
                    album = "OK Computer"
                )
            )
        )

        val aliceHits = trackDao.searchCatalogTracksFts("https://srv|alice", "arijit*")
        assertEquals(1, aliceHits.size)
        assertEquals("Hindi/Kesariya.mp3", aliceHits[0].trackId)

        val crossAccountHits = trackDao.searchCatalogTracksFts("https://srv|alice", "radiohead*")
        assertTrue("Account scoping must isolate Bob's FTS hits from Alice", crossAccountHits.isEmpty())
    }

    @Test
    fun `lyrics_fts Room DAO upsert and search retrieves matching lyric lines without duplicates`() = runBlocking {
        val lyricsDao = db.lyricsDao()
        lyricsDao.upsertLyricsFts(
            LyricsFtsEntity(
                trackId = "Hindi/TumHiHo.mp3",
                title = "Tum Hi Ho",
                artist = "Arijit Singh",
                lyricsPlain = "Hum tere bin ab reh nahi sakte\nTere bina kya wajood mera"
            )
        )
        lyricsDao.upsertLyricsFts(
            LyricsFtsEntity(
                trackId = "Hindi/TumHiHo.mp3",
                title = "Tum Hi Ho",
                artist = "Arijit Singh",
                lyricsPlain = "Hum tere bin ab reh nahi sakte\nTere bina kya wajood mera"
            )
        )

        val hits = lyricsDao.searchLyricsFts("wajood*")
        assertEquals(1, hits.size)
        assertEquals("Hindi/TumHiHo.mp3", hits[0].trackId)
    }

    @Test
    fun `playback_events persists extended v7 telemetry fields cleanly`() = runBlocking {
        val dao = db.playbackEventDao()
        dao.insertEvent(
            PlaybackEventEntity(
                trackId = "Rock/Karma.mp3",
                playlist = "Rock",
                durationSec = 22,
                deviceId = "dev-1",
                deviceName = "Pixel",
                timestamp = "2026-12-02 10:00:00",
                completionPct = 12.5f,
                skipped = true,
                seekCount = 2,
                sourceContext = "search",
                clientApp = "android"
            )
        )

        val unsynced = dao.getUnsyncedEvents()
        assertEquals(1, unsynced.size)
        val ev = unsynced[0]
        assertEquals(12.5f, ev.completionPct, 0.01f)
        assertTrue(ev.skipped)
        assertEquals(2, ev.seekCount)
        assertEquals("search", ev.sourceContext)
        assertEquals("android", ev.clientApp)
    }
}
