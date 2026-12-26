package com.anezium.rokidbus.plugin.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue

internal enum class LiveRoute(val title: String) {
    EARBUDS_FULL_DUPLEX("Earbuds"), GLASSES_HALF_DUPLEX("Glasses"), NO_PRIVATE_OUTPUT("Text only"),
}

internal object LiveAudioRoutePolicy {
    fun classify(type: Int, name: String): LiveRoute = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> LiveRoute.EARBUDS_FULL_DUPLEX
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> LiveRoute.GLASSES_HALF_DUPLEX
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> when {
            Regex("rokid|glasses|yoda", RegexOption.IGNORE_CASE).containsMatchIn(name) -> LiveRoute.GLASSES_HALF_DUPLEX
            Regex("buds|airpods|headphone|earphone|headset|earpiece", RegexOption.IGNORE_CASE).containsMatchIn(name) ->
                LiveRoute.EARBUDS_FULL_DUPLEX
            else -> LiveRoute.NO_PRIVATE_OUTPUT // A2DP can also be a room speaker or car.
        }
        else -> LiveRoute.NO_PRIVATE_OUTPUT
    }
}

internal class LiveEchoGate {
    private var blockedUntil = 0L
    private var wasPlaying = false
    fun allow(route: LiveRoute, playing: Boolean, now: Long): Boolean {
        if (route != LiveRoute.GLASSES_HALF_DUPLEX) return true
        if (playing || wasPlaying) blockedUntil = now + 250
        wasPlaying = playing
        return !playing && now >= blockedUntil
    }
}

internal interface LiveOutput {
    val route: LiveRoute
    val playedMs: Long get() = 0L
    fun play(bytes: ByteArray): Boolean
    fun flush()
    fun close()
    fun microphoneAllowed(): Boolean
}

/** One small streaming track. Only the writer touches PCM, and all writes are
 * non-blocking so a route callback can invalidate the queue and pause immediately. */
internal class LiveAudioBridge(context: Context, private val changed: () -> Unit) : LiveOutput {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val gate = LiveEchoGate()
    private val queue = ArrayBlockingQueue<ByteArray>(128)
    private var track: AudioTrack? = null
    private var deviceId = -1
    private var written = 0L
    private var writing: Long? = null
    private var epoch = 0L
    @Volatile private var closed = false
    @Volatile override var route = LiveRoute.NO_PRIVATE_OUTPUT
        private set
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }
    private val routing = AudioRouting.OnRoutingChangedListener { source ->
        synchronized(this) {
            if (source === track && !verified()) disable()
        }
    }
    private val writer = Thread({
        try {
            while (!closed) {
                val packet = synchronized(this) { queue.poll()?.let { writing = epoch; epoch to it } }
                if (packet == null) Thread.sleep(8) else {
                    write(packet.first, packet.second)
                    synchronized(this) { writing = null }
                }
            }
        } catch (_: InterruptedException) {
            // Closed.
        } catch (_: RuntimeException) {
            synchronized(this) { disable() }
        }
    }, "LiveAudio")

    init {
        manager.registerAudioDeviceCallback(callback, handler)
        refresh()
        writer.start()
    }

    @Synchronized
    private fun refresh() {
        if (closed) return
        val best = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            device to LiveAudioRoutePolicy.classify(device.type, device.productName.toString())
        }.minByOrNull { it.second.ordinal }
        if (best == null || best.second == LiveRoute.NO_PRIVATE_OUTPUT) return disable()
        if (best.first.id == deviceId && verified()) return
        disable()
        try {
            val stream = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(4800, AudioTrack.getMinBufferSize(24000,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            track = stream
            deviceId = best.first.id
            if (!stream.setPreferredDevice(best.first)) return disable()
            stream.addOnRoutingChangedListener(routing, handler)
            stream.play()
            // Establish the actual route with silence before admitting any speech.
            val silence = ByteArray(stream.bufferSizeInFrames * 2)
            written = stream.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING).coerceAtLeast(0) / 2L
            if (!verified()) return disable()
            route = best.second
            handler.post(changed)
        } catch (_: RuntimeException) {
            disable()
        }
    }

    private fun verified(): Boolean {
        val current = track ?: return false
        if (Build.VERSION.SDK_INT >= 36) return current.routedDevices.singleOrNull()?.id == deviceId
        return current.routedDevice?.id == deviceId
    }

    private fun write(generation: Long, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            synchronized(this) {
                if (epoch != generation || closed) return
                if (!verified()) return disable()
                val count = track!!.write(bytes, offset, minOf(960, bytes.size - offset), AudioTrack.WRITE_NON_BLOCKING)
                if (count < 0) return disable()
                written += count / 2
                offset += count
            }
            if (offset < bytes.size) Thread.sleep(4)
        }
    }

    @Synchronized
    override fun microphoneAllowed(): Boolean {
        val head = track?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: 0L
        return gate.allow(route, writing == epoch || queue.isNotEmpty() || written > head, SystemClock.elapsedRealtime())
    }

    @Synchronized
    override fun play(bytes: ByteArray): Boolean {
        if (route == LiveRoute.NO_PRIVATE_OUTPUT || bytes.size > 96_000 || !verified()) return false
        if (queue.offer(bytes)) return true
        flush()
        return false
    }

    @Synchronized
    override fun flush() {
        clear()
        runCatching { track?.play() }.onFailure { disable() }
    }

    private fun clear() {
        epoch++
        queue.clear()
        written = 0
        runCatching { track?.pause(); track?.flush() }
    }

    private fun disable() {
        clear()
        track?.removeOnRoutingChangedListener(routing)
        track?.release()
        track = null
        deviceId = -1
        if (route != LiveRoute.NO_PRIVATE_OUTPUT) {
            route = LiveRoute.NO_PRIVATE_OUTPUT
            if (!closed) handler.post(changed)
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        manager.unregisterAudioDeviceCallback(callback)
        disable()
        writer.interrupt()
    }
}
