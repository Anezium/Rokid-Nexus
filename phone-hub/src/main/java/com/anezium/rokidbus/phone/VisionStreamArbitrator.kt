package com.anezium.rokidbus.phone

import com.anezium.rokidbus.shared.VisionStreamContract as V
import com.anezium.rokidbus.shared.VisionStreamContract.Reason
import java.util.UUID

internal fun ongoingVisionAudioId(
    requested: Boolean,
    microphoneGranted: Boolean,
    ownerBinder: Any,
    activeLocalBinder: Any?,
    audioId: String?,
): String? = audioId?.takeIf { requested && microphoneGranted && ownerBinder == activeLocalBinder }

/** A fresh wire identity prevents late frames crossing registration or request reuse. */
internal class VisionStreamArbitrator<T : Any> {
    class Lease<T>(
        val owner: T, val request: V.Start, val ongoingAudioId: String?, val deadline: Long,
    ) {
        val wireId = UUID.randomUUID().toString()
        var lastSeq = -1L
        fun ownedBy(binding: T) = owner === binding
        fun closesWithSession(binding: T, activeAudioId: String?) =
            ownedBy(binding) && (ongoingAudioId == null || ongoingAudioId != activeAudioId)
    }

    @Volatile var active: Lease<T>? = null
        private set

    @Synchronized fun acquire(
        lease: Lease<T>, granted: Boolean, connected: Boolean, supported: Boolean, busy: Boolean,
    ): Reason? = when {
        !granted -> Reason.PERMISSION_DENIED
        !connected -> Reason.LINK_DOWN
        !supported -> Reason.UNSUPPORTED
        busy || active != null -> Reason.BUSY
        else -> { active = lease; null }
    }

    @Synchronized fun release(matches: (Lease<T>) -> Boolean): Lease<T>? =
        active?.takeIf(matches)?.also { active = null }

    @Synchronized fun route(id: String, now: Long, seq: Long? = null): Lease<T>? {
        val lease = active ?: return null
        if (lease.wireId != id || now >= lease.deadline) return null
        if (seq != null) {
            if (seq <= lease.lastSeq) return null
            lease.lastSeq = seq
        }
        return lease
    }
}
