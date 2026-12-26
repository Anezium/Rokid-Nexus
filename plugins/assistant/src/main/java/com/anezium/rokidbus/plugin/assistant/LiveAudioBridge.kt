package com.anezium.rokidbus.plugin.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal enum class LiveRoute(val title: String) {
    EARBUDS_FULL_DUPLEX("Earbuds"), GLASSES_HALF_DUPLEX("Glasses"), NO_PRIVATE_OUTPUT("Text only"),
}

internal object LiveAudioRoutePolicy {
    private val shared = Regex(
        """\bjbl[ -]?(?:flip|charge|xtreme|boombox|go|clip|pulse|partybox)|speaker|sound[ -]?bar|beats pill|soundcore (?:motion|boom|flare)|soundlink|smart[ -]?tv|car[ -]?kit|car(?:play| audio| stereo)|\bcar\b|hands[ -]?free|\btv\b|television|home|echo|nest|sonos|built[ -]?in|earpiece|automotive|tesla|bmw|toyota|ford sync|mercedes|honda|audi\b""",
        RegexOption.IGNORE_CASE,
    )
    private val glasses = Regex("rokid|glasses|yoda", RegexOption.IGNORE_CASE)
    private val personal = Regex(
        """\bwh-|\bjbl[ -]?(?:tune|live|tour)|buds|airpods|headphone|earphone|headset|ear[ -]?buds?|in[ -]?ear|\b(?:wh|wf)[- ]?\d|linkbuds|quietcomfort|\bqc\d*|bose.*ultra|beats|sennheiser|momentum|jabra|elite|nothing ear|shokz|soundcore|audio[- ]?technica|\bath[- ]""",
        RegexOption.IGNORE_CASE,
    )

    fun classify(type: Int, name: String): LiveRoute = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> LiveRoute.EARBUDS_FULL_DUPLEX
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> when {
            shared.containsMatchIn(name) -> LiveRoute.NO_PRIVATE_OUTPUT
            glasses.containsMatchIn(name) -> LiveRoute.GLASSES_HALF_DUPLEX
            type == AudioDeviceInfo.TYPE_BLE_HEADSET || personal.containsMatchIn(name) -> LiveRoute.EARBUDS_FULL_DUPLEX
            else -> LiveRoute.NO_PRIVATE_OUTPUT
        }
        // USAGE_ASSISTANT cannot establish SCO, which may also be a hands-free car kit.
        else -> LiveRoute.NO_PRIVATE_OUTPUT
    }
}

internal class LiveEchoGate {
    private var blockedUntil = 0L
    private var wasPlaying = false
    fun allow(route: LiveRoute, playing: Boolean, now: Long): Boolean {
        if (route != LiveRoute.GLASSES_HALF_DUPLEX) {
            blockedUntil = 0
            wasPlaying = false
            return true
        }
        // Allow for A2DP buffering and the return trip through the glasses microphone.
        if (playing || wasPlaying) blockedUntil = now + 500
        wasPlaying = playing
        return !playing && now >= blockedUntil
    }
}

internal interface LiveOutput {
    val route: LiveRoute
    val playedMs: Long get() = 0L
    val draining: Boolean get() = false
    val transientLoss: Boolean get() = false
    val focusLost: Boolean get() = false
    fun resumeAudio(): Boolean = true
    fun pauseAudio() = Unit
    fun play(bytes: ByteArray): Boolean
    fun finishResponse(onLost: (() -> Unit)?) = Unit
    fun flush()
    fun close()
    fun microphoneAllowed(): Boolean
}

internal interface LivePlayback {
    fun focus(change: (Int) -> Unit): Boolean
    fun abandon()
    fun open(rerouted: () -> Unit): Stream?
    fun post(callback: () -> Unit)

    interface Stream {
        val route: LiveRoute
        val verified: Boolean
        val head: Long
        fun write(bytes: ByteArray, offset: Int, size: Int): Int
        val paddingFrames: Int get() = 0
        fun flush()
        fun pause(paused: Boolean)
        fun volume(value: Float)
        fun release()
    }
}

private class AndroidLivePlayback(context: Context) : LivePlayback {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var request: AudioFocusRequest? = null

    override fun post(callback: () -> Unit) { handler.post(callback) }

    override fun focus(change: (Int) -> Unit): Boolean {
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change(it) }, handler).build()
        if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = focus
        return true
    }

    override fun abandon() {
        request?.let(manager::abandonAudioFocusRequest)
        request = null
    }

    @SuppressLint("MissingPermission")
    override fun open(rerouted: () -> Unit): LivePlayback.Stream? {
        val devices = if (Build.VERSION.SDK_INT >= 33) {
            manager.getAudioDevicesForAttributes(attributes).also { if (it.size != 1) return null }
        } else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val (device, kind) = devices.map {
            it to LiveAudioRoutePolicy.classify(it.type, it.productName.toString())
        }.minByOrNull { it.second.ordinal } ?: return null
        if (kind == LiveRoute.NO_PRIVATE_OUTPUT) return null
        val track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(4800, AudioTrack.getMinBufferSize(24000,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        val routing = AudioRouting.OnRoutingChangedListener { rerouted() }
        try {
            check(track.setPreferredDevice(device))
            track.addOnRoutingChangedListener(routing, handler)
            if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(1)
            track.play()
        } catch (error: RuntimeException) {
            track.release()
            throw error
        }
        return object : LivePlayback.Stream {
            override val route = kind
            override val verified: Boolean get() = if (Build.VERSION.SDK_INT >= 36) {
                track.routedDevices.singleOrNull()?.id == device.id
            } else track.routedDevice?.id == device.id
            override val head get() = track.playbackHeadPosition.toLong() and 0xffffffffL
            override fun write(bytes: ByteArray, offset: Int, size: Int) =
                track.write(bytes, offset, size, AudioTrack.WRITE_NON_BLOCKING)
            // Android 11 has no start threshold control. Finish even a tiny utterance
            // with enough silence to start the track after an underrun.
            override val paddingFrames = if (Build.VERSION.SDK_INT < 31) track.bufferSizeInFrames else 0
            override fun flush() {
                track.pause()
                track.flush()
                track.play()
            }
            override fun pause(paused: Boolean) = if (paused) track.pause() else track.play()
            override fun volume(value: Float) { check(track.setVolume(value) == AudioTrack.SUCCESS) }
            override fun release() {
                try {
                    track.removeOnRoutingChangedListener(routing)
                    track.pause()
                    track.flush()
                } finally {
                    track.release()
                }
            }
        }
    }
}

/** The writer polls routing off the main thread. Only verified streams receive speech. */
internal class LiveAudioBridge(
    private val playback: LivePlayback,
    private val now: () -> Long,
    private val changed: () -> Unit,
    runWriter: Boolean,
) : LiveOutput {
    constructor(context: Context, changed: () -> Unit) :
        this(AndroidLivePlayback(context), SystemClock::elapsedRealtime, changed, true)

    private val gate = LiveEchoGate()
    private val queue = ArrayDeque<ByteArray>()
    private val fallbacks = ArrayDeque<Pair<Long, () -> Unit>>()
    private var offset = 0
    private var queuedBytes = 0
    private var overflow = false
    private var stream: LivePlayback.Stream? = null
    private var retryAt = 0L
    private var deadline = 0L
    private var acceptedFrames = 0L
    private var responseStart = 0L
    private var responseFinished = true
    private var padding = 0
    private var volume = 1f
    @Volatile override var transientLoss = false
        private set
    override val draining: Boolean
        @Synchronized get() = acceptedFrames > head
    private var head = 0L
    private var focused = false
    @Volatile private var closed = false
    @Volatile override var focusLost = false
        private set
    @Volatile override var route = LiveRoute.NO_PRIVATE_OUTPUT
        private set

    private val writer = if (runWriter) Thread({
        while (!closed) {
            try {
                Thread.sleep(pump())
            } catch (_: InterruptedException) {
                if (closed) break
            }
        }
    }, "LiveAudio").apply { start() } else null

    @Synchronized
    override fun resumeAudio(): Boolean {
        if (closed || focused) return focused && !transientLoss
        focused = runCatching { playback.focus(::focusChanged) }.getOrDefault(false)
        focusLost = !focused
        retryAt = 0
        return focused
    }

    @Synchronized
    private fun focusChanged(change: Int) {
        if (!focused || closed) return
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            focusLost = true
            pauseAudio()
            playback.post(changed)
            return
        }
        val paused = transientLoss
        try {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> volume = 0.25f
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> transientLoss = true
                AudioManager.AUDIOFOCUS_GAIN -> {
                    transientLoss = false
                    volume = 1f
                }
                else -> return
            }
            stream?.volume(volume)
            if (paused != transientLoss) {
                if (!transientLoss && !verified()) lostRoute() else stream?.pause(transientLoss)
            }
        } catch (_: RuntimeException) {
            lostRoute()
        }
        if (paused != transientLoss) playback.post(changed)
    }

    @Synchronized
    override fun pauseAudio() {
        if (focused) runCatching { playback.abandon() }
        focused = false
        transientLoss = false
        volume = 1f
        reset()
    }

    @Synchronized
    private fun rerouted() {
        if (route != LiveRoute.NO_PRIVATE_OUTPUT && !verified()) lostRoute()
    }

    private fun verified() = runCatching { stream?.verified == true }.getOrDefault(false)

    /** One non-blocking writer iteration. Tests drive this with a virtual clock. */
    @Synchronized
    internal fun pump(): Long {
        if (!focused || transientLoss || closed || now() < retryAt) return 50
        try {
            if (stream == null) {
                stream = playback.open(::rerouted)
                if (volume != 1f) stream?.volume(volume)
                deadline = now() + 2500
                if (stream == null) {
                    retryAt = now() + 1000
                    return 50
                }
            }
            val current = stream ?: return 50
            if (!current.verified) {
                if (route != LiveRoute.NO_PRIVATE_OUTPUT || now() >= deadline) lostRoute()
                return 20
            }
            if (route != current.route) {
                route = current.route
                playback.post(changed)
            }
            val playing = draining
            head = current.head
            if (playing && !draining && responseFinished) playback.post(changed)
            while (fallbacks.isNotEmpty() && fallbacks.first().first <= head) fallbacks.removeFirst()
            val packet = queue.firstOrNull() ?: return 20
            val count = current.write(packet, offset, minOf(960, packet.size - offset))
            check(count >= 0)
            if (count > 0) LiveAudioDebugTap.onOutput(packet, offset, count)
            queuedBytes -= count
            offset += count
            if (offset == packet.size) {
                queue.removeFirst()
                offset = 0
            }
            return 4
        } catch (_: RuntimeException) {
            // Recover on the next probe even if an AudioTrack operation failed mid-packet.
            lostRoute()
            return 50
        }
    }

    @Synchronized
    override fun microphoneAllowed() = focused && !transientLoss && gate.allow(route, acceptedFrames > head, now())

    override val playedMs: Long
        @Synchronized get() {
            val position = runCatching { stream?.head }.getOrNull() ?: head
            return (minOf(acceptedFrames, position) - responseStart).coerceAtLeast(0) / 24
        }

    @Synchronized
    override fun play(bytes: ByteArray): Boolean {
        if (overflow || !focused || route == LiveRoute.NO_PRIVATE_OUTPUT || bytes.isEmpty() || bytes.size % 2 != 0) return false
        if (!verified()) {
            lostRoute()
            return false
        }
        // 30 seconds of 24 kHz mono PCM16. Preserve the prefix when a response exceeds the budget.
        if (bytes.size > 30 * 24_000 * 2 - queuedBytes) {
            overflow = true
            return false
        }
        if (responseFinished) {
            responseStart = acceptedFrames + padding
            acceptedFrames = responseStart
            padding = 0
            responseFinished = false
        }
        queue.addLast(bytes)
        queuedBytes += bytes.size
        acceptedFrames += bytes.size / 2
        return true
    }

    @Synchronized
    override fun finishResponse(onLost: (() -> Unit)?) {
        overflow = false
        if (responseFinished) return
        responseFinished = true
        if (!draining) return
        if (onLost != null) fallbacks.addLast(acceptedFrames to onLost)
        padding = stream?.paddingFrames ?: 0
        if (padding > 0) {
            queue.addLast(ByteArray(padding * 2))
            queuedBytes += padding * 2
        }
    }

    private fun lostRoute() {
        val lost = fallbacks.filter { it.first > head }
        reset()
        retryAt = now() + 500
        lost.forEach { playback.post(it.second) }
    }

    private fun clearBuffers() {
        queue.clear()
        fallbacks.clear()
        offset = 0
        queuedBytes = 0
        acceptedFrames = 0
        responseStart = 0
        head = 0
        overflow = false
        responseFinished = true
        padding = 0
    }

    private fun reset() {
        clearBuffers()
        val old = stream
        stream = null
        runCatching { old?.release() }
        if (route != LiveRoute.NO_PRIVATE_OUTPUT) {
            route = LiveRoute.NO_PRIVATE_OUTPUT
            gate.allow(route, false, now())
            if (!closed) playback.post(changed)
        }
    }

    @Synchronized
    override fun flush() {
        val current = stream
        if (current == null || !verified()) return reset()
        try {
            current.flush()
            if (transientLoss) current.pause(true)
            clearBuffers()
        } catch (_: RuntimeException) {
            reset()
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        pauseAudio()
        writer?.interrupt()
    }
}
