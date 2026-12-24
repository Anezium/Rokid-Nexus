package com.anezium.rokidbus.plugin.meta

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.anezium.rokidbus.client.camera.NexusCameraLink
import com.anezium.rokidbus.plugin.meta.nativebridge.whatsapp.Call
import com.anezium.rokidbus.shared.CameraLinkEndpointOffer
import com.anezium.rokidbus.shared.CameraLinkOfferContract
import com.anezium.rokidbus.shared.CameraLinkPacket
import com.anezium.rokidbus.shared.CameraLinkPacketFlags
import com.anezium.rokidbus.shared.CameraLinkPacketType
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A phone screen may arm one upcoming glasses camera session, for one live call only. */
internal object RokidCallCamera {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var armed: Lease? = null

    @Synchronized fun arm(call: Call, status: (String) -> Unit): Lease? {
        if (armed != null || call.state() != "active") return null
        val lease = Lease(call, status)
        armed = lease
        lease.timeout("Glasses camera did not connect.")
        return lease
    }

    @Synchronized fun claim(closeTransport: () -> Unit): Lease? =
        armed?.takeIf { it.attach(closeTransport) }

    @Synchronized private fun retire(lease: Lease) {
        if (armed === lease) armed = null
    }

    class Lease internal constructor(private val call: Call, private val status: (String) -> Unit) {
        private val frames = RokidCallVideoFrames()
        private val closed = AtomicBoolean()
        val isClosed: Boolean get() = closed.get()
        private val packets = Any()
        private var closeTransport: (() -> Unit)? = null
        private var upgradeSent = false
        private var sending = false
        private var timeout: Runnable? = null

        @Synchronized internal fun attach(closeTransport: () -> Unit): Boolean {
            if (isClosed || this.closeTransport != null) return false
            this.closeTransport = closeTransport
            return true
        }

        @Synchronized internal fun timeout(message: String) {
            if (isClosed) return
            timeout?.let(main::removeCallbacks)
            timeout = Runnable { close(message) }.also { main.postDelayed(it, TIMEOUT_MS) }
        }

        // Packet callbacks run on the camera socket worker, not on the UI or bus thread.
        fun packet(packet: CameraLinkPacket) {
            synchronized(packets) {
                if (isClosed || call.state() != "active") return
                if (packet.type == CameraLinkPacketType.VIDEO_CONFIG) {
                    frames.accept(packet)
                    return
                }
                if (packet.type != CameraLinkPacketType.VIDEO_FRAME) return
                if (!upgradeSent) {
                    if (frames.accept(packet) == null) return
                    upgradeSent = runCatching { call.startVideo() }.isSuccess
                    if (!upgradeSent) {
                        main.post { close("WhatsApp could not request video.") }
                        return
                    }
                    timeout("The other person did not accept video.")
                    main.post { if (!isClosed) status("Waiting for the other person to accept video…") }
                    return
                }
                when (call.videoState()) {
                    "refused" -> { main.post { close("Video was declined.") }; return }
                    "accepted" -> Unit
                    else -> return
                }
                if (!sending && packet.flags and CameraLinkPacketFlags.KEY_FRAME == 0) return
                val frame = frames.accept(packet) ?: return
                if (!isClosed && call.sendVideo(frame.annexB, frame.rotation.toLong(), frame.intervalMicros) && !sending) {
                    sending = true
                    clearTimeout()
                    main.post { if (!isClosed) status("Sharing Rokid camera") }
                }
            }
        }

        @Synchronized private fun clearTimeout() {
            timeout?.let(main::removeCallbacks)
            timeout = null
        }

        fun close(message: String = "Camera sharing stopped") {
            if (closed.getAndSet(true)) return
            val transport: (() -> Unit)?
            synchronized(this) {
                transport = closeTransport
                closeTransport = null
                clearTimeout()
            }
            transport?.invoke()
            worker.execute {
                // If a frame was already requesting an upgrade, stop after it.
                try {
                    synchronized(packets) { if (upgradeSent) call.stopVideo() }
                } finally {
                    retire(this)
                }
            }
            main.post { status(message) }
        }
    }

    private const val TIMEOUT_MS = 25_000L
}

/** Hub-owned camera lifecycle. A transport only opens when the wearer armed it from the call. */
internal class RokidCallCameraReceiver(
    private val context: Context,
    private val send: (CameraLinkEndpointOffer) -> Boolean,
) : AutoCloseable {
    private var sessionId: String? = null
    private var link: NexusCameraLink? = null
    private var lease: RokidCallCamera.Lease? = null

    @Synchronized fun state(payload: JSONObject) {
        val id = payload.optString("sessionId").takeIf { it.isNotBlank() } ?: return
        when (payload.optString("state")) {
            "opened" -> {
                if (id == sessionId || payload.optJSONObject("config")?.optInt("protocolVersion") != 1) return
                close()
                val next = RokidCallCamera.claim { closeTransport(id) } ?: return
                sessionId = id
                lease = next
                link = NexusCameraLink(
                    context, logger = {}, onPacket = next::packet,
                    onReverseOffer = { offer -> !next.isClosed && offer.sessionId == id && send(offer) },
                )
            }
            "closed" -> if (id == sessionId) close()
        }
    }

    @Synchronized fun offer(payload: JSONObject) {
        val offer = CameraLinkOfferContract.decode(payload) ?: return
        if (offer.sessionId == sessionId) link?.updateOffer(payload)
    }

    @Synchronized override fun close() {
        val previous = lease
        clear()
        previous?.close()
    }

    @Synchronized private fun closeTransport(id: String) {
        if (id == sessionId) clear()
    }

    private fun clear() {
        sessionId = null
        lease = null
        link?.close()
        link = null
    }
}
