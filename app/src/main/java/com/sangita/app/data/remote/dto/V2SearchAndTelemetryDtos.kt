package com.sangita.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CatalogDeltaResponseDto(
    @SerialName("catalog_version") val catalogVersion: Long = 0L,
    @SerialName("full_sync") val fullSync: Boolean = true,
    val tracks: List<CatalogTrackDto> = emptyList(),
    @SerialName("removed_ids") val removedIds: List<String> = emptyList(),
    val total: Int = 0
)

@Serializable
data class UnifiedSearchTrackDto(
    val id: String = "",
    val path: String = "",
    @SerialName("track_path") val trackPath: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val duration: Double? = null,
    val source: String = "",
    val format: String = "",
    @SerialName("has_lyrics") val hasLyrics: Boolean = false,
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    @SerialName("plays") val playCount: Int = 0
)

@Serializable
data class LyricsSearchMatchDto(
    @SerialName("track_id") val trackId: String = "",
    @SerialName("track_path") val trackPath: String = "",
    val title: String = "",
    val artist: String = "",
    val snippet: String = "",
    @SerialName("line_text") val lineText: String = "",
    @SerialName("start_ms") val startMs: Long = 0L
)

@Serializable
data class UnifiedSearchResponseDto(
    val query: String = "",
    val tracks: List<UnifiedSearchTrackDto> = emptyList(),
    val artists: List<ArtistDto> = emptyList(),
    val playlists: List<PlaylistDto> = emptyList(),
    val lyrics: List<LyricsSearchMatchDto> = emptyList(),
    val total: Int = 0
)

@Serializable
data class SearchSuggestionDto(
    val text: String = "",
    val type: String = "query",
    val id: String? = null,
    val subtitle: String? = null
)

@Serializable
data class SearchSuggestResponseDto(
    val query: String = "",
    val suggestions: List<SearchSuggestionDto> = emptyList()
)

@Serializable
data class SearchClickRequest(
    val query: String,
    @SerialName("clicked_type") val clickedType: String,
    @SerialName("clicked_id") val clickedId: String,
    @SerialName("result_count") val resultCount: Int = 0,
    @SerialName("client_app") val clientApp: String = "android"
)

@Serializable
data class StatsBatchEventDto(
    @SerialName("track_id") val trackId: String,
    val playlist: String,
    @SerialName("duration_sec") val durationSec: Int,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_type") val deviceType: String = "mobile",
    val browser: String = "Sangita Android Native",
    val os: String = "Android",
    val timestamp: String,
    @SerialName("completion_pct") val completionPct: Float = 0f,
    val skipped: Boolean = false,
    @SerialName("seek_count") val seekCount: Int = 0,
    @SerialName("source_context") val sourceContext: String = "home",
    @SerialName("client_app") val clientApp: String = "android"
)

@Serializable
data class SearchEventDto(
    val query: String,
    @SerialName("normalized_query") val normalizedQuery: String = "",
    @SerialName("result_count") val resultCount: Int = 0,
    @SerialName("clicked_type") val clickedType: String? = null,
    @SerialName("clicked_id") val clickedId: String? = null,
    @SerialName("client_app") val clientApp: String = "android",
    val timestamp: String = ""
)

@Serializable
data class StatsBatchRequest(
    val events: List<StatsBatchEventDto> = emptyList(),
    @SerialName("search_events") val searchEvents: List<SearchEventDto> = emptyList()
)

@Serializable
data class StatsBatchResponse(
    val status: String = "ok",
    @SerialName("events_processed") val eventsProcessed: Int = 0,
    @SerialName("search_events_processed") val searchEventsProcessed: Int = 0,
    val accepted: Int = 0,
    @SerialName("search_accepted") val searchAccepted: Int = 0
)

@Serializable
data class CpuHealthDto(
    val percent: Double = 0.0,
    val cores: Int = 0,
    @SerialName("budget_cores") val budgetCores: Int = 4
)

@Serializable
data class MemoryHealthDto(
    @SerialName("used_gb") val usedGb: Double = 0.0,
    @SerialName("total_gb") val totalGb: Double = 0.0,
    @SerialName("budget_gb") val budgetGb: Double = 6.0,
    val percent: Double = 0.0,
    @SerialName("budget_pct") val budgetPct: Double = 0.0
)

@Serializable
data class DbHealthDto(
    @SerialName("db_size_bytes") val dbSizeBytes: Long = 0L,
    @SerialName("wal_size_bytes") val walSizeBytes: Long = 0L,
    @SerialName("total_bytes") val totalBytes: Long = 0L
)

@Serializable
data class RedisHealthDto(
    val status: String = "unknown",
    val connected: Boolean = false,
    @SerialName("latency_ms") val latencyMs: Double? = null
)

@Serializable
data class SyncServerHealthDto(
    val status: String = "unknown",
    @SerialName("active_devices") val activeDevices: Int = 0,
    @SerialName("handoff_success") val handoffSuccess: Int = 0,
    @SerialName("handoff_failed") val handoffFailed: Int = 0,
    @SerialName("handoff_rate_pct") val handoffRatePct: Double? = null
)

@Serializable
data class LyricsWorkerHealthDto(
    val running: Boolean = false,
    val queued: Int = 0,
    val processed: Int = 0,
    val total: Int = 0
)

@Serializable
data class AdminSystemResponseDto(
    val cpu: CpuHealthDto = CpuHealthDto(),
    val memory: MemoryHealthDto = MemoryHealthDto(),
    val database: DbHealthDto = DbHealthDto(),
    val redis: RedisHealthDto = RedisHealthDto(),
    @SerialName("sync_server") val syncServer: SyncServerHealthDto = SyncServerHealthDto(),
    @SerialName("lyrics_worker") val lyricsWorker: LyricsWorkerHealthDto = LyricsWorkerHealthDto(),
    @SerialName("live_sessions") val liveSessions: Int = 0,
    @SerialName("plays_today") val playsToday: Int = 0,
    val status: String = "ok"
) {
    val effectiveCpuPct: Double get() = cpu.percent
    val effectiveRamPct: Double get() = if (memory.budgetPct > 0.0) memory.budgetPct else memory.percent
    val effectiveRamUsedGb: Double get() = memory.usedGb
    val effectiveRamTotalGb: Double get() = if (memory.budgetGb > 0.0) memory.budgetGb else memory.totalGb
    val effectiveLiveSessions: Int get() = if (liveSessions > 0) liveSessions else syncServer.activeDevices
    val effectiveTodayPlays: Int get() = playsToday
}
