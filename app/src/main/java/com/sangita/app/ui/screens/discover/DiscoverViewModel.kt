package com.sangita.app.ui.screens.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.dto.ArtistDto
import com.sangita.app.data.remote.dto.UnifiedSearchResponseDto
import com.sangita.app.domain.model.DownloadStatus
import com.sangita.app.domain.model.LyricsSearchMatch
import com.sangita.app.domain.model.Playlist
import com.sangita.app.domain.model.PlaylistKind
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.model.path
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.PlaylistBookmarkStatus
import com.sangita.app.domain.search.SearchEngine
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
import kotlinx.coroutines.flow.combine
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

data class DiscoverSearchFilters(
    val downloadedOnly: Boolean = false,
    val favoritesOnly: Boolean = false,
    val hasLyricsOnly: Boolean = false,
    val selectedArtistName: String? = null
) {
    val hasActiveFilter: Boolean
        get() = downloadedOnly || favoritesOnly || hasLyricsOnly || !selectedArtistName.isNullOrBlank()
}

data class DiscoverUiState(
    val isLoading: Boolean = false,
    val searchQuery: String = "",
    val artists: List<ArtistDto> = emptyList(),
    val folderPlaylists: List<Playlist> = emptyList(),
    val communityPlaylists: List<Playlist> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val lyricsMatches: List<LyricsSearchMatch> = emptyList(),
    val downloadedOnly: Boolean = false,
    val favoritesOnly: Boolean = false,
    val hasLyricsOnly: Boolean = false,
    val selectedArtistName: String? = null,
    val availableArtistsForFilter: List<ArtistDto> = emptyList(),
    val recentSearches: List<String> = emptyList(),
    val isRemoteSearching: Boolean = false,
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
    val tracks: List<Track>,
    val lyricsMatches: List<LyricsSearchMatch> = emptyList(),
    val isRemoteSearching: Boolean = false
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

    private val _uiState = MutableStateFlow(
        DiscoverUiState(recentSearches = userPreferences?.getRecentSearches().orEmpty())
    )
    val uiState: StateFlow<DiscoverUiState> = _uiState.asStateFlow()

    private var rawArtists: List<ArtistDto> = emptyList()
    private var rawFolderPlaylists: List<Playlist> = emptyList()
    private var rawCommunityPlaylists: List<Playlist> = emptyList()
    private var rawTracks: List<Track> = emptyList()
    private var favoriteTrackIds: Set<String> = emptySet()
    private var cachedLyricsTrackIds: Set<String> = emptySet()

    private var searchableArtists: List<SearchableArtist> = emptyList()
    private var searchableFolderPlaylists: List<SearchablePlaylist> = emptyList()
    private var searchableCommunityPlaylists: List<SearchablePlaylist> = emptyList()
    private var searchableTracks: List<SearchableTrack> = emptyList()

    private val searchQueryFlow = MutableStateFlow("")
    private val filtersFlow = MutableStateFlow(DiscoverSearchFilters())

    init {
        observeFavoritesAndLyricsCache()
        observeTracks()
        observeSearch()
        refresh()
    }

    private fun observeFavoritesAndLyricsCache() {
        viewModelScope.launch(defaultDispatcher) {
            try {
                cachedLyricsTrackIds = musicRepository.getTrackIdsWithCachedLyrics()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
            try {
                musicRepository.observeFavorites().collect { favs ->
                    favoriteTrackIds = favs.map { it.path }.toSet()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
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
            combine(
                searchQueryFlow.debounce(150),
                filtersFlow
            ) { query, filters -> query to filters }
                .flatMapLatest { (query, filters) ->
                    flow {
                        val ftsTracks = if (query.isNotBlank()) {
                            runCatching { musicRepository.searchCatalogTracksFts(query) }.getOrDefault(emptyList())
                        } else emptyList()

                        val localLyrics = if (query.isNotBlank()) {
                            runCatching { musicRepository.searchLyricsFts(query) }.getOrDefault(emptyList())
                                .map { match ->
                                    val known = rawTracks.find { it.id == match.trackId || it.path == match.trackId }
                                    if (known != null) match.copy(track = known) else match
                                }
                        } else emptyList()

                        val localResult = performFilterAndRank(
                            query = query,
                            filters = filters,
                            extraFtsTracks = ftsTracks,
                            localLyricsMatches = localLyrics
                        )

                        val canRemoteSearch = query.trim().length >= 2 && connectivityObserver?.isOnline != false
                        emit(localResult.copy(isRemoteSearching = canRemoteSearch))

                        if (canRemoteSearch) {
                            val remoteBody = try {
                                musicRepository.searchRemoteV2(
                                    query = query,
                                    artist = filters.selectedArtistName,
                                    hasLyrics = if (filters.hasLyricsOnly) true else null,
                                    favorites = if (filters.favoritesOnly) true else null
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }

                            if (remoteBody != null) {
                                emit(mergeRemoteSearchResults(localResult, remoteBody, filters))
                            } else {
                                emit(localResult.copy(isRemoteSearching = false))
                            }
                        }
                    }.flowOn(defaultDispatcher)
                }
                .collect { result ->
                    _uiState.update { current ->
                        if (current.searchQuery == result.query) {
                            current.copy(
                                artists = result.artists,
                                folderPlaylists = result.folderPlaylists,
                                communityPlaylists = result.communityPlaylists,
                                tracks = result.tracks,
                                lyricsMatches = result.lyricsMatches,
                                isRemoteSearching = result.isRemoteSearching
                            )
                        } else {
                            current
                        }
                    }
                }
        }
    }

    private fun mergeRemoteSearchResults(
        local: FilterAndRankResult,
        remote: UnifiedSearchResponseDto,
        filters: DiscoverSearchFilters
    ): FilterAndRankResult {
        val rawTracksById = rawTracks.associateBy { it.path }
        val localTracksById = local.tracks.associateBy { it.path }

        val mergedTracks = LinkedHashMap<String, Track>()
        local.tracks.forEach { mergedTracks[it.path] = it }
        remote.tracks.forEach { dto ->
            val trackPath = dto.trackPath.ifBlank { dto.path }.ifBlank { dto.id }
            if (trackPath.isBlank()) return@forEach
            val existing = localTracksById[trackPath] ?: rawTracksById[trackPath]
            val candidate = existing?.copy(
                title = dto.title.ifBlank { existing.title },
                artist = dto.artist.ifBlank { existing.artist },
                album = dto.album.ifBlank { existing.album },
                durationSeconds = dto.duration ?: existing.durationSeconds,
                isFavorite = dto.isFavorite || existing.isFavorite
            ) ?: Track(
                id = trackPath,
                title = dto.title.ifBlank { trackPath.substringAfterLast('/').substringBeforeLast('.') },
                artist = dto.artist.ifBlank { "Unknown Artist" },
                playlist = dto.source.ifBlank { trackPath.substringBeforeLast('/', "Library") },
                durationSeconds = dto.duration,
                remoteUrl = "${serverUrl.trimEnd('/')}/api/stream/$trackPath",
                album = dto.album,
                isFavorite = dto.isFavorite
            )
            if (matchesTrackFilters(candidate, filters)) {
                mergedTracks.putIfAbsent(trackPath, candidate)
            }
        }

        val mergedArtists = LinkedHashMap<String, ArtistDto>()
        local.artists.forEach { mergedArtists[it.id] = it }
        remote.artists.forEach { artist ->
            if (filters.selectedArtistName.isNullOrBlank() || artist.name.equals(filters.selectedArtistName, ignoreCase = true)) {
                mergedArtists.putIfAbsent(artist.id, artist)
            }
        }

        val mergedFolders = LinkedHashMap<String, Playlist>()
        local.folderPlaylists.forEach { mergedFolders[it.id] = it }
        val mergedCommunity = LinkedHashMap<String, Playlist>()
        local.communityPlaylists.forEach { mergedCommunity[it.id] = it }
        remote.playlists.forEach { dto ->
            val pl = Playlist(
                id = dto.id,
                serverId = dto.id,
                title = dto.title,
                kind = when {
                    dto.isFolderPlaylist -> PlaylistKind.FOLDER
                    dto.visibility.equals("public", ignoreCase = true) -> PlaylistKind.PUBLIC
                    else -> PlaylistKind.PERSONAL
                },
                owner = dto.owner,
                visibility = dto.visibility,
                description = dto.description,
                trackCount = dto.trackCount,
                coverTrackPath = dto.coverTrackPath,
                isSaved = dto.isSaved || savedPlaylistIds.value.contains(dto.id)
            )
            if (dto.isFolderPlaylist) {
                mergedFolders.putIfAbsent(pl.id, pl)
            } else {
                mergedCommunity.putIfAbsent(pl.id, pl)
            }
        }

        val mergedLyrics = LinkedHashMap<String, LyricsSearchMatch>()
        local.lyricsMatches.forEach { mergedLyrics["${it.trackId}|${it.startMs}"] = it }
        remote.lyrics.forEach { dto ->
            val trackPath = dto.trackPath.ifBlank { dto.trackId }
            if (trackPath.isBlank()) return@forEach
            val knownTrack = rawTracksById[trackPath]
            if (filters.downloadedOnly && knownTrack?.isDownloaded != true) return@forEach
            if (filters.favoritesOnly && knownTrack?.isFavorite != true && !favoriteTrackIds.contains(trackPath)) return@forEach
            if (!filters.selectedArtistName.isNullOrBlank() &&
                !dto.artist.equals(filters.selectedArtistName, ignoreCase = true) &&
                knownTrack?.artist?.equals(filters.selectedArtistName, ignoreCase = true) != true
            ) return@forEach

            val key = "$trackPath|${dto.startMs}"
            mergedLyrics.putIfAbsent(
                key,
                LyricsSearchMatch(
                    trackId = trackPath,
                    title = dto.title.ifBlank { knownTrack?.title ?: trackPath.substringAfterLast('/').substringBeforeLast('.') },
                    artist = dto.artist.ifBlank { knownTrack?.artist ?: "Unknown Artist" },
                    snippet = dto.lineText.ifBlank { dto.snippet },
                    startMs = dto.startMs,
                    track = knownTrack
                )
            )
        }

        return local.copy(
            artists = mergedArtists.values.toList(),
            folderPlaylists = mergedFolders.values.toList(),
            communityPlaylists = mergedCommunity.values.toList(),
            tracks = mergedTracks.values.toList(),
            lyricsMatches = mergedLyrics.values.toList(),
            isRemoteSearching = false
        )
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

    fun submitSearchQuery() {
        val query = _uiState.value.searchQuery.trim()
        if (query.isBlank()) return
        recordRecentSearch(query)
        val totalResults = _uiState.value.tracks.size +
            _uiState.value.artists.size +
            _uiState.value.folderPlaylists.size +
            _uiState.value.communityPlaylists.size +
            _uiState.value.lyricsMatches.size
        viewModelScope.launch {
            runCatching { musicRepository.reportSearchEvent(query = query, resultCount = totalResults) }
        }
    }

    fun selectRecentSearch(query: String) {
        recordRecentSearch(query)
        onSearchQueryChange(query)
    }

    fun clearRecentSearches() {
        userPreferences?.clearRecentSearches()
        _uiState.update { it.copy(recentSearches = emptyList()) }
    }

    private fun recordRecentSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        userPreferences?.addRecentSearch(trimmed)
        val updated = userPreferences?.getRecentSearches() ?: buildList {
            add(trimmed)
            addAll(_uiState.value.recentSearches.filterNot { it.equals(trimmed, ignoreCase = true) })
        }.take(10)
        _uiState.update { it.copy(recentSearches = updated) }
    }

    fun toggleDownloadedOnly() {
        filtersFlow.update { it.copy(downloadedOnly = !it.downloadedOnly) }
        _uiState.update { it.copy(downloadedOnly = filtersFlow.value.downloadedOnly) }
    }

    fun toggleFavoritesOnly() {
        filtersFlow.update { it.copy(favoritesOnly = !it.favoritesOnly) }
        _uiState.update { it.copy(favoritesOnly = filtersFlow.value.favoritesOnly) }
    }

    fun toggleHasLyricsOnly() {
        filtersFlow.update { it.copy(hasLyricsOnly = !it.hasLyricsOnly) }
        _uiState.update { it.copy(hasLyricsOnly = filtersFlow.value.hasLyricsOnly) }
    }

    fun selectArtistFilter(artistName: String?) {
        val next = if (filtersFlow.value.selectedArtistName == artistName) null else artistName
        filtersFlow.update { it.copy(selectedArtistName = next) }
        _uiState.update { it.copy(selectedArtistName = next) }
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
                                availableArtistsForFilter = loadedArtists,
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

    private fun matchesTrackFilters(track: Track, filters: DiscoverSearchFilters): Boolean {
        if (filters.downloadedOnly && !track.isDownloaded) return false
        if (filters.favoritesOnly && !track.isFavorite && !favoriteTrackIds.contains(track.path)) return false
        if (filters.hasLyricsOnly && !cachedLyricsTrackIds.contains(track.path)) return false
        if (!filters.selectedArtistName.isNullOrBlank() &&
            !track.artist.contains(filters.selectedArtistName, ignoreCase = true)
        ) return false
        return true
    }

    private fun performFilterAndRank(
        query: String,
        filters: DiscoverSearchFilters = filtersFlow.value,
        extraFtsTracks: List<Track> = emptyList(),
        localLyricsMatches: List<LyricsSearchMatch> = emptyList()
    ): FilterAndRankResult {
        if (query.isBlank() && !filters.hasActiveFilter) {
            return FilterAndRankResult(
                query = query,
                artists = rawArtists,
                folderPlaylists = rawFolderPlaylists,
                communityPlaylists = rawCommunityPlaylists,
                tracks = emptyList(),
                lyricsMatches = emptyList()
            )
        }

        if (query.isBlank()) {
            val filteredArtists = if (!filters.selectedArtistName.isNullOrBlank()) {
                rawArtists.filter { it.name.equals(filters.selectedArtistName, ignoreCase = true) }
            } else rawArtists
            val filteredTracks = rawTracks.filter { matchesTrackFilters(it, filters) }
            return FilterAndRankResult(
                query = query,
                artists = filteredArtists,
                folderPlaylists = if (filters.hasActiveFilter) emptyList() else rawFolderPlaylists,
                communityPlaylists = if (filters.hasActiveFilter) emptyList() else rawCommunityPlaylists,
                tracks = filteredTracks,
                lyricsMatches = emptyList()
            )
        }

        val normQ = SearchEngine.normalizeSearchText(query)
        val qTokens = SearchEngine.tokenizeNormalizedText(normQ)

        // Filter & rank Artists
        val rankedArtists = searchableArtists.mapNotNull { sa ->
            if (!filters.selectedArtistName.isNullOrBlank() &&
                !sa.artist.name.equals(filters.selectedArtistName, ignoreCase = true)
            ) return@mapNotNull null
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

        // Combine searchableTracks + extra FTS hits, deduplicated by stable path/ID
        val combinedSearchables = if (extraFtsTracks.isEmpty()) {
            searchableTracks
        } else {
            val existingPaths = searchableTracks.mapTo(HashSet()) { it.track.path }
            val extraSearchables = extraFtsTracks.mapNotNull { tr ->
                if (existingPaths.contains(tr.path)) null
                else SearchableTrack(
                    track = tr,
                    normalizedTitle = SearchEngine.normalizeSearchText(tr.title),
                    normalizedArtist = SearchEngine.normalizeSearchText(tr.artist),
                    normalizedAlbum = SearchEngine.normalizeSearchText(tr.album),
                    normalizedPlaylist = SearchEngine.normalizeSearchText(tr.playlist),
                    normalizedPath = SearchEngine.normalizeSearchText(tr.path)
                )
            }
            searchableTracks + extraSearchables
        }

        // Filter & rank Tracks (deduplicated by stable path/ID)
        val seenPaths = HashSet<String>()
        val rankedTracks = combinedSearchables.mapNotNull { st ->
            val trackId = st.track.path
            if (seenPaths.contains(trackId)) return@mapNotNull null
            if (!matchesTrackFilters(st.track, filters)) return@mapNotNull null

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

        val filteredLyrics = localLyricsMatches.filter { match ->
            val tr = match.track
            val downloadedOk = !filters.downloadedOnly || (tr?.isDownloaded == true)
            val favOk = !filters.favoritesOnly || (tr?.isFavorite == true || favoriteTrackIds.contains(match.trackId))
            val artistOk = filters.selectedArtistName.isNullOrBlank() ||
                match.artist.contains(filters.selectedArtistName, ignoreCase = true) ||
                tr?.artist?.contains(filters.selectedArtistName, ignoreCase = true) == true
            downloadedOk && favOk && artistOk
        }

        return FilterAndRankResult(
            query = query,
            artists = rankedArtists,
            folderPlaylists = rankedFolders,
            communityPlaylists = rankedCommunity,
            tracks = rankedTracks,
            lyricsMatches = filteredLyrics
        )
    }

    fun playTrack(track: Track) {
        val q = _uiState.value.searchQuery.trim()
        if (q.isNotBlank()) {
            recordRecentSearch(q)
            val totalResults = _uiState.value.tracks.size + _uiState.value.lyricsMatches.size
            viewModelScope.launch {
                runCatching {
                    musicRepository.reportSearchEvent(
                        query = q,
                        resultCount = totalResults,
                        clickedType = "track",
                        clickedId = track.id
                    )
                }
            }
        }
        val currentTracks = _uiState.value.tracks
        val queue = if (currentTracks.isNotEmpty() && currentTracks.contains(track)) {
            currentTracks
        } else {
            listOf(track)
        }
        playbackController.setSourceContext(PlaybackController.SOURCE_SEARCH)
        playbackController.playTrack(track, queue)
    }

    fun playLyricsMatch(match: LyricsSearchMatch) {
        val q = _uiState.value.searchQuery.trim()
        if (q.isNotBlank()) {
            recordRecentSearch(q)
            val totalResults = _uiState.value.tracks.size + _uiState.value.lyricsMatches.size
            viewModelScope.launch {
                runCatching {
                    musicRepository.reportSearchEvent(
                        query = q,
                        resultCount = totalResults,
                        clickedType = "lyrics",
                        clickedId = match.trackId
                    )
                }
            }
        }
        val track = match.track
            ?: rawTracks.find { it.id == match.trackId || it.path == match.trackId }
            ?: Track(
                id = match.trackId,
                title = match.title,
                artist = match.artist,
                playlist = match.trackId.substringBeforeLast('/', "Library"),
                remoteUrl = "${serverUrl.trimEnd('/')}/api/stream/${match.trackId}"
            )
        val jumpPositionMs = maxOf(0L, match.startMs - 2000L)
        playbackController.setSourceContext(PlaybackController.SOURCE_SEARCH)
        playbackController.playTrack(track, listOf(track), startPositionMs = jumpPositionMs)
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
