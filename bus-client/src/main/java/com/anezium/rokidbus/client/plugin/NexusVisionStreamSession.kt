package com.anezium.rokidbus.client.plugin

import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.json.JSONObject
import java.util.UUID

typealias NexusVisionStopReason = com.anezium.rokidbus.shared.VisionStreamContract.Reason

interface NexusVisionStreamCallbacks {
    fun onStarted() {}
    fun onFrame(frame: V.Frame, jpeg: ByteArray)
    fun onStopped(reason: NexusVisionStopReason)
}

class NexusVisionStreamSession internal constructor(
    private val client: NexusPluginClient,
    private val callbacks: NexusVisionStreamCallbacks,
) : AutoCloseable {
    private var id: String? = null
    private var lastSeq = -1L
    private var started = false

    @Synchronized fun start(
        intervalMs: Long = V.DEFAULT_INTERVAL_MS,
        maxDurationMs: Long = V.DEFAULT_DURATION_MS,
    ): NexusSdkResult {
        if (!client.supportsVisionStream()) return NexusSdkResult.CAPABILITY_NOT_AVAILABLE
        val key = UUID.randomUUID().toString()
        val request = runCatching { V.Start(key, intervalMs, maxDurationMs) }.getOrNull()
            ?: return NexusSdkResult.INVALID_PAYLOAD
        if (!client.visionSession.compareAndSet(null, this)) return NexusSdkResult.SURFACE_BUSY
        id = key
        started = false
        lastSeq = -1
        if (client.send(BusPaths.CAMERA_VISION_START, key, request.json().put("ongoingWork", client.ongoingWork))) {
            return NexusSdkResult.SENT
        }
        clear()
        return NexusSdkResult.NOT_REGISTERED
    }

    @Synchronized internal fun state(payload: JSONObject) {
        val state = V.state(payload) ?: return
        if (id != state.sessionId) return
        val reason = state.reason
        if (reason != null) finish(reason)
        else if (!started) {
            started = true
            callbacks.onStarted()
        }
    }

    @Synchronized internal fun frame(payload: JSONObject, data: ByteArray) {
        val frame = V.frame(payload, data.size) ?: return
        if (frame.sessionId != id || frame.seq <= lastSeq) return
        lastSeq = frame.seq
        callbacks.onFrame(frame, data)
    }

    private fun clear() {
        id = null
        client.visionSession.compareAndSet(this, null)
    }

    @Synchronized internal fun finish(reason: NexusVisionStopReason, notifyHub: Boolean = false) {
        val key = id ?: return
        clear()
        if (notifyHub) client.send(BusPaths.CAMERA_VISION_STOP, key, V.stop(key))
        callbacks.onStopped(reason)
    }

    fun stop() = finish(NexusVisionStopReason.STOPPED, notifyHub = true)
    override fun close() = stop()
}

fun NexusPluginClient.nexusVisionStreamSession(callbacks: NexusVisionStreamCallbacks) =
    NexusVisionStreamSession(this, callbacks)
