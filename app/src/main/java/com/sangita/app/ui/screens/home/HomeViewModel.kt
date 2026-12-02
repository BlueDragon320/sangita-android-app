package com.sangita.app.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.api.NetworkClient
import com.sangita.app.data.remote.dto.AdminSystemResponseDto
import com.sangita.app.data.remote.dto.UserStatsResponse
import com.sangita.app.domain.model.Playlist
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.SyncRepository
import kotlinx.coroutines.CancellationException
import com.sangita.app.sync.IncompleteSyncException
import com.sangita.app.download.SangitaDownloadManager
import com.sangita.app.player.PlaybackController
import com.sangita.app.sync.TransferFailureState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val username: String = "",
    val connectedDomain: String = "",
    val stats: UserStatsResponse? = null,
    val adminSystem: AdminSystemResponseDto? = null,
    val isAdmin: Boolean = false,
    val isLoading: Boolean = false,
    val isSyncing: Boolean = false,
    val syncError: String? = null,
    val showSettingsSheet: Boolean = false,
    val showDevicesSheet: Boolean = false,
    val showDownloadSheet: Boolean = false,
    val currentTheme: String = UserPreferences.THEME_DARK,
    val errorMessage: String? = null
)

class HomeViewModel(
    val userPreferences: UserPreferences,
    private val networkClient: NetworkClient,
    private val musicRepository: MusicRepository,
    private val syncRepository: SyncRepository,
    val playbackController: PlaybackController,
    val downloadManager: SangitaDownloadManager,
    val deviceSyncManager: com.sangita.app.sync.DeviceSyncManager? = null,
    private val connectivityObserver: com.sangita.app.sync.NetworkConnectivityObserver
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        HomeUiState(
            username = userPreferences.getUsername() ?: "Listener",
            connectedDomain = userPreferences.getServerUrl(),
            isAdmin = userPreferences.getRole().equals("admin", ignoreCase = true),
            currentTheme = userPreferences.getTheme()
        )
    )
    val pendingChanges = syncRepository.getSyncQueueSize().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    val isOnline: StateFlow<Boolean> = connectivityObserver.observe()
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivityObserver.isOnline)

    private val _dataUsageToday = MutableStateFlow("0 B")
    val dataUsageToday: StateFlow<String> = _dataUsageToday.asStateFlow()

    val playbackState = playbackController.playbackState
    val serverUrl: String get() = userPreferences.getServerUrl()
    val token: String? get() = userPreferences.getToken()
    val themeFlow: StateFlow<String> = userPreferences.themeFlow

    val tracksMap: StateFlow<Map<String, Track>> = musicRepository.observeAllTracks()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val playlists: StateFlow<List<Playlist>> = musicRepository.observePlaylists()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val userPlaylists: StateFlow<List<Playlist>> = playlists

    init {
        viewModelScope.launch {
            connectivityObserver.observe().collect { online ->
                if (online) {
                    if (_uiState.value.stats == null) {
                        loadHomeData(force = true)
                    }
                    try {
                        musicRepository.refreshPlaylists()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {}
                }
            }
        }
        loadHomeData()
        viewModelScope.launch {
            try {
                musicRepository.refreshPlaylists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
    }

    fun refreshHome() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, syncError = null) }
            try {
                // 1. Reconnect sync socket if available
                try {
                    deviceSyncManager?.connect()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}

                // 2. Sync pending offline mutations
                try {
                    syncRepository.syncPendingActions().getOrThrow()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}

                // 3. Refresh playlists from server
                try {
                    musicRepository.refreshPlaylists().getOrThrow()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}

                // 4. Force reload user stats and data usage
                loadHomeData(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val isAuthError = e.message?.contains("401") == true || e.message?.contains("Unauthorized", ignoreCase = true) == true
                val message = if (isAuthError) {
                    "Session expired. Please sign in again."
                } else {
                    "Could not refresh home. Check your connection."
                }
                _uiState.update { it.copy(syncError = message) }
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun loadHomeData(force: Boolean = false) {
        if (!force && _uiState.value.stats != null) return
        viewModelScope.launch {
            if (!force && !connectivityObserver.isOnline) {
                _uiState.update { it.copy(isLoading = false) }
                return@launch
            }
            _uiState.update { it.copy(isLoading = true) }
            try {
                val api = networkClient.createApiService()
                val meResp = api.getMeStats()
                val statsResp = if (meResp.code() == 404) {
                    api.getUserStats()
                } else {
                    meResp
                }
                val isAdminRole = userPreferences.getRole().equals("admin", ignoreCase = true)
                val adminSys = if (isAdminRole) {
                    try {
                        val sysResp = api.getAdminSystem()
                        if (sysResp.isSuccessful) sysResp.body() else null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }

                if (statsResp.isSuccessful && statsResp.body() != null) {
                    val stats = statsResp.body()
                    _uiState.update {
                        it.copy(
                            stats = stats,
                            adminSystem = adminSys,
                            isAdmin = isAdminRole,
                            isLoading = false
                        )
                    }
                    if (stats?.dataConsumedToday?.formatted != null) {
                        _dataUsageToday.value = stats.dataConsumedToday.formatted
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            adminSystem = adminSys,
                            isAdmin = isAdminRole,
                            isLoading = false
                        )
                    }
                }

                try {
                    val dataUsageResp = api.getDataUsage()
                    if (dataUsageResp.isSuccessful && dataUsageResp.body() != null) {
                        _dataUsageToday.value = dataUsageResp.body()!!.today.formatted
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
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
                loadHomeData(force = true)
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

    fun openSettingsSheet() {
        _uiState.update {
            it.copy(
                showSettingsSheet = true,
                connectedDomain = userPreferences.getServerUrl(),
                currentTheme = userPreferences.getTheme()
            )
        }
    }

    val devices: StateFlow<List<com.sangita.app.sync.SyncedDevice>> = deviceSyncManager?.devices
        ?: MutableStateFlow(emptyList())

    val transferFailure: StateFlow<TransferFailureState?> = deviceSyncManager?.transferFailure
        ?: MutableStateFlow(null)

    fun clearTransferFailure() {
        deviceSyncManager?.clearTransferFailure()
    }

    fun openDevicesSheet() {
        _uiState.update { it.copy(showDevicesSheet = true) }
    }

    fun closeDevicesSheet() {
        _uiState.update { it.copy(showDevicesSheet = false) }
    }

    fun refreshDevices() {
        deviceSyncManager?.refreshDevices()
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
        closeDevicesSheet()
    }

    fun closeSettingsSheet() {
        _uiState.update { it.copy(showSettingsSheet = false) }
    }

    fun setTheme(theme: String) {
        userPreferences.setTheme(theme)
        _uiState.update { it.copy(currentTheme = theme) }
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
                    loadHomeData()
                    onResult(true, "Successfully connected to $normalized")
                } else {
                    onResult(true, "Saved domain: $normalized (HTTP ${resp.code()})")
                }
            } catch (e: Exception) {
                onResult(false, "Could not reach server: ${e.localizedMessage ?: "Connection error"}")
            }
        }
    }

    fun quickShuffle() {
        viewModelScope.launch {
            val playlists = musicRepository.observePlaylists().firstOrNull() ?: emptyList()
            val allTracks = playlists.flatMap { it.tracks }.ifEmpty {
                musicRepository.observeTracks("Library").firstOrNull() ?: emptyList()
            }
            if (allTracks.isNotEmpty()) {
                val shuffled = allTracks.shuffled()
                playbackController.playTrack(shuffled.first(), shuffled)
            }
        }
    }

    fun logout(onLoggedOut: () -> Unit) {
        musicRepository.clearMemoryCache()
        deviceSyncManager?.disconnect()
        deviceSyncManager?.resetSyncState()
        playbackController.resetPlayback()
        userPreferences.clearAuth()
        onLoggedOut()
    }

    fun playTrack(track: Track, queue: List<Track> = listOf(track)) {
        playbackController.playTrack(track, queue)
    }

    fun toggleFavorite(track: Track) {
        viewModelScope.launch {
            musicRepository.toggleFavorite(track)
        }
    }

    val activeDownloads = downloadManager.activeDownloads
    val activeDownloadsCount = downloadManager.activeDownloadsCount
    val totalDownloadSpeed = downloadManager.totalSpeedBytesPerSec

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

    fun addTrackToPlaylist(playlist: Playlist, track: Track, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val result = musicRepository.addTrackToPlaylist(playlist.id, track)
            onComplete(result.isSuccess)
        }
    }

    fun createPlaylist(
        title: String,
        description: String? = null,
        isPublic: Boolean = false,
        onCreated: (Playlist) -> Unit = {}
    ) {
        viewModelScope.launch {
            val result = musicRepository.createPlaylist(title = title, description = description, isPublic = isPublic)
            result.getOrNull()?.let { onCreated(it) }
        }
    }
}
