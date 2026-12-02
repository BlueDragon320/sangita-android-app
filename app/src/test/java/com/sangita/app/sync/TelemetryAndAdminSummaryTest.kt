package com.sangita.app.sync

import com.sangita.app.data.local.dao.PlaybackEventDao
import com.sangita.app.data.local.dao.PlaylistDao
import com.sangita.app.data.local.dao.SyncQueueDao
import com.sangita.app.data.local.entity.PlaybackEventEntity
import com.sangita.app.data.local.entity.SyncQueueEntity
import com.sangita.app.data.local.preferences.UserPreferences
import com.sangita.app.data.remote.api.AuthInterceptor
import com.sangita.app.data.remote.api.NetworkClient
import com.sangita.app.data.remote.api.SangitaApiService
import com.sangita.app.data.remote.dto.AdminSystemResponseDto
import com.sangita.app.data.remote.dto.SearchEventDto
import com.sangita.app.data.remote.dto.StatsBatchEventDto
import com.sangita.app.data.remote.dto.StatsBatchRequest
import com.sangita.app.data.remote.dto.StatsBatchResponse
import com.sangita.app.data.remote.dto.StatsPingRequest
import com.sangita.app.data.remote.dto.UserStatsResponse
import com.sangita.app.data.repository.SyncRepositoryImpl
import com.sangita.app.domain.model.SyncActionType
import com.sangita.app.domain.model.Track
import com.sangita.app.domain.repository.MusicRepository
import com.sangita.app.domain.repository.SyncRepository
import com.sangita.app.download.SangitaDownloadManager
import com.sangita.app.player.PlaybackController
import com.sangita.app.ui.screens.home.HomeViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryAndAdminSummaryTest {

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
    fun `PlaybackController buildPlaybackEvent calculates completionPct, early skip, seekCount, and sourceContext`() {
        val track = Track(id = "Rock/Song.mp3", title = "Song", artist = "Artist", playlist = "Rock", durationSeconds = 200.0)

        // Early skip (< 30s)
        val earlySkip = PlaybackController.buildPlaybackEvent(
            track = track,
            elapsedSec = 15,
            durationMs = 200_000L,
            positionMs = 15_000L,
            seekCount = 1,
            sourceContext = PlaybackController.SOURCE_SEARCH,
            isComplete = false,
            deviceId = "dev-1",
            deviceName = "Pixel",
            timestamp = "2026-12-02 10:00:00"
        )!!
        assertTrue(earlySkip.skipped)
        assertEquals(7.5f, earlySkip.completionPct, 0.1f)
        assertEquals(1, earlySkip.seekCount)
        assertEquals("search", earlySkip.sourceContext)
        assertEquals("android", earlySkip.clientApp)

        // Long track skipped at 40s (< 25% of 200s) -> skipped = true
        val pctSkip = PlaybackController.buildPlaybackEvent(
            track = track,
            elapsedSec = 40,
            durationMs = 200_000L,
            positionMs = 40_000L,
            seekCount = 0,
            sourceContext = PlaybackController.SOURCE_PLAYLIST,
            isComplete = false,
            deviceId = "dev-1",
            deviceName = "Pixel",
            timestamp = "2026-12-02 10:01:00"
        )!!
        assertTrue(pctSkip.skipped)
        assertEquals(20.0f, pctSkip.completionPct, 0.1f)

        // Completed track -> 100%, skipped = false
        val completed = PlaybackController.buildPlaybackEvent(
            track = track,
            elapsedSec = 200,
            durationMs = 200_000L,
            positionMs = 200_000L,
            seekCount = 3,
            sourceContext = PlaybackController.SOURCE_SYNC_HANDOFF,
            isComplete = true,
            deviceId = "dev-1",
            deviceName = "Pixel",
            timestamp = "2026-12-02 10:05:00"
        )!!
        assertFalse(completed.skipped)
        assertEquals(100f, completed.completionPct, 0.01f)
        assertEquals(3, completed.seekCount)
        assertEquals("sync_handoff", completed.sourceContext)
    }

    @Test
    fun `SyncRepositoryImpl batches playback and search events via POST api stats batch and falls back on 404`() = runTest {
        val prefs = UserPreferences(null).apply {
            setServerUrl("https://music.sangita.test")
            setUsername("alice")
        }
        val accountKey = prefs.getAccountKey()
        val playbackEvents = mutableListOf(
            PlaybackEventEntity(
                id = 1L,
                trackId = "Rock/Song.mp3",
                playlist = "Rock",
                durationSec = 45,
                deviceId = "dev-1",
                deviceName = "Pixel",
                timestamp = "2026-12-02 10:00:00",
                completionPct = 50f,
                skipped = false,
                seekCount = 2,
                sourceContext = "search"
            )
        )
        val searchAction = SyncQueueEntity(
            id = 99L,
            accountKey = accountKey,
            actionType = SyncActionType.SEARCH_EVENT,
            payloadJson = SyncPayloadSerialization.encodeSearchEvent(
                SearchEventDto(query = "karma", normalizedQuery = "karma", resultCount = 3, clickedType = "track", clickedId = "Rock/Song.mp3")
            )
        )

        val playbackDao = mockk<PlaybackEventDao>(relaxed = true)
        coEvery { playbackDao.getUnsyncedEvents() } answers { playbackEvents.filter { !it.synced } }
        coEvery { playbackDao.markSynced(any()) } answers {
            val ids = firstArg<List<Long>>().toSet()
            playbackEvents.replaceAll { if (it.id in ids) it.copy(synced = true) else it }
        }

        val queue = mutableListOf(searchAction)
        val syncQueueDao = mockk<SyncQueueDao>(relaxed = true)
        coEvery { syncQueueDao.getPendingActions(accountKey) } answers { queue.toList() }
        coEvery { syncQueueDao.deleteAction(any()) } answers {
            val id = firstArg<Long>()
            queue.removeAll { it.id == id }
        }
        coEvery { syncQueueDao.getQueueSize(accountKey) } answers { queue.size }

        val api = mockk<SangitaApiService>(relaxed = true)
        val batchSlot = slot<StatsBatchRequest>()
        coEvery { api.postStatsBatch(capture(batchSlot)) } returns Response.success(
            StatsBatchResponse(status = "ok", eventsProcessed = 1, searchEventsProcessed = 1)
        )

        val networkClient = spyk(NetworkClient(prefs))
        every { networkClient.createApiService() } returns api
        every { networkClient.createApiService(any()) } returns api

        val syncRepo = SyncRepositoryImpl(
            syncQueueDao = syncQueueDao,
            playbackEventDao = playbackDao,
            networkClient = networkClient,
            playlistDao = mockk<PlaylistDao>(relaxed = true),
            userPreferences = prefs
        )

        val res = syncRepo.syncPendingActions()
        assertTrue(res.isSuccess)
        assertEquals(1, batchSlot.captured.events.size)
        assertEquals("search", batchSlot.captured.events[0].sourceContext)
        assertEquals(2, batchSlot.captured.events[0].seekCount)
        assertEquals(1, batchSlot.captured.searchEvents.size)
        assertEquals("karma", batchSlot.captured.searchEvents[0].query)
        assertTrue(playbackEvents[0].synced)
        assertTrue(queue.isEmpty())

        // Fallback test on 404
        playbackEvents[0] = playbackEvents[0].copy(synced = false)
        coEvery { api.postStatsBatch(any()) } returns Response.error(404, "{}".toResponseBody("application/json".toMediaType()))
        coEvery { api.pingStats(any()) } returns Response.success(mapOf("status" to "ok"))

        val fallbackRes = syncRepo.syncPendingActions()
        assertTrue(fallbackRes.isSuccess)
        coVerify(exactly = 1) { api.pingStats(match { it.trackId == "Rock/Song.mp3" }) }
        assertTrue(playbackEvents[0].synced)
    }

    @Test
    fun `HomeViewModel loads me stats with fallback and gates Admin Summary on admin role`() = runTest {
        val prefs = UserPreferences(null).apply {
            setServerUrl("https://music.sangita.test")
            setUsername("adminUser")
            setRole("admin")
        }
        val api = mockk<SangitaApiService>(relaxed = true)
        coEvery { api.getMeStats() } returns Response.error(404, "{}".toResponseBody("application/json".toMediaType()))
        coEvery { api.getUserStats() } returns Response.success(UserStatsResponse(username = "adminUser", totalPlays = 42))
        val adminSystemJson = """
            {
              "cpu": {"percent": 24.5, "cores": 4, "budget_cores": 4},
              "memory": {"used_gb": 2.0, "total_gb": 6.0, "budget_gb": 6.0, "percent": 33.3, "budget_pct": 33.3},
              "database": {"db_size_bytes": 1048576, "wal_size_bytes": 262144, "total_bytes": 1310720},
              "redis": {"status": "ok", "connected": true, "latency_ms": 1.2},
              "sync_server": {"status": "ok", "active_devices": 3, "handoff_success": 12, "handoff_failed": 1, "handoff_rate_pct": 92.3},
              "lyrics_worker": {"running": true, "queued": 5, "processed": 40, "total": 45},
              "live_sessions": 3,
              "plays_today": 19
            }
        """.trimIndent()
        val parsedAdminSystem = NetworkClient(prefs).json.decodeFromString(
            AdminSystemResponseDto.serializer(),
            adminSystemJson
        )
        coEvery { api.getAdminSystem() } returns Response.success(parsedAdminSystem)

        val networkClient = spyk(NetworkClient(prefs))
        every { networkClient.createApiService() } returns api
        every { networkClient.createApiService(any()) } returns api
        val connectivity = mockk<NetworkConnectivityObserver>(relaxed = true)
        every { connectivity.isOnline } returns true
        every { connectivity.observe() } returns flowOf(true)
        val musicRepo = mockk<MusicRepository>(relaxed = true)
        every { musicRepo.observeAllTracks() } returns flowOf(emptyList())
        every { musicRepo.observePlaylists() } returns flowOf(emptyList())
        val syncRepo = mockk<SyncRepository>(relaxed = true)
        every { syncRepo.getSyncQueueSize() } returns flowOf(0)
        val playbackController = mockk<PlaybackController>(relaxed = true)
        every { playbackController.playbackState } returns MutableStateFlow(com.sangita.app.domain.model.PlaybackState())
        val downloadManager = mockk<SangitaDownloadManager>(relaxed = true)
        every { downloadManager.activeDownloads } returns MutableStateFlow(emptyList())
        every { downloadManager.activeDownloadsCount } returns MutableStateFlow(0)
        every { downloadManager.totalSpeedBytesPerSec } returns MutableStateFlow(0L)

        val adminVm = HomeViewModel(prefs, networkClient, musicRepo, syncRepo, playbackController, downloadManager, null, connectivity)
        advanceUntilIdle()

        assertEquals(42, adminVm.uiState.value.stats?.totalPlays)
        assertNotNull(adminVm.uiState.value.adminSystem)
        assertEquals(3, adminVm.uiState.value.adminSystem?.effectiveLiveSessions)
        assertEquals(19, adminVm.uiState.value.adminSystem?.effectiveTodayPlays)
        assertEquals(24.5, adminVm.uiState.value.adminSystem!!.effectiveCpuPct, 0.01)
        assertEquals(2.0, adminVm.uiState.value.adminSystem!!.effectiveRamUsedGb, 0.01)
        assertEquals(6.0, adminVm.uiState.value.adminSystem!!.effectiveRamTotalGb, 0.01)
        assertTrue(adminVm.uiState.value.adminSystem!!.redis.connected)
        assertEquals(5, adminVm.uiState.value.adminSystem!!.lyricsWorker.queued)

        // Non-admin user never fetches or displays Admin Summary
        prefs.setRole("user")
        val userVm = HomeViewModel(prefs, networkClient, musicRepo, syncRepo, playbackController, downloadManager, null, connectivity)
        advanceUntilIdle()
        assertFalse(userVm.uiState.value.isAdmin)
        assertNull(userVm.uiState.value.adminSystem)
    }

    @Test
    fun `NetworkClient encodes default telemetry fields and AuthInterceptor sets X-Client-App android`() {
        val prefs = UserPreferences(null).apply {
            setServerUrl("https://music.sangita.test")
            setToken("test-token")
        }
        val client = NetworkClient(prefs)

        val pingJson = client.json.encodeToString(
            StatsPingRequest.serializer(),
            StatsPingRequest(
                trackId = "Rock/Song.mp3",
                playlist = "Rock",
                deviceId = "dev-1",
                deviceName = "Pixel",
                durationSec = 42
            )
        )
        assertTrue(pingJson.contains("\"client_app\":\"android\""))
        assertTrue(pingJson.contains("\"device_type\":\"mobile\""))
        assertTrue(pingJson.contains("\"os\":\"Android\""))

        val batchEventJson = client.json.encodeToString(
            StatsBatchEventDto.serializer(),
            StatsBatchEventDto(
                trackId = "Rock/Song.mp3",
                playlist = "Rock",
                durationSec = 42,
                deviceId = "dev-1",
                deviceName = "Pixel",
                timestamp = "2026-12-02 10:00:00"
            )
        )
        assertTrue(batchEventJson.contains("\"client_app\":\"android\""))
        assertTrue(batchEventJson.contains("\"source_context\":\"home\""))
        assertTrue(batchEventJson.contains("\"skipped\":false"))
        assertTrue(batchEventJson.contains("\"seek_count\":0"))
        assertTrue(batchEventJson.contains("\"completion_pct\":0.0"))

        val batchResp = client.json.decodeFromString(
            StatsBatchResponse.serializer(),
            """{"status":"ok","events_processed":4,"search_events_processed":2}"""
        )
        assertEquals(4, batchResp.eventsProcessed)
        assertEquals(2, batchResp.searchEventsProcessed)

        val interceptor = AuthInterceptor(prefs)
        val reqSlot = slot<okhttp3.Request>()
        val chain = mockk<okhttp3.Interceptor.Chain>()
        val initialReq = okhttp3.Request.Builder().url("https://music.sangita.test/api/v2/search?q=karma").build()
        every { chain.request() } returns initialReq
        every { chain.proceed(capture(reqSlot)) } answers {
            okhttp3.Response.Builder()
                .request(reqSlot.captured)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }
        interceptor.intercept(chain)
        assertEquals("android", reqSlot.captured.header("X-Client-App"))
    }
}
