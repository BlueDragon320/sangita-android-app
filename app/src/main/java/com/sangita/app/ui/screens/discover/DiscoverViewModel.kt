package com.sangita.app.ui.screens.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.dto.ArtistDto
import com.sangita.app.domain.model.Playlist
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.model.path
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.PlaylistBookmarkStatus
import com.sangita.app.domain.search.SearchEngine
import com.sangita.app.domain.search.SecondarySearchFields
import com.sangita.app.player.PlaybackController
import com.sangita.app.sync.NetworkConnectivityObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

data class DiscoverUiState(
    val isLoading: Boolean = false,
    val searchQuery: String = "",
    val artists: List<ArtistDto> = emptyList(),
    val folderPlaylists: List<Playlist> = emptyList(),
    val communityPlaylists: List<Playlist> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val errorMessage: String? = null,
    val isOffline: Boolean = false,
    val userMessage: String? = null
)

data class SearchableArtist(
    val artist: ArtistDto,
    val normalizedName: String,
    val nameTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedName)
)

data class SearchablePlaylist(
    val playlist: Playlist,
    val normalizedTitle: String,
    val normalizedOwner: String,
    val normalizedDescription: String,
    val titleTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedTitle)
)

data class SearchableTrack(
    val track: Track,
    val normalizedTitle: String,
    val normalizedArtist: String,
    val normalizedAlbum: String,
    val normalizedPlaylist: String,
    val normalizedPath: String,
    val titleTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedTitle),
    val artistTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedArtist)
)

private data class RankedItem<T>(
    val item: T,
    val tier: Int,
    val normalizedTitle: String,
    val stableId: String
)

private data class FilterAndRankResult(
    val query: String,
    val artists: List<ArtistDto>,
    val folderPlaylists: List<Playlist>,
    val communityPlaylists: List<Playlist>,
    val tracks: List<Track>
)

class DiscoverViewModel(
    val musicRepository: MusicRepository,
    val playbackController: PlaybackController,
    val userPreferences: UserPreferences? = null,
    private val connectivityObserver: NetworkConnectivityObserver? = null,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    val serverUrl: String = userPreferences?.getServerUrl().orEmpty()
    val token: String? = userPreferences?.getToken()
    val playbackState = playbackController.playbackState

    val savedPlaylistIds: StateFlow<Set<String>> = musicRepository.observeSavedPlaylistIds()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private val _uiState = MutableStateFlow(DiscoverUiState())
    val uiState: StateFlow<DiscoverUiState> = _uiState.asStateFlow()

    private var rawArtists: List<ArtistDto> = emptyList()
    private var rawFolderPlaylists: List<Playlist> = emptyList()
    private var rawCommunityPlaylists: List<Playlist> = emptyList()
    private var rawTracks: List<Track> = emptyList()

    private var searchableArtists: List<SearchableArtist> = emptyList()
    private var searchableFolderPlaylists: List<SearchablePlaylist> = emptyList()
    private var searchableCommunityPlaylists: List<SearchablePlaylist> = emptyList()
    private var searchableTracks: List<SearchableTrack> = emptyList()

    private val searchQueryFlow = MutableStateFlow("")

    init {
        observeTracks()
        observeSearch()
        refresh()
    }

    private fun observeTracks() {
        viewModelScope.launch(defaultDispatcher) {
            try {
                musicRepository.observeCatalogTracks().collect { allTracks ->
                    rawTracks = allTracks
                    searchableTracks = allTracks.map {
                        SearchableTrack(
                            track = it,
                            normalizedTitle = SearchEngine.normalizeSearchText(it.title),
                            normalizedArtist = SearchEngine.normalizeSearchText(it.artist),
                            normalizedAlbum = SearchEngine.normalizeSearchText(it.album),
                            normalizedPlaylist = SearchEngine.normalizeSearchText(it.playlist),
                            normalizedPath = SearchEngine.normalizeSearchText(it.path)
                        )
                    }
                    val currentQuery = _uiState.value.searchQuery
                    if (currentQuery.isNotBlank()) {
                        val filtered = performFilterAndRank(currentQuery)
                        _uiState.update { current ->
                            if (current.searchQuery == currentQuery) {
                                current.copy(tracks = filtered.tracks)
                            } else {
                                current
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private fun observeSearch() {
        viewModelScope.launch(defaultDispatcher) {
            searchQueryFlow
                .debounce(100)
                .flatMapLatest { query ->
                    flow {
                        emit(performFilterAndRank(query))
                    }.flowOn(defaultDispatcher)
                }
                .collect { result ->
                    _uiState.update { current ->
                        if (current.searchQuery == result.query) {
                            current.copy(
                                artists = result.artists,
                                folderPlaylists = result.folderPlaylists,
                                communityPlaylists = result.communityPlaylists,
                                tracks = result.tracks
                            )
                        } else {
                            current
                        }
                    }
                }
        }
    }

    fun toggleSavePlaylist(playlist: Playlist) {
        val sessionAccountKey = userPreferences?.getAccountKey()
        val sessionToken = userPreferences?.getToken()
        viewModelScope.launch {
            val targetId = playlist.serverId ?: playlist.id
            val displayTitle = playlist.title.ifBlank { playlist.name }.ifBlank { targetId }
            val isSaved = savedPlaylistIds.value.contains(targetId) || playlist.isSaved
            val result = if (isSaved) {
                musicRepository.removePlaylistFromLibraryStatus(targetId)
            } else {
                musicRepository.savePlaylistToLibraryStatus(targetId)
            }
            if (userPreferences != null &&
                (userPreferences.getAccountKey() != sessionAccountKey ||
                    userPreferences.getToken() != sessionToken)
            ) {
                return@launch
            }
            val message = if (result.isSuccess) {
                val status = result.getOrNull() ?: PlaylistBookmarkStatus.CONFIRMED
                if (isSaved) {
                    when (status) {
                        PlaylistBookmarkStatus.CONFIRMED -> "Removed \"$displayTitle\" from your library"
                        PlaylistBookmarkStatus.PENDING_SYNC -> "Removed \"$displayTitle\" locally (pending sync)"
                    }
                } else {
                    when (status) {
                        PlaylistBookmarkStatus.CONFIRMED -> "Saved \"$displayTitle\" to your library"
                        PlaylistBookmarkStatus.PENDING_SYNC -> "Saved \"$displayTitle\" locally (pending sync)"
                    }
                }
            } else {
                result.exceptionOrNull()?.message ?: if (isSaved) {
                    "Failed to remove from library"
                } else {
                    "Failed to save to library"
                }
            }
            _uiState.update { it.copy(userMessage = message) }
        }
    }

    fun clearUserMessage() {
        _uiState.update { it.copy(userMessage = null) }
    }

    fun onSearchQueryChange(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        searchQueryFlow.value = query
    }

    fun refresh() {
        viewModelScope.launch {
            val offline = connectivityObserver?.isOnline == false
            _uiState.update { it.copy(isLoading = true, errorMessage = null, isOffline = offline) }

            try {
                // 0. Refresh account-scoped catalog tracks for Discover song search
                try {
                    musicRepository.refreshCatalogTracks()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}

                // 1. Fetch Artists
                val artistsRes = musicRepository.getArtistsList()
                val loadedArtists = if (artistsRes.isSuccess) {
                    artistsRes.getOrDefault(emptyList())
                } else {
                    try {
                        musicRepository.getArtists().firstOrNull() ?: emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }

                // 2. Fetch Folder Playlists
                val foldersRes = musicRepository.getFolderPlaylists()
                val loadedFolders = if (foldersRes.isSuccess) {
                    foldersRes.getOrDefault(emptyList())
                } else {
                    try {
                        val all = musicRepository.observePlaylists().firstOrNull() ?: emptyList()
                        all.filter { it.isFolder }
                    } catch (_: Exception) {
                        emptyList()
                    }
                }

                // 3. Fetch Community Playlists
                val communityRes = musicRepository.getCommunityPlaylists()
                val loadedCommunity = if (communityRes.isSuccess) {
                    communityRes.getOrDefault(emptyList())
                } else {
                    try {
                        val all = musicRepository.observePlaylists().firstOrNull() ?: emptyList()
                        all.filter { it.isPublic && !it.isFolder && !it.isFavorites }
                    } catch (_: Exception) {
                        emptyList()
                    }
                }

                val communityWithCovers = loadedCommunity.map { pl ->
                    if (pl.coverTrackPath.isNullOrBlank() && pl.trackCount > 0) {
                        try {
                            val detail = musicRepository.getPlaylistDetail(pl.id).getOrNull()
                            val covers = detail?.tracks?.take(4)?.mapNotNull { it.trackPath }?.joinToString(",")
                            if (!covers.isNullOrBlank()) pl.copy(coverTrackPath = covers) else pl
                        } catch (_: Exception) {
                            pl
                        }
                    } else {
                        pl
                    }
                }

                val hasFailure = artistsRes.isFailure && foldersRes.isFailure && communityRes.isFailure
                val isEmptyResult = loadedArtists.isEmpty() && loadedFolders.isEmpty() && loadedCommunity.isEmpty()
                val isNetworkIssue = offline || hasFailure

                val errorMsg = if (hasFailure && isEmptyResult) {
                    artistsRes.exceptionOrNull()?.message
                        ?: foldersRes.exceptionOrNull()?.message
                        ?: "Failed to load discovery content"
                } else null

                var computedForQuery = _uiState.value.searchQuery
                var filtered = withContext(defaultDispatcher) {
                    rawArtists = loadedArtists
                    rawFolderPlaylists = loadedFolders
                    rawCommunityPlaylists = communityWithCovers

                    // Precompute normalized searchable records
                    searchableArtists = loadedArtists.map {
                        SearchableArtist(it, SearchEngine.normalizeSearchText(it.name))
                    }
                    searchableFolderPlaylists = loadedFolders.map {
                        SearchablePlaylist(
                            it,
                            SearchEngine.normalizeSearchText(it.title),
                            SearchEngine.normalizeSearchText(it.owner),
                            SearchEngine.normalizeSearchText(it.description)
                        )
                    }
                    searchableCommunityPlaylists = communityWithCovers.map {
                        SearchablePlaylist(
                            it,
                            SearchEngine.normalizeSearchText(it.title),
                            SearchEngine.normalizeSearchText(it.owner),
                            SearchEngine.normalizeSearchText(it.description)
                        )
                    }

                    performFilterAndRank(computedForQuery)
                }

                while (true) {
                    val latestQuery = _uiState.value.searchQuery
                    if (latestQuery != computedForQuery) {
                        computedForQuery = latestQuery
                        filtered = withContext(defaultDispatcher) {
                            performFilterAndRank(computedForQuery)
                        }
                    }
                    var committed = false
                    _uiState.update { current ->
                        if (current.searchQuery == computedForQuery) {
                            committed = true
                            current.copy(
                                isLoading = false,
                                artists = filtered.artists,
                                folderPlaylists = filtered.folderPlaylists,
                                communityPlaylists = filtered.communityPlaylists,
                                tracks = filtered.tracks,
                                errorMessage = errorMsg,
                                isOffline = isNetworkIssue && isEmptyResult
                            )
                        } else {
                            committed = false
                            current
                        }
                    }
                    if (committed) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val isNet = e is IOException || offline
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.message ?: "An unexpected error occurred",
                        isOffline = isNet
                    )
                }
            }
        }
    }

    private fun performFilterAndRank(query: String): FilterAndRankResult {
        if (query.isBlank()) {
            return FilterAndRankResult(
                query = query,
                artists = rawArtists,
                folderPlaylists = rawFolderPlaylists,
                communityPlaylists = rawCommunityPlaylists,
                tracks = emptyList()
            )
        }

        val normQ = SearchEngine.normalizeSearchText(query)
        val qTokens = SearchEngine.tokenizeNormalizedText(normQ)

        // Filter & rank Artists
        val rankedArtists = searchableArtists.mapNotNull { sa ->
            val rank = SearchEngine.rankMatchNormalized(
                normQuery = normQ,
                queryTokens = qTokens,
                normPrimary = sa.normalizedName,
                primaryTokens = sa.nameTokens
            )
            if (rank != null) {
                RankedItem(sa.artist, rank.tier, sa.normalizedName, sa.artist.id)
            } else null
        }.sortedWith { a, b ->
            SearchEngine.compareSearchResults(
                a.tier, a.normalizedTitle, a.stableId,
                b.tier, b.normalizedTitle, b.stableId,
                normQ
            )
        }.map { it.item }

        // Filter & rank Folder Playlists
        val rankedFolders = searchableFolderPlaylists.mapNotNull { sp ->
            val rank = SearchEngine.rankMatchNormalized(
                normQuery = normQ,
                queryTokens = qTokens,
                normPrimary = sp.normalizedTitle,
                primaryTokens = sp.titleTokens,
                otherNormalizedFields = listOf(sp.normalizedDescription)
            )
            if (rank != null) {
                RankedItem(sp.playlist, rank.tier, sp.normalizedTitle, sp.playlist.id)
            } else null
        }.sortedWith { a, b ->
            SearchEngine.compareSearchResults(
                a.tier, a.normalizedTitle, a.stableId,
                b.tier, b.normalizedTitle, b.stableId,
                normQ
            )
        }.map { it.item }

        // Filter & rank Community Playlists
        val rankedCommunity = searchableCommunityPlaylists.mapNotNull { sp ->
            val rank = SearchEngine.rankMatchNormalized(
                normQuery = normQ,
                queryTokens = qTokens,
                normPrimary = sp.normalizedTitle,
                primaryTokens = sp.titleTokens,
                otherNormalizedFields = listOf(sp.normalizedOwner, sp.normalizedDescription)
            )
            if (rank != null) {
                RankedItem(sp.playlist, rank.tier, sp.normalizedTitle, sp.playlist.id)
            } else null
        }.sortedWith { a, b ->
            SearchEngine.compareSearchResults(
                a.tier, a.normalizedTitle, a.stableId,
                b.tier, b.normalizedTitle, b.stableId,
                normQ
            )
        }.map { it.item }

        // Filter & rank Tracks (deduplicated by stable path/ID)
        val seenPaths = HashSet<String>()
        val rankedTracks = searchableTracks.mapNotNull { st ->
            val trackId = st.track.path
            if (seenPaths.contains(trackId)) return@mapNotNull null
            val rank = SearchEngine.rankMatchNormalized(
                normQuery = normQ,
                queryTokens = qTokens,
                normPrimary = st.normalizedTitle,
                primaryTokens = st.titleTokens,
                normArtist = st.normalizedArtist,
                artistTokens = st.artistTokens,
                otherNormalizedFields = listOf(st.normalizedAlbum, st.normalizedPlaylist, st.normalizedPath)
            )
            if (rank != null) {
                seenPaths.add(trackId)
                RankedItem(st.track, rank.tier, st.normalizedTitle, trackId)
            } else null
        }.sortedWith { a, b ->
            SearchEngine.compareSearchResults(
                a.tier, a.normalizedTitle, a.stableId,
                b.tier, b.normalizedTitle, b.stableId,
                normQ
            )
        }.map { it.item }

        return FilterAndRankResult(
            query = query,
            artists = rankedArtists,
            folderPlaylists = rankedFolders,
            communityPlaylists = rankedCommunity,
            tracks = rankedTracks
        )
    }

    fun playTrack(track: Track) {
        val currentTracks = _uiState.value.tracks
        val queue = if (currentTracks.isNotEmpty() && currentTracks.contains(track)) {
            currentTracks
        } else {
            listOf(track)
        }
        playbackController.playTrack(track, queue)
    }

    fun playPlaylist(playlist: Playlist) {
        viewModelScope.launch {
            val tracks = if (playlist.tracks.isNotEmpty()) {
                playlist.tracks
            } else {
                try {
                    val fromRepo = musicRepository.observeTracks(playlist.id).firstOrNull()
                        ?: musicRepository.observeTracks(playlist.title).firstOrNull()
                        ?: emptyList()
                    if (fromRepo.isNotEmpty()) {
                        fromRepo
                    } else {
                        val detailRes = musicRepository.getPlaylistDetail(playlist.id)
                        if (detailRes.isSuccess) {
                            detailRes.getOrNull()?.tracks
                                ?.filter { it.isAvailable }
                                ?.map { dt ->
                                    Track(
                                        id = dt.trackPath,
                                        title = dt.title,
                                        artist = dt.artist,
                                        playlist = playlist.title,
                                        durationSeconds = dt.duration
                                    )
                                } ?: emptyList()
                        } else {
                            emptyList()
                        }
                    }
                } catch (_: Exception) {
                    emptyList()
                }
            }

            if (tracks.isNotEmpty()) {
                playbackController.playTrack(tracks.first(), tracks)
            }
        }
    }
}

fun matchIndividualLetters(query: String, vararg fields: String?): Boolean {
    return SearchEngine.matchIndividualLetters(query, *fields)
}
