package com.sangita.app.sync

import android.util.Log
import com.sangita.app.data.local.preferences.UserPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import io.socket.client.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DevicePlaybackTransferTest {

    private val userPreferences: UserPreferences = mockk(relaxed = true)
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var syncManager: DeviceSyncManager

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<Throwable>()) } returns 0
        every { Log.v(any(), any()) } returns 0

        every { userPreferences.serverUrlFlow } returns MutableStateFlow("")
        every { userPreferences.tokenFlow } returns MutableStateFlow(null)
        every { userPreferences.getServerUrl() } returns ""
        every { userPreferences.getToken() } returns null
        every { userPreferences.getOrCreateDeviceId() } returns "phone-device-id"

        syncManager = DeviceSyncManager(userPreferences, scope)
    }

    @After
    fun tearDown() {
        syncManager.resetSyncState()
    }

    @Test
    fun `transferPlayback to other device keeps local device active until confirmation`() {
        var otherDeviceCallbackInvoked = false
        syncManager.onOtherDeviceActiveCallback = { _, _ ->
            otherDeviceCallbackInvoked = true
        }

        // Initially simulate phone is the active device
        syncManager.claimActiveDevice(positionMs = 12000L, trackId = "track_1")
        assertTrue(syncManager.isActiveDevice.value)
        assertEquals("phone-device-id", syncManager.activeDeviceId.value)

        // Initiate transfer to remote web device
        syncManager.transferPlayback(targetDeviceId = "web-desktop-1", positionMs = 12000L, trackId = "track_1")

        // Phone must NOT eagerly halt playback or switch active device before confirmation
        assertTrue("Local device must remain active until confirmed", syncManager.isActiveDevice.value)
        assertFalse("onOtherDeviceActiveCallback must not be called eagerly", otherDeviceCallbackInvoked)
        assertNull(syncManager.transferFailure.value)
    }

    @Test
    fun `transfer failure state can be cleared`() {
        syncManager.claimActiveDevice()
        assertTrue(syncManager.isActiveDevice.value)

        syncManager.transferPlayback(targetDeviceId = "web-desktop-1")
        assertTrue(syncManager.isActiveDevice.value)

        syncManager.clearTransferFailure()
        assertNull(syncManager.transferFailure.value)
    }

    @Test
    fun `TRANSFER_FAILED on active phone keeps phone active and retryAction re-emits transfer`() {
        val mockSocket: Socket = mockk(relaxed = true)
        syncManager.attachSocketForTesting(mockSocket)

        syncManager.claimActiveDevice(positionMs = 15000L, durationMs = 240000L, trackId = "track_active_1")
        assertTrue(syncManager.isActiveDevice.value)
        assertEquals("phone-device-id", syncManager.activeDeviceId.value)

        syncManager.transferPlayback(
            targetDeviceId = "speaker-offline",
            positionMs = 15000L,
            durationMs = 240000L,
            trackId = "track_active_1"
        )

        syncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-offline")
                .put("error", "Target device is offline")
                .put("retryable", true)
        )

        assertTrue("Active phone must stay active after TRANSFER_FAILED", syncManager.isActiveDevice.value)
        assertEquals("phone-device-id", syncManager.activeDeviceId.value)

        val failure = syncManager.transferFailure.value
        assertNotNull(failure)
        assertEquals("speaker-offline", failure?.targetDeviceId)
        assertEquals("Target device is offline", failure?.error)
        assertTrue(failure?.retryable == true)

        failure!!.retryAction()
        assertNull(syncManager.transferFailure.value)
        verify(exactly = 2) {
            mockSocket.emit(
                "TRANSFER_PLAYBACK",
                match<JSONObject> { it.optString("targetDeviceId") == "speaker-offline" }
            )
        }
    }

    @Test
    fun `TRANSFER_FAILED on passive remote-control phone preserves speaker-1 as active owner`() {
        val mockSocket: Socket = mockk(relaxed = true)
        syncManager.attachSocketForTesting(mockSocket)

        // Server reports speaker-1 is currently active
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-1")
                .put("trackId", "track_remote_1")
                .put("positionMs", 42000L)
                .put("durationMs", 180000L)
                .put("isPlaying", true)
        )
        assertFalse(syncManager.isActiveDevice.value)
        assertEquals("speaker-1", syncManager.activeDeviceId.value)

        // Passive phone requests transfer from speaker-1 to speaker-2
        syncManager.transferPlayback(
            targetDeviceId = "speaker-2",
            positionMs = 42000L,
            durationMs = 180000L,
            trackId = "track_remote_1"
        )

        // Transfer fails
        syncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-2")
                .put("error", "speaker-2 did not respond")
                .put("retryable", true)
        )

        // Phone MUST remain passive and activeDeviceId MUST remain speaker-1
        assertFalse("Passive remote phone must stay passive on TRANSFER_FAILED", syncManager.isActiveDevice.value)
        assertEquals("speaker-1", syncManager.activeDeviceId.value)

        val failure = syncManager.transferFailure.value
        assertNotNull(failure)
        assertEquals("speaker-2", failure?.targetDeviceId)
        assertEquals("speaker-2 did not respond", failure?.error)

        // Retry still targets speaker-2 and preserves passive ownership if it fails again
        failure!!.retryAction()
        assertNull(syncManager.transferFailure.value)
        verify(exactly = 2) {
            mockSocket.emit(
                "TRANSFER_PLAYBACK",
                match<JSONObject> { it.optString("targetDeviceId") == "speaker-2" }
            )
        }
    }

    @Test
    fun `unrelated handoff for speaker-3 while transferring to speaker-2 updates owner without confirming speaker-2`() {
        val mockSocket: Socket = mockk(relaxed = true)
        syncManager.attachSocketForTesting(mockSocket)

        // Speaker-1 is initially playing
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-1")
                .put("trackId", "track_1")
                .put("positionMs", 10000L)
                .put("isPlaying", true)
        )
        assertFalse(syncManager.isActiveDevice.value)
        assertEquals("speaker-1", syncManager.activeDeviceId.value)

        // Passive phone requests transfer to speaker-2
        syncManager.transferPlayback(
            targetDeviceId = "speaker-2",
            positionMs = 10000L,
            durationMs = 180000L,
            trackId = "track_1"
        )
        assertEquals("speaker-2", syncManager.pendingTransferTargetId)

        // Unrelated handoff for speaker-3 arrives (isTransferHandoff = true)
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-3")
                .put("originDeviceId", "speaker-3")
                .put("trackId", "track_1")
                .put("positionMs", 10500L)
                .put("isPlaying", true)
                .put("isTransferHandoff", true)
        )

        // speaker-3 becomes displayed owner, phone stays passive, speaker-2 is NOT marked confirmed
        assertEquals("speaker-3", syncManager.activeDeviceId.value)
        assertFalse(syncManager.isActiveDevice.value)
        assertEquals("speaker-2", syncManager.pendingTransferTargetId)
        assertEquals("speaker-3", syncManager.pendingTransferPreviousActiveDeviceId)
    }

    @Test
    fun `late TRANSFER_FAILED after confirmation or superseded transfer is ignored`() {
        val mockSocket: Socket = mockk(relaxed = true)
        syncManager.attachSocketForTesting(mockSocket)

        // 1. Transfer to speaker-2 is confirmed -> pendingTransferTargetId cleared
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-1")
                .put("trackId", "track_1")
                .put("isPlaying", true)
        )
        syncManager.transferPlayback(targetDeviceId = "speaker-2", trackId = "track_1")
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-2")
                .put("originDeviceId", "phone-device-id")
                .put("trackId", "track_1")
                .put("isPlaying", true)
                .put("isTransferHandoff", true)
        )
        assertNull(syncManager.pendingTransferTargetId)
        assertEquals("speaker-2", syncManager.activeDeviceId.value)

        // Late TRANSFER_FAILED arrives after transfer cleared -> ignored
        syncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-2")
                .put("error", "Timed out")
                .put("retryable", true)
        )
        assertNull("Late TRANSFER_FAILED after clear must be ignored", syncManager.transferFailure.value)
        assertEquals("speaker-2", syncManager.activeDeviceId.value)

        // 2. Transfer to speaker-2 is superseded by transfer to speaker-3
        syncManager.transferPlayback(targetDeviceId = "speaker-2", trackId = "track_1")
        syncManager.transferPlayback(targetDeviceId = "speaker-3", trackId = "track_1")
        assertEquals("speaker-3", syncManager.pendingTransferTargetId)

        // Stale TRANSFER_FAILED for speaker-2 arrives -> ignored
        syncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-2")
                .put("error", "speaker-2 unreachable")
                .put("retryable", true)
        )
        assertNull("Stale TRANSFER_FAILED for superseded target must be ignored", syncManager.transferFailure.value)
        assertEquals("speaker-3", syncManager.pendingTransferTargetId)
        assertEquals("speaker-2", syncManager.activeDeviceId.value)
    }

    @Test
    fun `matched TRANSFER_FAILED for speaker-2 after unrelated speaker-3 handoff preserves speaker-3 and retries speaker-2`() {
        val mockSocket: Socket = mockk(relaxed = true)
        syncManager.attachSocketForTesting(mockSocket)

        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-1")
                .put("trackId", "track_1")
                .put("positionMs", 25000L)
                .put("durationMs", 200000L)
                .put("isPlaying", true)
        )

        // Passive phone requests transfer to speaker-2
        syncManager.transferPlayback(
            targetDeviceId = "speaker-2",
            positionMs = 25000L,
            durationMs = 200000L,
            trackId = "track_1"
        )

        // Unrelated handoff makes speaker-3 the active owner
        syncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-3")
                .put("trackId", "track_1")
                .put("positionMs", 26000L)
                .put("isPlaying", true)
                .put("isTransferHandoff", true)
        )

        // Matched TRANSFER_FAILED for speaker-2 arrives
        syncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-2")
                .put("error", "speaker-2 failed")
                .put("retryable", true)
        )

        // Must preserve speaker-3 (not clobber back to speaker-1), phone stays passive, Retry targets speaker-2
        assertFalse(syncManager.isActiveDevice.value)
        assertEquals("speaker-3", syncManager.activeDeviceId.value)
        assertNull(syncManager.pendingTransferTargetId)

        val failure = syncManager.transferFailure.value
        assertNotNull(failure)
        assertEquals("speaker-2", failure?.targetDeviceId)
        assertEquals("speaker-2 failed", failure?.error)

        failure!!.retryAction()
        verify(exactly = 2) {
            mockSocket.emit(
                "TRANSFER_PLAYBACK",
                match<JSONObject> { it.optString("targetDeviceId") == "speaker-2" }
            )
        }
    }

    @Test
    fun `stale TRANSFER_FAILED with old attemptId does not fail retry and matching attemptId resolves it`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val emittedPayloads = mutableListOf<JSONObject>()
        val mockSocket: Socket = mockk(relaxed = true)
        every { mockSocket.emit("TRANSFER_PLAYBACK", capture(emittedPayloads)) } returns mockSocket
        testSyncManager.attachSocketForTesting(mockSocket)

        testSyncManager.claimActiveDevice(positionMs = 15000L, durationMs = 240000L, trackId = "track_1")
        testSyncManager.transferPlayback(
            targetDeviceId = "speaker-A",
            positionMs = 15000L,
            durationMs = 240000L,
            trackId = "track_1"
        )

        val attemptId1 = emittedPayloads.last().optString("attemptId")
        assertTrue(attemptId1.isNotBlank())
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId1, testSyncManager.pendingTransferAttemptId)

        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()

        val timeoutFailure = testSyncManager.transferFailure.value
        assertNotNull(timeoutFailure)
        assertEquals("Transfer request timed out", timeoutFailure?.error)
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)

        // Retry transfer to speaker-A -> new attemptId #2
        timeoutFailure!!.retryAction()
        val attemptId2 = emittedPayloads.last().optString("attemptId")
        assertTrue(attemptId2.isNotBlank())
        assertNotEquals(attemptId1, attemptId2)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)
        assertNull(testSyncManager.transferFailure.value)

        // Stale TRANSFER_FAILED for attempt #1 arrives -> retry must remain pending
        testSyncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-A")
                .put("attemptId", attemptId1)
                .put("error", "Attempt 1 failed")
                .put("retryable", true)
        )
        assertNull(testSyncManager.transferFailure.value)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)

        // Matching TRANSFER_FAILED for attempt #2 arrives -> completes as expected
        testSyncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-A")
                .put("attemptId", attemptId2)
                .put("error", "Attempt 2 failed")
                .put("retryable", true)
        )
        val retryFailure = testSyncManager.transferFailure.value
        assertNotNull(retryFailure)
        assertEquals("Attempt 2 failed", retryFailure?.error)
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertTrue(testSyncManager.isActiveDevice.value)

        // Timeout job was cancelled when attempt #2 failed
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        assertEquals("Attempt 2 failed", testSyncManager.transferFailure.value?.error)

        testSyncManager.resetSyncState()
    }

    @Test
    fun `late PLAYBACK_STATE_CHANGED with old attemptId updates state without clearing retry pending`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val emittedPayloads = mutableListOf<JSONObject>()
        val mockSocket: Socket = mockk(relaxed = true)
        every { mockSocket.emit("TRANSFER_PLAYBACK", capture(emittedPayloads)) } returns mockSocket
        testSyncManager.attachSocketForTesting(mockSocket)

        testSyncManager.claimActiveDevice(positionMs = 10000L, durationMs = 200000L, trackId = "track_1")
        testSyncManager.transferPlayback(
            targetDeviceId = "speaker-A",
            positionMs = 10000L,
            durationMs = 200000L,
            trackId = "track_1"
        )
        val attemptId1 = emittedPayloads.last().optString("attemptId")
        assertTrue(attemptId1.isNotBlank())

        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        val timeoutFailure = testSyncManager.transferFailure.value
        assertNotNull(timeoutFailure)

        // Retry -> attemptId #2
        timeoutFailure!!.retryAction()
        val attemptId2 = emittedPayloads.last().optString("attemptId")
        assertNotEquals(attemptId1, attemptId2)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)

        // Late PLAYBACK_STATE_CHANGED for attempt #1 arrives -> state updates, retry stays pending
        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-A")
                .put("originDeviceId", "phone-device-id")
                .put("attemptId", attemptId1)
                .put("isTransferHandoff", true)
                .put("trackId", "track_1")
                .put("positionMs", 33000L)
                .put("isPlaying", true)
        )

        assertEquals("speaker-A", testSyncManager.activeDeviceId.value)
        assertFalse(testSyncManager.isActiveDevice.value)
        assertEquals("track_1", testSyncManager.remotePlaybackState.value?.trackId)
        assertEquals(33000L, testSyncManager.remotePlaybackState.value?.positionMs)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)
        assertEquals("speaker-A", testSyncManager.pendingTransferPreviousActiveDeviceId)
        assertFalse(testSyncManager.pendingTransferWasActive)

        // Retry's own PLAYBACK_STATE_CHANGED for attempt #2 arrives -> clears pending cleanly
        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-A")
                .put("originDeviceId", "phone-device-id")
                .put("attemptId", attemptId2)
                .put("isTransferHandoff", true)
                .put("trackId", "track_1")
                .put("positionMs", 34500L)
                .put("isPlaying", true)
        )

        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertNull(testSyncManager.transferFailure.value)
        assertEquals(34500L, testSyncManager.remotePlaybackState.value?.positionMs)

        // Ensure cancelled timeout job does not fire later
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        assertNull(testSyncManager.transferFailure.value)

        testSyncManager.resetSyncState()
    }

    @Test
    fun `legacy PLAYBACK_STATE_CHANGED and TRANSFER_FAILED without attemptId still resolve pending transfer`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val mockSocket: Socket = mockk(relaxed = true)
        testSyncManager.attachSocketForTesting(mockSocket)

        // 1. Legacy TRANSFER_FAILED without attemptId resolves pending transfer
        testSyncManager.claimActiveDevice(positionMs = 5000L, trackId = "track_legacy")
        testSyncManager.transferPlayback(targetDeviceId = "speaker-legacy-1", positionMs = 5000L, trackId = "track_legacy")
        assertNotNull(testSyncManager.pendingTransferAttemptId)

        testSyncManager.handleTransferFailed(
            JSONObject()
                .put("targetDeviceId", "speaker-legacy-1")
                .put("error", "Legacy transfer failed")
                .put("retryable", true)
        )
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertEquals("Legacy transfer failed", testSyncManager.transferFailure.value?.error)

        // 2. Legacy PLAYBACK_STATE_CHANGED without attemptId clears pending transfer
        testSyncManager.clearTransferFailure()
        testSyncManager.transferPlayback(targetDeviceId = "speaker-legacy-2", positionMs = 6000L, trackId = "track_legacy")
        assertNotNull(testSyncManager.pendingTransferAttemptId)

        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-legacy-2")
                .put("originDeviceId", "phone-device-id")
                .put("isTransferHandoff", true)
                .put("trackId", "track_legacy")
                .put("positionMs", 6500L)
                .put("isPlaying", true)
        )
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertNull(testSyncManager.transferFailure.value)
        assertEquals("speaker-legacy-2", testSyncManager.activeDeviceId.value)

        // Timeout should have been cancelled cleanly
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        assertNull(testSyncManager.transferFailure.value)

        testSyncManager.resetSyncState()
    }

    @Test
    fun `immediate synchronous success inside emit confirms target and cancels timeout`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val payloadSlot = slot<JSONObject>()
        val mockSocket: Socket = mockk(relaxed = true)
        every { mockSocket.emit("TRANSFER_PLAYBACK", capture(payloadSlot)) } answers {
            val payload = payloadSlot.captured
            if (payload.optString("targetDeviceId") == "speaker-sync") {
                testSyncManager.handlePlaybackStateChanged(
                    JSONObject()
                        .put("activeDeviceId", "speaker-sync")
                        .put("originDeviceId", "phone-device-id")
                        .put("attemptId", payload.optString("attemptId"))
                        .put("isTransferHandoff", true)
                        .put("trackId", "track_sync")
                        .put("positionMs", 21000L)
                        .put("isPlaying", true)
                )
            }
            mockSocket
        }
        testSyncManager.attachSocketForTesting(mockSocket)

        testSyncManager.claimActiveDevice(positionMs = 20000L, durationMs = 180000L, trackId = "track_sync")
        testSyncManager.transferPlayback(
            targetDeviceId = "speaker-sync",
            positionMs = 20000L,
            durationMs = 180000L,
            trackId = "track_sync"
        )

        assertEquals("speaker-sync", testSyncManager.activeDeviceId.value)
        assertFalse(testSyncManager.isActiveDevice.value)
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertNull(testSyncManager.transferFailure.value)

        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()

        assertEquals("speaker-sync", testSyncManager.activeDeviceId.value)
        assertFalse(testSyncManager.isActiveDevice.value)
        assertNull(testSyncManager.transferFailure.value)

        testSyncManager.resetSyncState()
    }

    @Test
    fun `immediate synchronous TRANSFER_FAILED inside emit restores owner and skips remote play and timeout`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val payloadSlot = slot<JSONObject>()
        var remoteEmitCount = 0
        val mockSocket: Socket = mockk(relaxed = true)
        every { mockSocket.emit("TRANSFER_PLAYBACK", capture(payloadSlot)) } answers {
            val payload = payloadSlot.captured
            if (payload.optString("targetDeviceId") == "speaker-offline") {
                remoteEmitCount++
                if (remoteEmitCount == 1) {
                    testSyncManager.handleTransferFailed(
                        JSONObject()
                            .put("targetDeviceId", "speaker-offline")
                            .put("attemptId", payload.optString("attemptId"))
                            .put("error", "Target device unavailable")
                            .put("retryable", true)
                    )
                }
            }
            mockSocket
        }
        testSyncManager.attachSocketForTesting(mockSocket)

        testSyncManager.claimActiveDevice(positionMs = 12000L, durationMs = 180000L, trackId = "track_offline")
        assertTrue(testSyncManager.isActiveDevice.value)
        assertEquals("phone-device-id", testSyncManager.activeDeviceId.value)

        testSyncManager.transferPlayback(
            targetDeviceId = "speaker-offline",
            positionMs = 12000L,
            durationMs = 180000L,
            trackId = "track_offline"
        )

        assertTrue(testSyncManager.isActiveDevice.value)
        assertEquals("phone-device-id", testSyncManager.activeDeviceId.value)
        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)

        val failure = testSyncManager.transferFailure.value
        assertNotNull(failure)
        assertEquals("speaker-offline", failure?.targetDeviceId)
        assertEquals("Target device unavailable", failure?.error)
        assertTrue(failure?.retryable == true)

        verify(exactly = 0) {
            mockSocket.emit("REMOTE_CONTROL", any())
        }

        // Ensure no extra timeout fires after 6 seconds
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        assertEquals("Target device unavailable", testSyncManager.transferFailure.value?.error)

        // Retry action still re-emits transfer
        failure!!.retryAction()
        assertNull(testSyncManager.transferFailure.value)
        assertEquals(2, remoteEmitCount)
        assertEquals("speaker-offline", testSyncManager.pendingTransferTargetId)

        testSyncManager.resetSyncState()
    }

    @Test
    fun `ordinary untagged playback updates and other-requester handoffs do not complete retry`() = runTest {
        val testSyncManager = DeviceSyncManager(userPreferences, backgroundScope)
        runCurrent()

        val emittedPayloads = mutableListOf<JSONObject>()
        val mockSocket: Socket = mockk(relaxed = true)
        every { mockSocket.emit("TRANSFER_PLAYBACK", capture(emittedPayloads)) } returns mockSocket
        testSyncManager.attachSocketForTesting(mockSocket)

        testSyncManager.claimActiveDevice(positionMs = 10000L, durationMs = 200000L, trackId = "track_1")
        testSyncManager.transferPlayback(
            targetDeviceId = "speaker-A",
            positionMs = 10000L,
            durationMs = 200000L,
            trackId = "track_1"
        )
        val attemptId1 = emittedPayloads.last().optString("attemptId")
        assertTrue(attemptId1.isNotBlank())

        // Attempt #1 times out
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        val timeoutFailure = testSyncManager.transferFailure.value
        assertNotNull(timeoutFailure)

        // Retry attempt #2 targets speaker-A
        timeoutFailure!!.retryAction()
        val attemptId2 = emittedPayloads.last().optString("attemptId")
        assertNotEquals(attemptId1, attemptId2)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)

        // 1. Ordinary untagged PLAYBACK_STATE_CHANGED naming speaker-A (isTransferHandoff = false)
        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-A")
                .put("originDeviceId", "speaker-A")
                .put("isTransferHandoff", false)
                .put("trackId", "track_2")
                .put("positionMs", 12000L)
                .put("isPlaying", true)
        )

        assertEquals("speaker-A", testSyncManager.activeDeviceId.value)
        assertFalse(testSyncManager.isActiveDevice.value)
        assertEquals("track_2", testSyncManager.remotePlaybackState.value?.trackId)
        assertEquals(12000L, testSyncManager.remotePlaybackState.value?.positionMs)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)
        assertEquals("speaker-A", testSyncManager.pendingTransferPreviousActiveDeviceId)
        assertFalse(testSyncManager.pendingTransferWasActive)

        // 2. Untagged handoff from another requester (isTransferHandoff = true, originDeviceId = "web-other", no attemptId)
        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-A")
                .put("originDeviceId", "web-other")
                .put("isTransferHandoff", true)
                .put("trackId", "track_3")
                .put("positionMs", 15000L)
                .put("isPlaying", true)
        )

        assertEquals("speaker-A", testSyncManager.activeDeviceId.value)
        assertFalse(testSyncManager.isActiveDevice.value)
        assertEquals("track_3", testSyncManager.remotePlaybackState.value?.trackId)
        assertEquals(15000L, testSyncManager.remotePlaybackState.value?.positionMs)
        assertEquals("speaker-A", testSyncManager.pendingTransferTargetId)
        assertEquals(attemptId2, testSyncManager.pendingTransferAttemptId)

        // 3. Matching acknowledgement for attempt #2 arrives -> completes cleanly
        testSyncManager.handlePlaybackStateChanged(
            JSONObject()
                .put("activeDeviceId", "speaker-A")
                .put("originDeviceId", "phone-device-id")
                .put("attemptId", attemptId2)
                .put("isTransferHandoff", true)
                .put("trackId", "track_1")
                .put("positionMs", 16000L)
                .put("isPlaying", true)
        )

        assertNull(testSyncManager.pendingTransferTargetId)
        assertNull(testSyncManager.pendingTransferAttemptId)
        assertNull(testSyncManager.transferFailure.value)
        assertEquals("speaker-A", testSyncManager.activeDeviceId.value)
        assertEquals("track_1", testSyncManager.remotePlaybackState.value?.trackId)
        assertEquals(16000L, testSyncManager.remotePlaybackState.value?.positionMs)

        // Timeout was cancelled cleanly
        advanceTimeBy(DeviceSyncManager.DEFAULT_TRANSFER_TIMEOUT_MS)
        runCurrent()
        assertNull(testSyncManager.transferFailure.value)

        testSyncManager.resetSyncState()
    }
}
