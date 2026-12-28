package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusAudioCallbacks
import com.anezium.rokidbus.client.plugin.NexusAudioFormat
import com.anezium.rokidbus.client.plugin.NexusAudioStopReason
import com.anezium.rokidbus.client.plugin.NexusSdkResult

/**
 * NexusAudioSession.stop only releases ACTIVE leases. Keep a pending acquire registered,
 * hand it to the next Tap or Live owner, or release a late grant before forwarding any PCM.
 */
internal class AssistantAudioLease(
    private val acquire: (NexusAudioCallbacks) -> NexusSdkResult,
    private val release: () -> Unit,
) : NexusAudioCallbacks {
    private var owner: NexusAudioCallbacks? = null
    private var pending = false

    fun start(callbacks: NexusAudioCallbacks): NexusSdkResult {
        if (owner != null) return NexusSdkResult.CAPABILITY_NOT_AVAILABLE
        owner = callbacks
        if (pending) return NexusSdkResult.SENT
        pending = true
        val result = acquire(this)
        if (result != NexusSdkResult.SENT) {
            pending = false
            owner = null
        }
        return result
    }

    fun stop(callbacks: NexusAudioCallbacks) {
        if (owner !== callbacks) return
        if (pending) owner = null else release()
    }

    override fun onAudioStarted(format: NexusAudioFormat) {
        pending = false
        owner?.onAudioStarted(format) ?: release()
    }

    override fun onAudioFrame(pcm: ByteArray, seq: Long, elapsedRealtimeMs: Long) {
        owner?.onAudioFrame(pcm, seq, elapsedRealtimeMs)
    }

    override fun onAudioStopped(reason: NexusAudioStopReason) {
        pending = false
        val previous = owner
        owner = null
        previous?.onAudioStopped(reason)
    }
}

internal fun liveMicrophoneError(reason: NexusAudioStopReason): String? = when (reason) {
    NexusAudioStopReason.RELEASED, NexusAudioStopReason.REVOKED -> null
    else -> "Glasses microphone stopped"
}
