package com.anezium.rokidbus.lyrics.contracts

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

data class DeviceStatus(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val statusLabel: String = "Waiting for the phone runtime.",
    val bluetoothClientCount: Int = 0,
    val notificationAccessEnabled: Boolean = false,
    val lastError: String? = null,
)

enum class LyricsSessionState {
    IDLE,
    LOADING,
    READY,
    PLAYING,
    ERROR,
}

data class LyricsLine(
    val startTimeMs: Long = 0L,
    val text: String = "",
)

data class LyricsSnapshot(
    val sessionState: LyricsSessionState = LyricsSessionState.IDLE,
    val trackTitle: String = "",
    val artistName: String = "",
    val albumName: String = "",
    val durationSeconds: Int? = null,
    val provider: String = "",
    val sourceSummary: String = "Waiting for active media playback on the phone.",
    val synced: Boolean = false,
    val progressMs: Long = 0L,
    val capturedAtEpochMs: Long = 0L,
    val currentLineIndex: Int = -1,
    val lines: List<LyricsLine> = emptyList(),
    val plainLyrics: String = "",
    val errorMessage: String? = null,
)
