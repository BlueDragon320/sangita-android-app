package com.sangita.app.ui.screens.discover

import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.dto.ArtistDto
import com.sangita.app.domain.model.Playlist
import com.sangita.app.domain.model.PlaylistKind
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.PlaylistBookmarkStatus
import com.sangita.app.domain.search.SearchEngine
import com.sangita.app.domain.search.SecondarySearchFields
import com.sangita.app.player.PlaybackController
import com.sangita.app.sync.NetworkConnectivityObserver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val musicRepository: MusicRepository = mockk(relaxed = true)
    private val playbackController: PlaybackController = mockk(relaxed = true)
    private val connectivityObserver: NetworkConnectivityObserver = mockk(relaxed = true)

    private val testArtists = listOf(
        ArtistDto(id = "artist_1", name = "Radiohead", trackCount = 12),
        ArtistDto(id = "artist_2", name = "Pink Floyd", trackCount = 20)
    )

    private val testFolderPlaylists = listOf(
        Playlist(
            id = "folder_1",
            title = "Rock Classics",
            kind = PlaylistKind.FOLDER,
            trackCount = 15
        )
    )

    private val testCommunityPlaylists = listOf(
        Playlist(
            id = "comm_1",
            title = "Chill Evening",
            kind = PlaylistKind.PUBLIC,
            owner = "alice",
            visibility = "public",
            trackCount = 8
        )
    )

    private val testTracks = listOf(
        Track(
            id = "track_1",
            title = "Karma Police",
            artist = "Radiohead",
            album = "OK Computer",
            playlist = "Rock Classics"
        ),
        Track(
            id = "track_2",
            title = "Comfortably Numb",
            artist = "Pink Floyd",
            album = "The Wall",
            playlist = "Rock Classics"
        ),
        Track(
            id = "track_kannada",
            title = "ಕನ್ನಡ ಭಾವಗೀತೆಗಳು",
            artist = "ಸಿ. ಅಶ್ವತ್",
            album = "ಭಾವಗೀತೆ",
            playlist = "Kannada Classics",
            isDownloaded = true,
            downloadStatus = com.sangita.app.domain.model.DownloadStatus.COMPLETED
        ),
        Track(
            id = "track_beyonce",
            title = "Halo",
            artist = "Beyoncé",
            album = "I Am... Sasha Fierce",
            playlist = "Pop Hits"
        )
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        every { connectivityObserver.isOnline } returns true
        every { playbackController.playbackState } returns MutableStateFlow(com.sangita.app.domain.model.PlaybackState())

        coEvery { musicRepository.refreshCatalogTracks() } returns Result.success(Unit)
        coEvery { musicRepository.getArtistsList() } returns Result.success(testArtists)
        coEvery { musicRepository.getFolderPlaylists() } returns Result.success(testFolderPlaylists)
        coEvery { musicRepository.getCommunityPlaylists() } returns Result.success(testCommunityPlaylists)
        every { musicRepository.observeAllTracks() } returns flowOf(testTracks)
        every { musicRepository.observeCatalogTracks() } returns flowOf(testTracks)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel() = DiscoverViewModel(
        musicRepository = musicRepository,
        playbackController = playbackController,
        connectivityObserver = connectivityObserver,
        defaultDispatcher = testDispatcher
    )

    @Test
    fun `initial state triggers refresh and loads artists and playlists successfully`() = runTest {
        val viewModel = createViewModel()

        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertNull(state.errorMessage)
        assertFalse(state.isOffline)
        assertEquals(2, state.artists.size)
        assertEquals("Radiohead", state.artists[0].name)
        assertEquals(1, state.folderPlaylists.size)
        assertEquals("Rock Classics", state.folderPlaylists[0].title)
        assertEquals(1, state.communityPlaylists.size)
        assertEquals("Chill Evening", state.communityPlaylists[0].title)
    }

    @Test
    fun `onSearchQueryChange filters artists by name`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("Radio")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("Radio", state.searchQuery)
        assertEquals(1, state.artists.size)
        assertEquals("Radiohead", state.artists[0].name)
    }

    @Test
    fun `onSearchQueryChange filters folder playlists and community playlists`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // Filter for "Classics" matching folder playlist
        viewModel.onSearchQueryChange("Classics")
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.folderPlaylists.size)
        assertEquals(0, viewModel.uiState.value.communityPlaylists.size)

        // Filter for "alice" matching community playlist owner
        viewModel.onSearchQueryChange("alice")
        advanceUntilIdle()
        assertEquals(0, viewModel.uiState.value.folderPlaylists.size)
        assertEquals(1, viewModel.uiState.value.communityPlaylists.size)
    }

    @Test
    fun `search with no matches produces empty lists`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("nonexistent_query_xyz")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.artists.isEmpty())
        assertTrue(state.folderPlaylists.isEmpty())
        assertTrue(state.communityPlaylists.isEmpty())
    }

    @Test
    fun `refresh handles repository errors when all fail`() = runTest {
        coEvery { musicRepository.getArtistsList() } returns Result.failure(IOException("Server error"))
        coEvery { musicRepository.getArtists() } returns flowOf(emptyList())
        coEvery { musicRepository.getFolderPlaylists() } returns Result.failure(IOException("Server error"))
        coEvery { musicRepository.getCommunityPlaylists() } returns Result.failure(IOException("Server error"))
        coEvery { musicRepository.observePlaylists() } returns flowOf(emptyList())

        val viewModel = createViewModel()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertNotNull(state.errorMessage)
        assertTrue(state.artists.isEmpty())
        assertTrue(state.folderPlaylists.isEmpty())
        assertTrue(state.communityPlaylists.isEmpty())
    }

    @Test
    fun `playPlaylist calls playbackController with tracks in playlist`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        val testTracks = listOf(
            Track(id = "track_1", title = "Karma Police", artist = "Radiohead", playlist = "Rock Classics")
        )
        val playlistWithTracks = testFolderPlaylists[0].copy(tracks = testTracks)

        viewModel.playPlaylist(playlistWithTracks)
        advanceUntilIdle()

        verify {
            playbackController.playTrack(testTracks[0], testTracks)
        }
    }

    @Test
    fun `playPlaylist fetches tracks from repository if playlist model tracks are empty`() = runTest {
        val testTracks = listOf(
            Track(id = "track_2", title = "Creep", artist = "Radiohead", playlist = "folder_1")
        )
        every { musicRepository.observeTracks("folder_1") } returns flowOf(testTracks)

        val viewModel = createViewModel()
        advanceUntilIdle()

        val emptyTracksPlaylist = testFolderPlaylists[0].copy(tracks = emptyList())
        viewModel.playPlaylist(emptyTracksPlaylist)
        advanceUntilIdle()

        verify {
            playbackController.playTrack(testTracks[0], testTracks)
        }
    }

    @Test
    fun `isOffline is set when connectivity observer reports offline and content is empty`() = runTest {
        every { connectivityObserver.isOnline } returns false
        coEvery { musicRepository.getArtistsList() } returns Result.failure(IOException("No network"))
        coEvery { musicRepository.getArtists() } returns flowOf(emptyList())
        coEvery { musicRepository.getFolderPlaylists() } returns Result.failure(IOException("No network"))
        coEvery { musicRepository.getCommunityPlaylists() } returns Result.failure(IOException("No network"))
        coEvery { musicRepository.observePlaylists() } returns flowOf(emptyList())

        val viewModel = createViewModel()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.isOffline)
    }

    @Test
    fun `onSearchQueryChange with exact substring matches song title and populates tracks`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("Karma")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals("Karma", state.searchQuery)
        assertEquals(1, state.tracks.size)
        assertEquals("Karma Police", state.tracks[0].title)
    }

    @Test
    fun `onSearchQueryChange with word prefix matches song and populates tracks`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // "karm" is a word prefix of "Karma"
        viewModel.onSearchQueryChange("karm")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.tracks.size)
        assertEquals("Karma Police", state.tracks[0].title)
    }

    @Test
    fun `onSearchQueryChange with anagram or scrambled letters rejects match`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // "rmak" contains characters of "karma" scrambled - arbitrary anagrams must NOT match
        viewModel.onSearchQueryChange("rmak")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.tracks.isEmpty())
    }

    @Test
    fun `onSearchQueryChange with token matching matches across multiple fields`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // "radio police": "radio" matches artist "Radiohead", "police" matches title "Karma Police"
        viewModel.onSearchQueryChange("radio police")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.tracks.size)
        assertEquals("Karma Police", state.tracks[0].title)

        // If one token does not match any field, whole query fails
        viewModel.onSearchQueryChange("radio nonexistent")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.tracks.isEmpty())
    }

    @Test
    fun `empty search state condition correctly respects song results`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // "Numb" only matches the song "Comfortably Numb", not any artist or playlist
        viewModel.onSearchQueryChange("Numb")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.artists.isEmpty())
        assertTrue(state.folderPlaylists.isEmpty())
        assertTrue(state.communityPlaylists.isEmpty())
        assertEquals(1, state.tracks.size)
        assertEquals("Comfortably Numb", state.tracks[0].title)

        // The empty search state condition in DiscoverScreen evaluates to false
        val isEmptySearchState = state.searchQuery.isNotBlank() &&
            state.artists.isEmpty() &&
            state.folderPlaylists.isEmpty() &&
            state.communityPlaylists.isEmpty() &&
            state.tracks.isEmpty()
        assertFalse(isEmptySearchState)
    }

    @Test
    fun `blank search query resets tracks to empty`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("Karma")
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.tracks.size)

        viewModel.onSearchQueryChange("")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.tracks.isEmpty())
    }

    @Test
    fun `playTrack delegates to playbackController with queue`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("Karma")
        advanceUntilIdle()

        val track = viewModel.uiState.value.tracks.first()
        viewModel.playTrack(track)
        advanceUntilIdle()

        verify {
            playbackController.playTrack(track, listOf(track))
        }
    }

    @Test
    fun `matchIndividualLetters adheres to ranking specification and rejects anagrams`() {
        // Blank query
        assertTrue(matchIndividualLetters("", "Radiohead"))
        assertTrue(matchIndividualLetters("   ", "Radiohead"))

        // Null/empty fields
        assertFalse(matchIndividualLetters("query", null, null))

        // a) Exact substring match (case-insensitive)
        assertTrue(matchIndividualLetters("Radio", "Radiohead"))
        assertTrue(matchIndividualLetters("head", "Radiohead"))
        assertTrue(matchIndividualLetters("dio", "Radiohead"))

        // b) Word prefix and ordered token match
        assertTrue(matchIndividualLetters("Radio", "Radiohead"))
        assertTrue(matchIndividualLetters("Karma", "Karma Police"))
        assertTrue(matchIndividualLetters("Karma Police", "Karma Police"))

        // c) Arbitrary anagram / letter rearrangement matches MUST be rejected
        assertFalse(matchIndividualLetters("headradio", "Radiohead"))
        assertFalse(matchIndividualLetters("plkrma", "Karma Police"))
        assertFalse(matchIndividualLetters("ghilt", "Blinding Lights"))

        // d) Token matching across fields
        assertTrue(matchIndividualLetters("radio police", "Karma Police", "Radiohead"))
        assertFalse(matchIndividualLetters("radio police queen", "Karma Police", "Radiohead"))
        // Token matching with separator/punctuation
        assertTrue(matchIndividualLetters("Radiohead - Karma Police", "Karma Police", "Radiohead"))
        assertTrue(matchIndividualLetters("Radiohead -", "Radiohead"))

        // e) Kannada Unicode script matching
        assertTrue(matchIndividualLetters("ಕನ್ನಡ", "ಕನ್ನಡ ಭಾವಗೀತೆಗಳು"))
        assertTrue(matchIndividualLetters("ಭಾವಗೀತೆಗಳು", "ಕನ್ನಡ ಭಾವಗೀತೆಗಳು"))

        // f) Latin diacritic accent normalization (Beyonce matches Beyoncé)
        assertTrue(matchIndividualLetters("Beyonce", "Beyoncé"))
        assertTrue(matchIndividualLetters("Beyoncé", "Beyonce"))

        // Non-matching query
        assertFalse(matchIndividualLetters("xyz123", "Karma Police", "Radiohead"))
    }

    @Test
    fun `search query Beyonce matches Beyonce artist with accent`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("Beyonce")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.tracks.size)
        assertEquals("Halo", state.tracks[0].title)
        assertEquals("Beyoncé", state.tracks[0].artist)
    }

    @Test
    fun `search ranking matches Latin diacritics bidirectionally`() {
        val rank1 = com.sangita.app.domain.search.SearchEngine.rankMatch(
            query = "Beyonce",
            primaryText = "Beyoncé"
        )
        assertNotNull(rank1)
        assertEquals(1, rank1!!.tier)

        val rank2 = com.sangita.app.domain.search.SearchEngine.rankMatch(
            query = "Beyoncé",
            primaryText = "Beyonce"
        )
        assertNotNull(rank2)
        assertEquals(1, rank2!!.tier)
    }

    @Test
    fun `Kannada title search and offline download badge preserved in search results`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.onSearchQueryChange("ಕನ್ನಡ")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.tracks.size)
        val track = state.tracks.first()
        assertEquals("ಕನ್ನಡ ಭಾವಗೀತೆಗಳು", track.title)
        assertTrue(track.isDownloaded)
        assertEquals(com.sangita.app.domain.model.DownloadStatus.COMPLETED, track.downloadStatus)
    }

    @Test
    fun `search ranking ranks exact title before word prefix and token matches`() {
        val rankExact = com.sangita.app.domain.search.SearchEngine.rankMatch("Karma", "Karma")
        val rankPrefix = com.sangita.app.domain.search.SearchEngine.rankMatch("Karma", "Karma Police")
        val rankTokens = com.sangita.app.domain.search.SearchEngine.rankMatch("Karma Police", "OK Computer - Karma Police 1997")
        val rankArtist = com.sangita.app.domain.search.SearchEngine.rankMatch(
            "Radiohead",
            "Karma Police",
            com.sangita.app.domain.search.SecondarySearchFields(artist = "Radiohead")
        )

        assertNotNull(rankExact)
        assertNotNull(rankPrefix)
        assertNotNull(rankTokens)
        assertNotNull(rankArtist)

        assertEquals(1, rankExact!!.tier)
        assertEquals(2, rankPrefix!!.tier)
        assertEquals(3, rankTokens!!.tier)
        assertEquals(5, rankArtist!!.tier)
    }

    @Test
    fun `search query matching artist and playlist populates both and songs underneath`() = runTest {
        val viewModel = createViewModel()
        advanceUntilIdle()

        // "Radio" matches artist "Radiohead" and track "Karma Police" by "Radiohead"
        viewModel.onSearchQueryChange("Radio")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        // Artists populated first
        assertEquals(1, state.artists.size)
        assertEquals("Radiohead", state.artists[0].name)

        // Tracks populated underneath
        assertEquals(1, state.tracks.size)
        assertEquals("Karma Police", state.tracks[0].title)

        // "Rock" matches folder playlist "Rock Classics" and tracks with playlist "Rock Classics" or albums
        viewModel.onSearchQueryChange("Rock")
        advanceUntilIdle()

        val rockState = viewModel.uiState.value
        assertEquals(1, rockState.folderPlaylists.size)
        assertEquals("Rock Classics", rockState.folderPlaylists[0].title)
    }

    @Test
    fun `empty library user populates Discover songs from refreshCatalogTracks on refresh`() = runTest {
        val catalogFlow = MutableStateFlow<List<Track>>(emptyList())
        val authorizedCatalogTracks = listOf(
            Track(
                id = "Catalog/FreshSong.mp3",
                title = "Fresh Song",
                artist = "Catalog Artist",
                playlist = "Catalog"
            )
        )
        coEvery { musicRepository.getArtistsList() } returns Result.success(emptyList())
        coEvery { musicRepository.getFolderPlaylists() } returns Result.success(emptyList())
        coEvery { musicRepository.getCommunityPlaylists() } returns Result.success(emptyList())
        every { musicRepository.observeAllTracks() } returns flowOf(emptyList())
        every { musicRepository.observeCatalogTracks() } returns catalogFlow
        coEvery { musicRepository.refreshCatalogTracks() } coAnswers {
            catalogFlow.value = authorizedCatalogTracks
            Result.success(Unit)
        }

        val viewModel = createViewModel()
        advanceUntilIdle()

        coVerify(exactly = 1) { musicRepository.refreshCatalogTracks() }

        viewModel.onSearchQueryChange("Fresh")
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(1, state.tracks.size)
        assertEquals("Catalog/FreshSong.mp3", state.tracks[0].id)
        assertEquals("Fresh Song", state.tracks[0].title)
    }

    @Test
    fun `toggleSavePlaylist reports offline pending sync and errors in userMessage`() = runTest {
        every { musicRepository.observeSavedPlaylistIds() } returns flowOf(emptySet())
        val playlist = testCommunityPlaylists[0]

        coEvery { musicRepository.savePlaylistToLibraryStatus(playlist.id) } returns Result.success(PlaylistBookmarkStatus.PENDING_SYNC)
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.toggleSavePlaylist(playlist)
        advanceUntilIdle()
        assertEquals("Saved \"Chill Evening\" locally (pending sync)", viewModel.uiState.value.userMessage)

        coEvery { musicRepository.savePlaylistToLibraryStatus(playlist.id) } returns Result.failure(IOException("Queue error"))
        viewModel.toggleSavePlaylist(playlist)
        advanceUntilIdle()
        assertEquals("Queue error", viewModel.uiState.value.userMessage)
    }

    @Test
    fun `search parity fixtures match expectedIds for all 9 cases`() = runTest {
        val fixtureText = DiscoverViewModelTest::class.java.classLoader
            ?.getResourceAsStream("search_parity_fixtures.json")
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("Missing search_parity_fixtures.json on test classpath")

        val root = Json.parseToJsonElement(fixtureText).jsonObject
        val catalogJson = root["catalog"]!!.jsonArray
        val casesJson = root["cases"]!!.jsonArray
        assertEquals(9, casesJson.size)

        data class FixtureTrack(
            val id: String,
            val path: String,
            val title: String,
            val artist: String,
            val album: String
        )

        val catalog = catalogJson.map { elem ->
            val obj = elem.jsonObject
            FixtureTrack(
                id = obj["id"]!!.jsonPrimitive.content,
                path = obj["path"]!!.jsonPrimitive.content,
                title = obj["title"]!!.jsonPrimitive.content,
                artist = obj["artist"]!!.jsonPrimitive.content,
                album = obj["album"]!!.jsonPrimitive.content
            )
        }

        val fixtureTracks = catalog.map {
            Track(
                id = it.id,
                title = it.title,
                artist = it.artist,
                album = it.album,
                playlist = it.path.substringBeforeLast('/', "")
            )
        }
        every { musicRepository.observeCatalogTracks() } returns flowOf(fixtureTracks)
        val viewModel = createViewModel()
        advanceUntilIdle()

        for (caseElem in casesJson) {
            val caseObj = caseElem.jsonObject
            val caseName = caseObj["name"]!!.jsonPrimitive.content
            val query = caseObj["query"]!!.jsonPrimitive.content
            val expectedIds = caseObj["expectedIds"]!!.jsonArray.map { it.jsonPrimitive.content }

            // 1. Direct SearchEngine parity check across all 9 cases (including empty query)
            val normQuery = SearchEngine.normalizeSearchText(query)
            val ranked = catalog.mapNotNull { item ->
                val rank = SearchEngine.rankMatch(
                    query = query,
                    primaryText = item.title,
                    secondaryFields = SecondarySearchFields(
                        artist = item.artist,
                        album = item.album,
                        path = item.path
                    )
                )
                if (rank != null) Pair(item, rank.tier) else null
            }.sortedWith { (a, tierA), (b, tierB) ->
                SearchEngine.compareSearchResults(
                    tierA, a.title, a.id,
                    tierB, b.title, b.id,
                    normQuery
                )
            }.map { it.first.id }

            assertEquals("SearchEngine parity mismatch for case '$caseName'", expectedIds, ranked)

            // 2. DiscoverViewModel parity check for all non-empty query cases
            if (query.isNotEmpty()) {
                viewModel.onSearchQueryChange(query)
                advanceUntilIdle()
                val vmIds = viewModel.uiState.value.tracks.map { it.id }
                assertEquals("DiscoverViewModel parity mismatch for case '$caseName'", expectedIds, vmIds)
            }
        }
    }

    @Test
    fun `refresh does not overwrite a newer search query typed while refresh is running`() = runTest {
        val refreshGate = CompletableDeferred<Result<List<ArtistDto>>>()
        coEvery { musicRepository.getArtistsList() } coAnswers { refreshGate.await() }

        val viewModel = createViewModel()
        // Advance until refresh() suspends on getArtistsList()
        testScheduler.runCurrent()

        // User types a query while refresh() is still in flight
        viewModel.onSearchQueryChange("Pink")
        testScheduler.runCurrent()
        assertEquals("Pink", viewModel.uiState.value.searchQuery)

        // Now refresh() completes with both Radiohead and Pink Floyd
        refreshGate.complete(Result.success(testArtists))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertFalse(state.isLoading)
        assertEquals("Pink", state.searchQuery)
        assertEquals(listOf("Pink Floyd"), state.artists.map { it.name })
        assertEquals(listOf("Comfortably Numb"), state.tracks.map { it.title })
    }

    @Test
    fun `toggleSavePlaylist ignores stale result if session changes before completion`() = runTest {
        val prefs = UserPreferences(null)
        prefs.setServerUrl("https://server.com")
        prefs.setUsername("alice")
        prefs.setToken("alice-token")

        val gate = CompletableDeferred<Result<PlaylistBookmarkStatus>>()
        every { musicRepository.observeSavedPlaylistIds() } returns flowOf(emptySet())
        coEvery { musicRepository.savePlaylistToLibraryStatus(any()) } coAnswers { gate.await() }

        val viewModel = DiscoverViewModel(
            musicRepository = musicRepository,
            playbackController = playbackController,
            userPreferences = prefs,
            connectivityObserver = connectivityObserver,
            defaultDispatcher = testDispatcher
        )
        advanceUntilIdle()

        viewModel.toggleSavePlaylist(testCommunityPlaylists[0])
        testScheduler.runCurrent()

        // Switch session to Bob before Alice's bookmark call resolves
        prefs.setUsername("bob")
        prefs.setToken("bob-token")

        gate.complete(Result.success(PlaylistBookmarkStatus.CONFIRMED))
        advanceUntilIdle()

        assertNull("Stale session result must not set userMessage for Bob", viewModel.uiState.value.userMessage)
    }
}
