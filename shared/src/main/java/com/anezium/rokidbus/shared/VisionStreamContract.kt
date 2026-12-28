package com.anezium.rokidbus.shared

import org.json.JSONObject

object VisionStreamContract {
    const val DEFAULT_INTERVAL_MS = 2_000L
    const val DEFAULT_DURATION_MS = 60_000L
    const val MAX_DURATION_MS = 120_000L
    const val MAX_LONG_EDGE_PX = 640
    const val DEFAULT_JPEG_QUALITY = 60
    const val MAX_FRAME_BYTES = 96 * 1024
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")

    enum class Reason {
        STOPPED, EXPIRED, BUSY, LINK_DOWN, PERMISSION_DENIED, UNSUPPORTED, REVOKED,
        CAPTURE_FAILED, CAMERA_PREEMPTED, ERROR
    }

    data class Start(
        val sessionId: String,
        val intervalMs: Long = DEFAULT_INTERVAL_MS,
        val maxDurationMs: Long = DEFAULT_DURATION_MS,
    ) {
        init {
            require(idPattern.matches(sessionId))
            require(intervalMs in 1_000L..5_000L && maxDurationMs in 15_000L..MAX_DURATION_MS)
        }

        fun json() = stop(sessionId).put("intervalMs", intervalMs).put("maxDurationMs", maxDurationMs)
    }

    data class State(val sessionId: String, val reason: Reason? = null) {
        fun json() = stop(sessionId).put("state", if (reason == null) "started" else "stopped")
            .put("reason", reason?.name)
    }

    data class Frame(
        val sessionId: String, val seq: Long, val width: Int, val height: Int, val elapsedRealtimeMs: Long,
    ) {
        init {
            require(idPattern.matches(sessionId) && seq >= 0 && elapsedRealtimeMs >= 0)
            require(width in 1..MAX_LONG_EDGE_PX && height in 1..MAX_LONG_EDGE_PX)
        }

        fun json() = stop(sessionId).put("seq", seq).put("width", width).put("height", height)
            .put("elapsedRealtimeMs", elapsedRealtimeMs).put("mimeType", "image/jpeg")
    }

    fun stop(id: String): JSONObject {
        require(idPattern.matches(id))
        return JSONObject().put("sessionId", id)
    }

    fun id(p: JSONObject) = (p.opt("sessionId") as? String)?.takeIf(idPattern::matches)

    private fun JSONObject.number(key: String): Long = when (val n = opt(key)) {
        is Int -> n.toLong()
        is Long -> n
        else -> error(key)
    }

    fun start(p: JSONObject) = runCatching {
        Start(requireNotNull(id(p)), p.number("intervalMs"), p.number("maxDurationMs"))
    }.getOrNull()

    fun state(p: JSONObject) = runCatching {
        State(requireNotNull(id(p)), when (p.opt("state")) {
            "started" -> null.also { require(!p.has("reason")) }
            "stopped" -> Reason.valueOf(p.getString("reason"))
            else -> error("state")
        })
    }.getOrNull()

    fun frame(p: JSONObject, size: Int) = runCatching {
        require(size in 1..MAX_FRAME_BYTES && p.opt("mimeType") == "image/jpeg")
        Frame(requireNotNull(id(p)), p.number("seq"), Math.toIntExact(p.number("width")),
            Math.toIntExact(p.number("height")), p.number("elapsedRealtimeMs"))
    }.getOrNull()
}
