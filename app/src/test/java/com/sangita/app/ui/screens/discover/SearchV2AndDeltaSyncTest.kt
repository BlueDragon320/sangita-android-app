package com.sangita.app.ui.screens.discover

import android.content.Context
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.sangita.app.data.local.dao.FavoriteDao
import com.sangita.app.data.local.dao.LyricsDao
import com.sangita.app.data.local.dao.PlaylistDao
import com.sangita.app.data.local.dao.SyncQueueDao
import com.sangita.app.data.local.dao.TrackDao
import com.sangita.app.data.local.database.SangitaDatabase
import com.sangita.app.data.local.entity.CatalogTrackEntity
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.local.storage.LocalStorageManager
import com.sangita.app.data.remote.api.NetworkClient
import com.sangita.app.data.remote.api.SangitaApiService
import com.sangita.app.data.remote.dto.ArtistDto
import com.sangita.app.data.remote.dto.CatalogDeltaResponseDto
import com.sangita.app.data.remote.dto.CatalogTrackDto
import com.sangita.app.data.remote.dto.LyricsSearchMatchDto
import com.sangita.app.data.remote.dto.UnifiedSearchResponseDto
import com.sangita.app.data.remote.dto.UnifiedSearchTrackDto
import com.sangita.app.data.repository.MusicRepositoryImpl
import com.sangita.app.domain.model.DownloadStatus
import com.sangita.app.domain.model.LyricsSearchMatch
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.search.SearchEngine
import com.sangita.app.player.PlaybackController
import com.sangita.app.sync.NetworkConnectivityObserver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class SearchV2AndDeltaSyncTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `SearchEngine supports transliteration folding, compound space-stripped, and bounded Levenshtein`() {
        // Transliteration folding: aa->a, ee->i, oo->u, ph->f, kh->k, gh->g, sh->s
        assertNotNull(SearchEngine.rankMatch("kaala", "Kala Chashma"))
        assertNotNull(SearchEngine.rankMatch("geet", "Git Govind"))
        assertNotNull(SearchEngine.rankMatch("phool", "Ful Aur Kaante"))
        assertNotNull(SearchEngine.rankMatch("shaan", "Sanam Re"))

        // Space-stripped compound variant
        assertNotNull(SearchEngine.rankMatch("tumhiho", "Tum Hi Ho"))

        // Bounded Levenshtein: <= 1 edit for 4-6 chars, <= 2 edits for 7+ chars
        assertNotNull(SearchEngine.rankMatch("kesariya", "Kesaria"))
        assertNotNull(SearchEngine.rankMatch("karmma", "Karma"))
        assertNotNull(SearchEngine.rankMatch("radihead", "Radiohead"))

        // Short < 4 char typo or excessive edit distance / anagram must still be rejected
        assertNull(SearchEngine.rankMatch("krm", "Karma"))
        assertNull(SearchEngine.rankMatch("ghilt", "Lights"))
        assertNull(SearchEngine.rankMatch("rmak", "Karma"))
    }

    @Test
    fun `refreshCatalogTracks uses V2 delta sync, handles 304 Not Modified, and applies removals`() = runTest {
        mockkStatic("androidx.room.RoomDatabaseKt")
        try {
            coEvery { any<RoomDatabase>().withTransaction(any<suspend () -> Any?>()) } coAnswers {
                val block = secondArg<suspend () -> Any?>()
                block()
            }

            val prefs = UserPreferences(null)
            prefs.setServerUrl("https://music.sangita.test")
            prefs.setUsername("alice")
            val accountKey = prefs.getAccountKey()

            val catalogStore = mutableListOf<CatalogTrackEntity>()
            val trackDao = mockk<TrackDao>(relaxed = true)
            coEvery { trackDao.clearCatalogTracksForAccount(any()) } answers {
                val acc = firstArg<String>()
                catalogStore.removeAll { it.accountKey == acc }
            }
            coEvery { trackDao.deleteCatalogTracksByIds(any(), any()) } answers {
                val acc = firstArg<String>()
                val ids = secondArg<List<String>>().toSet()
                catalogStore.removeAll { it.accountKey == acc && it.trackId in ids }
            }
            coEvery { trackDao.insertOrReplaceCatalogTracks(any()) } answers {
                val items = firstArg<List<CatalogTrackEntity>>()
                catalogStore.removeAll { ex -> items.any { it.accountKey == ex.accountKey && it.trackId == ex.trackId } }
                catalogStore.addAll(items)
            }
            every { trackDao.observeCatalogTracksForAccount(any()) } answers {
                val acc = firstArg<String>()
                flow { emit(catalogStore.filter { it.accountKey == acc }) }
            }
            every { trackDao.observeTracksForAccount(any()) } returns flowOf(emptyList())
            every { trackDao.observeDownloadedTracksForAccount(any()) } returns flowOf(emptyList())

            val api = mockk<SangitaApiService>(relaxed = true)
            val networkClient = spyk(NetworkClient(prefs))
            every { networkClient.createApiService(any()) } returns api
            every { networkClient.createApiService() } returns api

            val repo = MusicRepositoryImpl(
                context = mockk<Context>(relaxed = true),
                database = mockk<SangitaDatabase>(relaxed = true),
                trackDao = trackDao,
                playlistDao = mockk<PlaylistDao>(relaxed = true),
                favoriteDao = mockk<FavoriteDao>(relaxed = true),
                syncQueueDao = mockk<SyncQueueDao>(relaxed = true),
                localStorageManager = mockk<LocalStorageManager>(relaxed = true),
                userPreferences = prefs,
                networkClient = networkClient
            )

            // 1. Initial full sync
            coEvery { api.getCatalogTracksV2(sinceVersion = null, ifNoneMatch = null) } returns Response.success(
                CatalogDeltaResponseDto(
                    catalogVersion = 10L,
                    fullSync = true,
                    tracks = listOf(
                        CatalogTrackDto(trackPath = "Hindi/SongA.mp3", title = "Song A", artist = "Artist A"),
                        CatalogTrackDto(trackPath = "Hindi/SongB.mp3", title = "Song B", artist = "Artist B")
                    )
                ),
                Headers.headersOf("ETag", "\"v10\"")
            )

            assertTrue(repo.refreshCatalogTracks().isSuccess)
            assertEquals(10L, prefs.getCatalogVersion(accountKey))
            assertEquals("\"v10\"", prefs.getCatalogEtag(accountKey))
            assertEquals(2, catalogStore.size)

            // 2. 304 Not Modified -> zero-work success
            coEvery { api.getCatalogTracksV2(sinceVersion = 10L, ifNoneMatch = "\"v10\"") } returns Response.error(
                "".toResponseBody("application/json".toMediaType()),
                okhttp3.Response.Builder()
                    .code(304)
                    .message("Not Modified")
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .request(okhttp3.Request.Builder().url("https://music.sangita.test/api/v2/catalog/tracks").build())
                    .build()
            )
            assertTrue(repo.refreshCatalogTracks().isSuccess)
            coVerify(exactly = 1) { trackDao.clearCatalogTracksForAccount(accountKey) }

            // 3. Delta update: add Song C, remove Song A
            coEvery { api.getCatalogTracksV2(sinceVersion = 10L, ifNoneMatch = "\"v10\"") } returns Response.success(
                CatalogDeltaResponseDto(
                    catalogVersion = 11L,
                    fullSync = false,
                    tracks = listOf(
                        CatalogTrackDto(trackPath = "Hindi/SongC.mp3", title = "Song C", artist = "Artist C")
                    ),
                    removedIds = listOf("Hindi/SongA.mp3")
                ),
                Headers.headersOf("ETag", "\"v11\"")
            )
            assertTrue(repo.refreshCatalogTracks().isSuccess)
            assertEquals(11L, prefs.getCatalogVersion(accountKey))
            assertEquals(setOf("Hindi/SongB.mp3", "Hindi/SongC.mp3"), catalogStore.map { it.trackId }.toSet())
        } finally {
            unmockkStatic("androidx.room.RoomDatabaseKt")
        }
    }

    @Test
    fun `DiscoverViewModel merges remote V2 search, applies filter chips, stores recent history, and jumps 2s before lyrics match`() = runTest {
        val prefs = UserPreferences(null)
        prefs.setServerUrl("https://music.sangita.test")
        prefs.setUsername("alice")

        val musicRepo = mockk<MusicRepository>(relaxed = true)
        val playbackController = mockk<PlaybackController>(relaxed = true)
        val connectivity = mockk<NetworkConnectivityObserver>(relaxed = true)

        every { connectivity.isOnline } returns true
        every { playbackController.playbackState } returns MutableStateFlow(com.sangita.app.domain.model.PlaybackState())

        val downloadedTrack = Track(
            id = "Hindi/Kesariya.mp3",
            title = "Kesariya",
            artist = "Arijit Singh",
            playlist = "Hindi",
            isDownloaded = true,
            downloadStatus = DownloadStatus.COMPLETED,
            isFavorite = true
        )
        val streamOnlyTrack = Track(
            id = "Rock/Creep.mp3",
            title = "Creep",
            artist = "Radiohead",
            playlist = "Rock",
            isDownloaded = false,
            isFavorite = false
        )

        coEvery { musicRepo.refreshCatalogTracks() } returns Result.success(Unit)
        coEvery { musicRepo.getArtistsList() } returns Result.success(
            listOf(
                ArtistDto(id = "a1", name = "Arijit Singh", trackCount = 1),
                ArtistDto(id = "a2", name = "Radiohead", trackCount = 1)
            )
        )
        coEvery { musicRepo.getFolderPlaylists() } returns Result.success(emptyList())
        coEvery { musicRepo.getCommunityPlaylists() } returns Result.success(emptyList())
        every { musicRepo.observeCatalogTracks() } returns flowOf(listOf(downloadedTrack, streamOnlyTrack))
        every { musicRepo.observeFavorites() } returns flowOf(listOf(downloadedTrack))
        coEvery { musicRepo.getTrackIdsWithCachedLyrics() } returns setOf("Hindi/Kesariya.mp3")
        coEvery { musicRepo.searchCatalogTracksFts(any()) } returns emptyList()
        coEvery { musicRepo.searchLyricsFts(any()) } returns emptyList()
        val searchPayloadJson = """
            {
              "query": "kesariya",
              "tracks": [
                {
                  "track_path": "Hindi/RemoteSong.mp3",
                  "title": "Kesariya Remix",
                  "artist": "Arijit Singh",
                  "plays": 17
                }
              ],
              "lyrics": [
                {
                  "track_id": "Hindi/Kesariya.mp3",
                  "track_path": "Hindi/Kesariya.mp3",
                  "title": "Kesariya",
                  "artist": "Arijit Singh",
                  "line_text": "Kesariya tera ishq hai piya",
                  "start_ms": 45000
                }
              ]
            }
        """.trimIndent()
        val parsedSearch = NetworkClient(prefs).json.decodeFromString(
            UnifiedSearchResponseDto.serializer(),
            searchPayloadJson
        )
        assertEquals(17, parsedSearch.tracks[0].playCount)

        coEvery { musicRepo.searchRemoteV2(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns parsedSearch

        val vm = DiscoverViewModel(
            musicRepository = musicRepo,
            playbackController = playbackController,
            userPreferences = prefs,
            connectivityObserver = connectivity,
            defaultDispatcher = testDispatcher
        )
        advanceUntilIdle()

        // Search merges local + remote tracks and lyrics matches
        vm.onSearchQueryChange("kesariya")
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(2, state.tracks.size)
        assertEquals(1, state.lyricsMatches.size)
        assertEquals(45000L, state.lyricsMatches[0].startMs)

        // Filter chip: Downloaded Only excludes remote non-downloaded track
        vm.toggleDownloadedOnly()
        advanceUntilIdle()
        assertEquals(listOf("Hindi/Kesariya.mp3"), vm.uiState.value.tracks.map { it.id })

        // Playing a lyrics match starts playback 2000ms before startMs
        val match = vm.uiState.value.lyricsMatches.first()
        vm.playLyricsMatch(match)
        advanceUntilIdle()

        verify {
            playbackController.setSourceContext(PlaybackController.SOURCE_SEARCH)
            playbackController.playTrack(
                match { it.id == "Hindi/Kesariya.mp3" },
                any(),
                startPositionMs = 43000L
            )
        }

        // Recent search history persisted and clearable
        assertTrue(vm.uiState.value.recentSearches.contains("kesariya"))
        vm.clearRecentSearches()
        assertTrue(vm.uiState.value.recentSearches.isEmpty())

        // Artist filter sends artist name (not numeric ID) to searchRemoteV2
        vm.toggleDownloadedOnly()
        vm.selectArtistFilter("Arijit Singh")
        advanceUntilIdle()
        coVerify {
            musicRepo.searchRemoteV2(
                query = "kesariya",
                types = any(),
                artist = "Arijit Singh",
                format = any(),
                hasLyrics = any(),
                unplayed = any(),
                favorites = any(),
                sort = any(),
                limit = any(),
                offset = any()
            )
        }
    }
}
