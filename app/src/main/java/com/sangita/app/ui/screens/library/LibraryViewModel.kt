package com.sangita.app.ui.screens.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sangita.app.data.local.dao.PlaylistDao
import com.sangita.app.data.local.dao.TrackDao
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.api.NetworkClient
import com.sangita.app.data.remote.dto.ArtistDto
import com.sangita.app.domain.model.Playlist
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.SyncRepository
import com.sangita.app.domain.search.SearchEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import com.sangita.app.sync.IncompleteSyncException
import com.sangita.app.download.SangitaDownloadManager
import com.sangita.app.player.PlaybackController
import com.sangita.app.sync.DeviceSyncManager
import com.sangita.app.sync.SyncedDevice
import com.sangita.app.sync.TransferFailureState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LibraryUiState(
    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val selectedFilter: String? = "Playlists",
    val showCreateDialog: Boolean = false,
    val showRecoveryDialog: Boolean = false,
    val newPlaylistName: String = "",
    val isRefreshing: Boolean = false,
    val showSettingsSheet: Boolean = false,
    val showDownloadSheet: Boolean = false,
    val connectedDomain: String = "",
    val currentTheme: String = UserPreferences.THEME_DARK,
    val isSyncing: Boolean = false,
    val syncError: String? = null,
    val username: String = ""
)

private data class LibraryRankedItem<T>(
    val item: T,
    val tier: Int,
    val normalizedTitle: String,
    val stableId: String
)

private data class LibrarySearchablePlaylist(
    val playlist: Playlist,
    val normalizedTitle: String,
    val normalizedOwner: String,
    val normalizedDescription: String,
    val titleTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedTitle)
)

private data class LibrarySearchableTrack(
    val track: Track,
    val normalizedTitle: String,
    val normalizedArtist: String,
    val normalizedAlbum: String,
    val normalizedFolder: String,
    val normalizedPath: String,
    val titleTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedTitle),
    val artistTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedArtist)
)

private data class LibrarySearchableArtist(
    val artist: ArtistDto,
    val normalizedName: String,
    val nameTokens: List<String> = SearchEngine.tokenizeNormalizedText(normalizedName)
)

class LibraryViewModel(
    private val musicRepository: MusicRepository,
    private val syncRepository: SyncRepository,
    private val networkClient: NetworkClient,
    val userPreferences: UserPreferences,
    val playbackController: PlaybackController,
    val downloadManager: SangitaDownloadManager,
    val deviceSyncManager: DeviceSyncManager? = null,
    private val connectivityObserver: com.sangita.app.sync.NetworkConnectivityObserver,
    private val playlistDao: PlaylistDao? = null,
    private val trackDao: TrackDao? = null,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        LibraryUiState(
            username = userPreferences.getUsername() ?: "Blue Dragon",
            connectedDomain = userPreferences.getServerUrl(),
            currentTheme = userPreferences.getTheme()
        )
    )
    val pendingChanges = syncRepository.getSyncQueueSize().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    val isOnline: StateFlow<Boolean> = connectivityObserver.observe()
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivityObserver.isOnline)

    val serverUrl: String
        get() = userPreferences.getServerUrl()
    val token: String?
        get() = userPreferences.getToken()
    val playbackState = playbackController.playbackState
    val currentPlayingTrackId: StateFlow<String?> = playbackController.playbackState
        .map { it.currentTrack?.id }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val devices: StateFlow<List<SyncedDevice>> = deviceSyncManager?.devices
        ?: MutableStateFlow(emptyList())

    val transferFailure: StateFlow<TransferFailureState?> = deviceSyncManager?.transferFailure
        ?: MutableStateFlow(null)

    fun clearTransferFailure() {
        deviceSyncManager?.clearTransferFailure()
    }

    val username: String
        get() = userPreferences.getUsername()?.takeIf { it.isNotBlank() } ?: "Blue Dragon"
    val userInitial: Char
        get() = username.firstOrNull()?.uppercaseChar() ?: 'B'

    @OptIn(FlowPreview::class)
    private val debouncedQueryFlow: Flow<String> = _uiState
        .map { it.searchQuery.trim() }
        .distinctUntilChanged()
        .debounce { query -> if (query.isBlank()) 0L else 100L }

    private fun List<Track>.toSearchableTracks(): List<LibrarySearchableTrack> = map { track ->
        LibrarySearchableTrack(
            track = track,
            normalizedTitle = SearchEngine.normalizeSearchText(track.title),
            normalizedArtist = SearchEngine.normalizeSearchText(track.artist),
            normalizedAlbum = SearchEngine.normalizeSearchText(track.album),
            normalizedFolder = SearchEngine.normalizeSearchText(track.playlist),
            normalizedPath = SearchEngine.normalizeSearchText(track.id)
        )
    }

    private fun filterAndRankTracks(
        searchable: List<LibrarySearchableTrack>,
        query: String
    ): List<Track> {
        if (query.isBlank()) return searchable.map { it.track }
        val normQ = SearchEngine.normalizeSearchText(query)
        val qTokens = SearchEngine.tokenizeNormalizedText(normQ)
        return searchable.mapNotNull { st ->
            val rank = SearchEngine.rankMatchNormalized(
                normQuery = normQ,
                queryTokens = qTokens,
                normPrimary = st.normalizedTitle,
                primaryTokens = st.titleTokens,
                normArtist = st.normalizedArtist,
                artistTokens = st.artistTokens,
                otherNormalizedFields = listOf(st.normalizedAlbum, st.normalizedFolder, st.normalizedPath)
            )
            if (rank != null) {
                LibraryRankedItem(
                    item = st.track,
                    tier = rank.tier,
                    normalizedTitle = st.normalizedTitle,
                    stableId = st.track.id
                )
            } else null
        }.sortedWith { a, b ->
            SearchEngine.compareSearchResults(
                a.tier, a.normalizedTitle, a.stableId,
                b.tier, b.normalizedTitle, b.stableId,
                normQ
            )
        }.map { it.item }
    }

    private val searchableLibraryPlaylistsFlow: Flow<List<LibrarySearchablePlaylist>> = combine(
        musicRepository.observePlaylists(),
        musicRepository.observeDownloadedTracks(),
        userPreferences.observeSavedPlaylistIds(),
        isOnline
    ) { allPlaylists, downloadedTracks, savedIds, online ->
        val currentUsername = userPreferences.getUsername()

        // Filter: user's own playlists, Favorites, and explicitly saved/added playlists
        val libraryPlaylists = allPlaylists.filter { pl ->
            pl.isFavorites ||
                pl.isSaved ||
                savedIds.contains(pl.id) ||
                (pl.serverId != null && savedIds.contains(pl.serverId)) ||
                (pl.owner != null && pl.owner.equals(currentUsername, ignoreCase = true)) ||
                (pl.isPersonal && (pl.owner.isNullOrBlank() || pl.owner.equals(currentUsername, ignoreCase = true)))
        }

        val basePlaylists = if (online) {
            libraryPlaylists
        } else {
            val downloadedIds = downloadedTracks.filter { it.isDownloaded }.map { it.id }.toSet()
            val offlineList = mutableListOf<Playlist>()
            for (pl in libraryPlaylists) {
                val plTracks = if (pl.isFavorites) {
                    musicRepository.observeFavorites().firstOrNull() ?: emptyList()
                } else if (playlistDao != null) {
                    playlistDao.observeTracksForPlaylist(pl.id).firstOrNull()?.map { it.toDomain() } ?: emptyList()
                } else {
                    musicRepository.observeTracks(pl.id).firstOrNull() ?: emptyList()
                }
                val dTracks = plTracks.filter { it.id in downloadedIds || it.isDownloaded }
                if (dTracks.isNotEmpty()) {
                    offlineList.add(pl.copy(trackCount = dTracks.size, tracks = dTracks))
                }
            }
            if (offlineList.none { it.isFavorites }) {
                val favTracks = musicRepository.observeFavorites().firstOrNull()
                    ?.filter { it.id in downloadedIds || it.isDownloaded } ?: emptyList()
                if (favTracks.isNotEmpty()) {
                    offlineList.add(0, Playlist(name = "Favorites", isFavorites = true, trackCount = favTracks.size, tracks = favTracks))
                }
            }
            offlineList
        }

        basePlaylists.map { pl ->
            val title = pl.title.ifBlank { pl.name }
            LibrarySearchablePlaylist(
                playlist = pl,
                normalizedTitle = SearchEngine.normalizeSearchText(title),
                normalizedOwner = SearchEngine.normalizeSearchText(pl.owner),
                normalizedDescription = SearchEngine.normalizeSearchText(pl.description)
            )
        }
    }.flowOn(defaultDispatcher)

    val libraryPlaylists: StateFlow<List<Playlist>> = combine(
        searchableLibraryPlaylistsFlow,
        debouncedQueryFlow
    ) { searchable, query ->
        if (query.isBlank()) {
            searchable.map { it.playlist }
        } else {
            val normQ = SearchEngine.normalizeSearchText(query)
            val qTokens = SearchEngine.tokenizeNormalizedText(normQ)
            searchable.mapNotNull { sp ->
                val rank = SearchEngine.rankMatchNormalized(
                    normQuery = normQ,
                    queryTokens = qTokens,
                    normPrimary = sp.normalizedTitle,
                    primaryTokens = sp.titleTokens,
                    otherNormalizedFields = listOf(sp.normalizedDescription, sp.normalizedOwner)
                )
                if (rank != null) {
                    LibraryRankedItem(
                        item = sp.playlist,
                        tier = rank.tier,
                        normalizedTitle = sp.normalizedTitle,
                        stableId = sp.playlist.id.ifBlank { sp.playlist.name }
                    )
                } else null
            }.sortedWith { a, b ->
                SearchEngine.compareSearchResults(
                    a.tier, a.normalizedTitle, a.stableId,
                    b.tier, b.normalizedTitle, b.stableId,
                    normQ
                )
            }.map { it.item }
        }
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val playlists: StateFlow<List<Playlist>> = libraryPlaylists
    val filteredPlaylists: StateFlow<List<Playlist>> = libraryPlaylists

    private val searchableLibrarySongsFlow: Flow<List<LibrarySearchableTrack>> = combine(
        musicRepository.observeSavedTracks(),
        musicRepository.observeDownloadedTracks(),
        isOnline
    ) { saved, downloads, online ->
        val downloadedById = downloads.associateBy { it.id }
        val visible = if (online) saved else saved.mapNotNull { downloadedById[it.id] }
        visible.toSearchableTracks()
    }.flowOn(defaultDispatcher)

    val librarySongs: StateFlow<List<Track>> = combine(
        searchableLibrarySongsFlow,
        debouncedQueryFlow
    ) { searchable, query ->
        filterAndRankTracks(searchable, query)
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val searchableLibraryArtistsFlow: Flow<List<LibrarySearchableArtist>> = musicRepository
        .observeSavedArtists()
        .map { artists ->
            artists.sortedBy { it.name.lowercase() }.map { artist ->
                LibrarySearchableArtist(
                    artist = artist,
                    normalizedName = SearchEngine.normalizeSearchText(artist.name)
                )
            }
        }.flowOn(defaultDispatcher)

    val libraryArtists: StateFlow<List<ArtistDto>> = combine(
        searchableLibraryArtistsFlow,
        debouncedQueryFlow
    ) { searchable, query ->
        if (query.isBlank()) {
            searchable.map { it.artist }
        } else {
            val normQ = SearchEngine.normalizeSearchText(query)
            val qTokens = SearchEngine.tokenizeNormalizedText(normQ)
            searchable.mapNotNull { sa ->
                val rank = SearchEngine.rankMatchNormalized(
                    normQuery = normQ,
                    queryTokens = qTokens,
                    normPrimary = sa.normalizedName,
                    primaryTokens = sa.nameTokens
                )
                if (rank != null) {
                    LibraryRankedItem(
                        item = sa.artist,
                        tier = rank.tier,
                        normalizedTitle = sa.normalizedName,
                        stableId = sa.artist.id
                    )
                } else null
            }.sortedWith { a, b ->
                SearchEngine.compareSearchResults(
                    a.tier, a.normalizedTitle, a.stableId,
                    b.tier, b.normalizedTitle, b.stableId,
                    normQ
                )
            }.map { it.item }
        }
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch { musicRepository.getSavedArtists(); musicRepository.getSavedTracks() }
    }

    fun removeSavedTrack(path: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch { onResult(musicRepository.removeTrack(path).isSuccess) }
    }

    fun removeSavedArtist(id: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch { onResult(musicRepository.removeArtist(id).isSuccess) }
    }

    private val searchableDownloadedTracksFlow: Flow<List<LibrarySearchableTrack>> = musicRepository
        .observeDownloadedTracks()
        .map { tracks -> tracks.toSearchableTracks() }
        .flowOn(defaultDispatcher)

    val downloadedTracks: StateFlow<List<Track>> = combine(
        searchableDownloadedTracksFlow,
        debouncedQueryFlow
    ) { searchable, query ->
        filterAndRankTracks(searchable, query)
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val filteredTracks: StateFlow<List<Track>> = debouncedQueryFlow
        .flatMapLatest { query ->
            if (query.isBlank()) {
                flowOf(emptyList())
            } else {
                isOnline.flatMapLatest { online ->
                    if (online) musicRepository.observeAllTracks()
                    else musicRepository.observeDownloadedTracks()
                }.map { tracks ->
                    filterAndRankTracks(tracks.toSearchableTracks(), query)
                }
            }
        }
        .flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun onSearchQueryChange(query: String) = updateSearchQuery(query)

    fun toggleSearch() {
        _uiState.update {
            val nextActive = !it.isSearchActive
            it.copy(
                isSearchActive = nextActive,
                searchQuery = if (!nextActive) "" else it.searchQuery
            )
        }
    }

    fun setFilter(filter: String?) {
        _uiState.update {
            it.copy(selectedFilter = filter ?: "Playlists")
        }
    }

    fun selectFilter(filter: String) {
        _uiState.update {
            it.copy(selectedFilter = filter)
        }
    }

    fun openCreateDialog() {
        _uiState.update { it.copy(showCreateDialog = true, newPlaylistName = "") }
    }

    fun openCreatePlaylistDialog() = openCreateDialog()

    fun addTrackToPlaylist(playlist: Playlist, track: Track, onResult: ((Boolean) -> Unit)? = null) {
        addTrackToPlaylist(playlist.id, track, onResult)
    }

    fun addTrackToPlaylist(playlistKey: String, track: Track, onResult: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch {
            val result = musicRepository.addTrackToPlaylist(playlistKey, track)
            onResult?.invoke(result.isSuccess)
        }
    }

    fun closeCreateDialog() {
        _uiState.update { it.copy(showCreateDialog = false) }
    }

    fun setNewPlaylistName(name: String) {
        _uiState.update { it.copy(newPlaylistName = name) }
    }

    fun onNewPlaylistNameChange(name: String) = setNewPlaylistName(name)

    fun createPlaylist(
        title: String,
        description: String? = null,
        isPublic: Boolean = false,
        onSuccess: ((Playlist) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val result = musicRepository.createPlaylist(title = title, description = description, isPublic = isPublic)
            if (result.isSuccess) {
                closeCreateDialog()
                result.getOrNull()?.let { onSuccess?.invoke(it) }
            }
        }
    }

    fun createPlaylist(onSuccess: (String) -> Unit = {}) {
        val name = _uiState.value.newPlaylistName.trim()
        if (name.isBlank()) return

        viewModelScope.launch {
            val result = musicRepository.createPlaylist(name)
            if (result.isSuccess) {
                closeCreateDialog()
                onSuccess(name)
            }
        }
    }

    fun refreshPlaylists() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                musicRepository.refreshPlaylists()
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun downloadPlaylist(playlist: Playlist) {
        viewModelScope.launch {
            val tracks = musicRepository.observeTracks(playlist.name).firstOrNull() ?: emptyList()
            downloadManager.downloadPlaylist(tracks)
        }
    }

    fun transferPlayback(targetDeviceId: String) {
        if (deviceSyncManager != null && targetDeviceId == deviceSyncManager.myDeviceId) {
            playbackController.playHere()
        } else {
            val state = playbackController.playbackState.value
            deviceSyncManager?.transferPlayback(
                targetDeviceId = targetDeviceId,
                positionMs = state.currentPositionMs,
                durationMs = if (state.durationMs > 0) state.durationMs else null,
                trackId = state.currentTrack?.id
            )
        }
    }

    fun refreshDevices() {
        deviceSyncManager?.refreshDevices()
    }

    fun openSettingsSheet() {
        _uiState.update {
            it.copy(
                showSettingsSheet = true,
                connectedDomain = userPreferences.getServerUrl(),
                currentTheme = userPreferences.getTheme(),
                username = userPreferences.getUsername() ?: "Blue Dragon"
            )
        }
    }

    fun closeSettingsSheet() {
        _uiState.update { it.copy(showSettingsSheet = false) }
    }

    fun updateDomain(newDomain: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val normalized = UserPreferences.normalizeUrl(newDomain)
            if (normalized.isBlank()) {
                onResult(false, "Invalid URL entered")
                return@launch
            }
            userPreferences.setServerUrl(normalized)
            _uiState.update { it.copy(connectedDomain = normalized) }
            try {
                val api = networkClient.createApiService()
                val resp = api.getPlaylists()
                if (resp.isSuccessful) {
                    musicRepository.refreshPlaylists()
                    onResult(true, "Successfully connected to $normalized")
                } else {
                    onResult(true, "Saved domain: $normalized (HTTP ${resp.code()})")
                }
            } catch (e: Exception) {
                onResult(false, "Could not reach server: ${e.localizedMessage ?: "Connection error"}")
            }
        }
    }

    fun setTheme(theme: String) {
        userPreferences.setTheme(theme)
        _uiState.update { it.copy(currentTheme = theme) }
    }

    fun syncLibraryNow() {
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncing = true, syncError = null) }
            try {
                // IncompleteSyncException means some queue items failed/are pending —
                // that's a background retry situation, not a user-facing error.
                // We still proceed to refreshPlaylists so the UI stays up to date.
                val syncResult = syncRepository.syncPendingActions()
                if (syncResult.isFailure && syncResult.exceptionOrNull() !is IncompleteSyncException) {
                    syncResult.getOrThrow()
                }
                musicRepository.refreshPlaylists().getOrThrow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val isAuthError = e.message?.contains("401") == true || e.message?.contains("Unauthorized", ignoreCase = true) == true
                val message = if (isAuthError) {
                    "Session expired. Please sign in again."
                } else {
                    "Could not sync. Check your connection and try again."
                }
                _uiState.update { it.copy(syncError = message) }
            } finally {
                _uiState.update { it.copy(isSyncing = false) }
            }
        }
    }

    fun logout(onSuccess: () -> Unit) {
        musicRepository.clearMemoryCache()
        deviceSyncManager?.disconnect()
        deviceSyncManager?.resetSyncState()
        playbackController.resetPlayback()
        userPreferences.clearAuth()
        onSuccess()
    }

    fun playTrack(track: Track) {
        playbackController.playTrack(track, filteredTracks.value.ifEmpty { listOf(track) })
    }

    fun toggleFavorite(track: Track) {
        viewModelScope.launch {
            musicRepository.toggleFavorite(track)
        }
    }

    val activeDownloads = downloadManager.activeDownloads
    val activeDownloadsCount = downloadManager.activeDownloadsCount
    val totalDownloadSpeed = downloadManager.totalSpeedBytesPerSec

    val recoverableLegacyPlaylists: StateFlow<List<Playlist>> = musicRepository.observeRecoverableLegacyPlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun openRecoveryDialog() {
        _uiState.update { it.copy(showRecoveryDialog = true) }
    }

    fun closeRecoveryDialog() {
        _uiState.update { it.copy(showRecoveryDialog = false) }
    }

    fun recoverLegacyPlaylist(localKey: String, onComplete: ((Boolean) -> Unit)? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            val res = musicRepository.recoverLegacyPlaylist(localKey)
            _uiState.update { it.copy(isRefreshing = false) }
            onComplete?.invoke(res.isSuccess)
        }
    }

    fun recoverAllLegacyPlaylists(onComplete: ((Int) -> Unit)? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            val res = musicRepository.recoverAllLegacyPlaylists()
            _uiState.update { it.copy(isRefreshing = false, showRecoveryDialog = false) }
            onComplete?.invoke(res.getOrDefault(0))
        }
    }

    fun openDownloadSheet() {
        _uiState.update { it.copy(showDownloadSheet = true) }
    }

    fun closeDownloadSheet() {
        _uiState.update { it.copy(showDownloadSheet = false) }
    }

    fun cancelDownload(trackId: String) {
        downloadManager.cancelDownload(trackId)
    }

    fun cancelAllDownloads() {
        downloadManager.cancelAllDownloads()
    }

    fun downloadTrack(track: Track) {
        downloadManager.downloadTrack(track)
    }

    fun deleteDownloadedTrack(track: Track) {
        viewModelScope.launch {
            downloadManager.removeDownloadedTrack(track.id)
        }
    }
}
