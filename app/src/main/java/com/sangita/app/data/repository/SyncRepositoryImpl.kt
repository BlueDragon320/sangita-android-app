package com.sangita.app.data.repository

import com.sangita.app.data.local.dao.PlaybackEventDao
import com.sangita.app.data.local.dao.PlaylistDao
import com.sangita.app.data.local.dao.SyncQueueDao
import com.sangita.app.data.local.entity.SyncQueueEntity
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.api.NetworkClient
import com.sangita.app.data.remote.dto.SearchClickRequest
import com.sangita.app.data.remote.dto.SearchEventDto
import com.sangita.app.data.remote.dto.StatsBatchEventDto
import com.sangita.app.data.remote.dto.StatsBatchRequest
import com.sangita.app.data.remote.dto.StatsPingRequest
import com.sangita.app.domain.model.SyncActionType
import com.sangita.app.domain.repository.SyncRepository
import com.sangita.app.sync.ActionExecutionResult
import com.sangita.app.sync.AddTrackPayload
import com.sangita.app.sync.ClonePlaylistPayload
import com.sangita.app.sync.CreatePlaylistPayload
import com.sangita.app.sync.DeletePlaylistPayload
import com.sangita.app.sync.IncompleteSyncException
import com.sangita.app.sync.RemoveTrackPayload
import com.sangita.app.sync.SangitaSyncWorker
import com.sangita.app.sync.SyncPayloadSerialization
import com.sangita.app.sync.ToggleFavoritePayload
import com.sangita.app.sync.UpdatePlaylistPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SyncRepositoryImpl(
    private val syncQueueDao: SyncQueueDao,
    private val playbackEventDao: PlaybackEventDao,
    private val networkClient: NetworkClient,
    private val playlistDao: PlaylistDao? = null,
    private val userPreferences: UserPreferences? = null
) : SyncRepository {

    override suspend fun enqueueAction(type: SyncActionType, payloadJson: String) = withContext(Dispatchers.IO) {
        val accountKey = userPreferences?.getAccountKey() ?: "default_account"
        syncQueueDao.enqueueAction(
            SyncQueueEntity(
                accountKey = accountKey,
                actionType = type,
                payloadJson = payloadJson
            )
        )
        Unit
    }

    override suspend fun enqueueCreatePlaylist(payload: CreatePlaylistPayload) {
        enqueueAction(SyncActionType.CREATE_PLAYLIST, SyncPayloadSerialization.encodeCreatePlaylist(payload))
    }

    override suspend fun enqueueUpdatePlaylist(payload: UpdatePlaylistPayload) {
        enqueueAction(SyncActionType.UPDATE_PLAYLIST, SyncPayloadSerialization.encodeUpdatePlaylist(payload))
    }

    override suspend fun enqueueDeletePlaylist(payload: DeletePlaylistPayload) {
        enqueueAction(SyncActionType.DELETE_PLAYLIST, SyncPayloadSerialization.encodeDeletePlaylist(payload))
    }

    override suspend fun enqueueAddTrack(payload: AddTrackPayload) {
        enqueueAction(SyncActionType.ADD_TRACK, SyncPayloadSerialization.encodeAddTrack(payload))
    }

    override suspend fun enqueueRemoveTrack(payload: RemoveTrackPayload) {
        enqueueAction(SyncActionType.REMOVE_TRACK, SyncPayloadSerialization.encodeRemoveTrack(payload))
    }

    override suspend fun enqueueClonePlaylist(payload: ClonePlaylistPayload) {
        enqueueAction(SyncActionType.CLONE_PLAYLIST, SyncPayloadSerialization.encodeClonePlaylist(payload))
    }

    override suspend fun enqueueToggleFavorite(payload: ToggleFavoritePayload) {
        enqueueAction(SyncActionType.TOGGLE_FAVORITE, SyncPayloadSerialization.encodeToggleFavorite(payload))
    }

    override fun getSyncQueueSize(): Flow<Int> {
        val accountKey = userPreferences?.getAccountKey() ?: "default_account"
        return syncQueueDao.observeQueueSize(accountKey)
    }

    override suspend fun syncPendingActions(): Result<Int> = SyncSerialization.mutex.withLock { withContext(Dispatchers.IO) {
        try {
            val api = networkClient.createApiService()
            val accountKey = userPreferences?.getAccountKey() ?: "default_account"
            // Flush offline playback telemetry events and queued search events in a single batch
            val unsyncedEvents = playbackEventDao.getUnsyncedEvents()
            val pendingSearchActions = syncQueueDao.getPendingActions(accountKey)
                .filter { it.actionType == SyncActionType.SEARCH_EVENT }
            val decodedSearchEvents = mutableListOf<Pair<SyncQueueEntity, SearchEventDto>>()
            for (sa in pendingSearchActions) {
                try {
                    decodedSearchEvents.add(sa to SyncPayloadSerialization.decodeSearchEvent(sa.payloadJson))
                } catch (_: Exception) {
                    syncQueueDao.markActionFailed(sa.id, "Corrupt SEARCH_EVENT payload", System.currentTimeMillis())
                }
            }

            if (unsyncedEvents.isNotEmpty() || decodedSearchEvents.isNotEmpty()) {
                val batchReq = StatsBatchRequest(
                    events = unsyncedEvents.map { ev ->
                        StatsBatchEventDto(
                            trackId = ev.trackId,
                            playlist = ev.playlist,
                            durationSec = ev.durationSec,
                            deviceId = ev.deviceId,
                            deviceName = ev.deviceName,
                            deviceType = ev.deviceType,
                            browser = ev.browser,
                            os = ev.os,
                            timestamp = ev.timestamp,
                            completionPct = ev.completionPct,
                            skipped = ev.skipped,
                            seekCount = ev.seekCount,
                            sourceContext = ev.sourceContext,
                            clientApp = ev.clientApp
                        )
                    },
                    searchEvents = decodedSearchEvents.map { it.second }
                )

                var batchHandled = false
                var fallbackToLegacyPing = false
                try {
                    val batchResp = api.postStatsBatch(batchReq)
                    if (batchResp.isSuccessful) {
                        batchHandled = true
                        if (unsyncedEvents.isNotEmpty()) {
                            playbackEventDao.markSynced(unsyncedEvents.map { it.id })
                        }
                        for ((sa, _) in decodedSearchEvents) {
                            syncQueueDao.deleteAction(sa.id)
                        }
                    } else if (batchResp.code() == 404) {
                        fallbackToLegacyPing = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Transient network failure; keep unsynced for next retry
                }

                if (!batchHandled && fallbackToLegacyPing) {
                    val syncedIds = mutableListOf<Long>()
                    for (ev in unsyncedEvents) {
                        try {
                            val pingResp = api.pingStats(
                                StatsPingRequest(
                                    trackId = ev.trackId,
                                    playlist = ev.playlist,
                                    deviceId = ev.deviceId,
                                    deviceName = ev.deviceName,
                                    deviceType = ev.deviceType,
                                    browser = ev.browser,
                                    os = ev.os,
                                    durationSec = ev.durationSec
                                )
                            )
                            if (pingResp.isSuccessful) {
                                syncedIds.add(ev.id)
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                    }
                    if (syncedIds.isNotEmpty()) {
                        playbackEventDao.markSynced(syncedIds)
                    }

                    for ((sa, se) in decodedSearchEvents) {
                        try {
                            if (!se.clickedType.isNullOrBlank() && !se.clickedId.isNullOrBlank()) {
                                val clickResp = api.reportSearchClickV2(
                                    SearchClickRequest(
                                        query = se.query,
                                        clickedType = se.clickedType,
                                        clickedId = se.clickedId,
                                        resultCount = se.resultCount,
                                        clientApp = se.clientApp
                                    )
                                )
                                if (clickResp.isSuccessful || clickResp.code() == 404) {
                                    syncQueueDao.deleteAction(sa.id)
                                }
                            } else {
                                syncQueueDao.deleteAction(sa.id)
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                    }
                }
            }

            val summary = SangitaSyncWorker.executeSyncQueue(
                apiService = api,
                playlistDao = playlistDao,
                syncQueueDao = syncQueueDao,
                accountKey = accountKey
            )

            if (summary.failed > 0 || summary.skipped > 0 || summary.totalRemaining > 0) {
                Result.failure(
                    IncompleteSyncException(
                        "Sync incomplete: ${summary.failed} failed, ${summary.skipped} pending/skipped, ${summary.totalRemaining} remaining"
                    )
                )
            } else {
                Result.success(summary.processed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    } }

    override fun observeFailedActions(accountKey: String): Flow<List<SyncQueueEntity>> {
        return syncQueueDao.observeFailedActions(accountKey)
    }

    override suspend fun retryFailedAction(id: Long) = withContext(Dispatchers.IO) {
        syncQueueDao.retryFailedAction(id)
    }

    override suspend fun dismissFailedAction(id: Long) = withContext(Dispatchers.IO) {
        syncQueueDao.dismissFailedAction(id)
    }
}
