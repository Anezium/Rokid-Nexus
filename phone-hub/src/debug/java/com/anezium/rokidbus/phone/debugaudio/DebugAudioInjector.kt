package com.anezium.rokidbus.phone.debugaudio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.anezium.rokidbus.phone.BuildConfig
import com.anezium.rokidbus.phone.DebugAudioBridge
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class DebugAudioState(val wireName: String) {
    IDLE("idle"),
    PREPARING("preparing"),
    WAITING_LEASE("waiting_lease"),
    STREAMING("streaming"),
    DONE("done"),
    CANCELLED("cancelled"),
    ERROR("error"),
}

internal data class DebugAudioOptions(
    val gain: Float = 1.0f,
    val leadSilenceMs: Long = DEFAULT_LEAD_SILENCE_MS,
    val trailSilenceMs: Long = DEFAULT_TRAIL_SILENCE_MS,
    val frameMs: Int = DebugAudioPcmCodec.DEFAULT_FRAME_MS,
    val waitForLease: Boolean = true,
    val waitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
) {
    init {
        require(gain.isFinite() && gain in DebugAudioPcmCodec.MIN_GAIN..DebugAudioPcmCodec.MAX_GAIN) {
            "gain must be in ${DebugAudioPcmCodec.MIN_GAIN}..${DebugAudioPcmCodec.MAX_GAIN}"
        }
        require(leadSilenceMs in 0L..DebugAudioPcmCodec.MAX_SILENCE_MS) {
            "leadSilenceMs must be in 0..${DebugAudioPcmCodec.MAX_SILENCE_MS}"
        }
        require(trailSilenceMs in 0L..DebugAudioPcmCodec.MAX_SILENCE_MS) {
            "trailSilenceMs must be in 0..${DebugAudioPcmCodec.MAX_SILENCE_MS}"
        }
        require(frameMs in DebugAudioPcmCodec.MIN_FRAME_MS..DebugAudioPcmCodec.MAX_FRAME_MS) {
            "frameMs must be in ${DebugAudioPcmCodec.MIN_FRAME_MS}..${DebugAudioPcmCodec.MAX_FRAME_MS}"
        }
        require(waitTimeoutMs in 0L..MAX_WAIT_TIMEOUT_MS) {
            "waitTimeoutMs must be in 0..$MAX_WAIT_TIMEOUT_MS"
        }
    }

    companion object {
        const val DEFAULT_LEAD_SILENCE_MS = 200L
        // Note: SpeechPatience.PATIENT uses pauseMs = 4_000 ms; pass --el trail_silence_ms 4500 when testing PATIENT.
        const val DEFAULT_TRAIL_SILENCE_MS = 3_000L
        const val DEFAULT_WAIT_TIMEOUT_MS = 15_000L
        const val MAX_WAIT_TIMEOUT_MS = 60_000L
    }
}

internal data class DebugAudioStatus(
    val hubAttached: Boolean,
    val activeLease: String?,
    val virtualMic: Boolean,
    val activeVirtualMicLease: Boolean,
    val suppressingHardwareMic: Boolean,
    val state: DebugAudioState,
    val jobId: Long,
    val source: String?,
    val framesSent: Int,
    val bytesSent: Int,
    val durationMs: Long,
    val error: String?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("hubAttached", hubAttached)
        .put("activeLease", activeLease ?: JSONObject.NULL)
        .put("virtualMic", virtualMic)
        .put("activeVirtualMicLease", activeVirtualMicLease)
        .put("suppressingHardwareMic", suppressingHardwareMic)
        .put("state", state.wireName)
        .put("jobId", jobId)
        .put("source", source ?: JSONObject.NULL)
        .put("framesSent", framesSent)
        .put("bytesSent", bytesSent)
        .put("durationMs", durationMs)
        .put("error", error ?: JSONObject.NULL)
}

internal interface DebugAudioSink {
    fun isAttached(): Boolean
    fun hasActiveAudioLease(): Boolean
    fun hasActiveVirtualMicLease(): Boolean
    fun activeLeaseSummary(): String?
    fun isSuppressingHardwareMic(): Boolean
    fun setSuppressingHardwareMic(enabled: Boolean)
    fun isVirtualMicEnabled(): Boolean
    fun setVirtualMicEnabled(enabled: Boolean)
    fun setLeaseObserver(observer: ((Boolean) -> Unit)?)
    fun injectPcmFrame(data: ByteArray, offset: Int, length: Int): Boolean
}

internal class DebugAudioInjector(
    private val sink: DebugAudioSink,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val log: (String) -> Unit = { msg -> Log.i(TAG, msg) },
) {
    private val stateLock = Any()
    private val leaseLock = Object()
    private val frameWriteLock = Any()
    private val nextJobId = AtomicLong(0L)

    private var activeJobId: Long = 0L
    private var activeCancelFlag: AtomicBoolean? = null
    private var activeThread: Thread? = null
    private var streamingActive: Boolean = false

    private var state: DebugAudioState = DebugAudioState.IDLE
    private var lastSource: String? = null
    private var framesSent: Int = 0
    private var bytesSent: Int = 0
    private var durationMs: Long = 0L
    private var lastError: String? = null

    private var silencePumpThread: Thread? = null

    init {
        sink.setLeaseObserver { active ->
            synchronized(leaseLock) {
                leaseLock.notifyAll()
            }
            if (active && sink.isVirtualMicEnabled() && sink.hasActiveVirtualMicLease()) {
                ensureSilencePumpRunning()
            }
        }
    }

    fun startJob(
        source: String,
        options: DebugAudioOptions,
        producer: (isCancelled: () -> Boolean) -> ByteArray,
    ): Long {
        val jobId = nextJobId.incrementAndGet()
        val cancelFlag = AtomicBoolean(false)
        val prevThread: Thread?
        val wakeVirtualPump: Boolean
        synchronized(stateLock) {
            activeCancelFlag?.set(true)
            prevThread = activeThread
            activeJobId = jobId
            activeCancelFlag = cancelFlag
            activeThread = null
            streamingActive = false
            sink.setSuppressingHardwareMic(false)
            state = DebugAudioState.PREPARING
            lastSource = source
            framesSent = 0
            bytesSent = 0
            durationMs = 0L
            lastError = null
            wakeVirtualPump = sink.isVirtualMicEnabled() && sink.hasActiveVirtualMicLease()
        }
        synchronized(leaseLock) { leaseLock.notifyAll() }
        prevThread?.interrupt()
        if (wakeVirtualPump) {
            ensureSilencePumpRunning()
        }

        val worker = Thread({
            runJob(jobId, source, options, cancelFlag, producer)
        }, "NexusDebugAudio-$jobId").apply { isDaemon = true }
        synchronized(stateLock) {
            if (activeJobId == jobId && activeCancelFlag === cancelFlag && !cancelFlag.get()) {
                activeThread = worker
            } else {
                return jobId
            }
        }
        worker.start()
        return jobId
    }

    fun stop(): DebugAudioStatus {
        val thread: Thread?
        val wakeVirtualPump: Boolean
        synchronized(stateLock) {
            activeCancelFlag?.set(true)
            thread = activeThread
            activeCancelFlag = null
            activeThread = null
            streamingActive = false
            sink.setSuppressingHardwareMic(false)
            if (state == DebugAudioState.PREPARING ||
                state == DebugAudioState.WAITING_LEASE ||
                state == DebugAudioState.STREAMING
            ) {
                state = DebugAudioState.CANCELLED
                lastError = null
            }
            wakeVirtualPump = sink.isVirtualMicEnabled() && sink.hasActiveVirtualMicLease()
        }
        synchronized(leaseLock) { leaseLock.notifyAll() }
        thread?.interrupt()
        if (wakeVirtualPump) {
            ensureSilencePumpRunning()
        }
        log("debug audio stopped")
        return status()
    }

    fun setVirtualMic(enabled: Boolean): DebugAudioStatus {
        sink.setVirtualMicEnabled(enabled)
        synchronized(leaseLock) { leaseLock.notifyAll() }
        if (enabled && sink.hasActiveVirtualMicLease()) {
            ensureSilencePumpRunning()
        }
        log("debug virtual mic enabled=$enabled activeLease=${sink.activeLeaseSummary()}")
        return status()
    }

    fun status(): DebugAudioStatus = synchronized(stateLock) {
        DebugAudioStatus(
            hubAttached = sink.isAttached(),
            activeLease = sink.activeLeaseSummary(),
            virtualMic = sink.isVirtualMicEnabled(),
            activeVirtualMicLease = sink.hasActiveVirtualMicLease(),
            suppressingHardwareMic = sink.isSuppressingHardwareMic(),
            state = state,
            jobId = activeJobId,
            source = lastSource,
            framesSent = framesSent,
            bytesSent = bytesSent,
            durationMs = durationMs,
            error = lastError,
        )
    }

    private fun runJob(
        jobId: Long,
        source: String,
        options: DebugAudioOptions,
        cancelFlag: AtomicBoolean,
        producer: (isCancelled: () -> Boolean) -> ByteArray,
    ) {
        val isCancelled: () -> Boolean = { cancelFlag.get() || Thread.currentThread().isInterrupted }
        try {
            val rawPcm = producer(isCancelled)
            if (isCancelled()) {
                markCancelledIfActive(jobId)
                return
            }
            require(rawPcm.size >= DebugAudioPcmCodec.BYTES_PER_SAMPLE) {
                "Decoded audio is empty"
            }
            val padded = DebugAudioPcmCodec.padWithSilence(
                pcm = rawPcm,
                leadSilenceMs = options.leadSilenceMs,
                trailSilenceMs = options.trailSilenceMs,
            )
            val totalDurationMs = DebugAudioPcmCodec.durationMs(padded.size)
            synchronized(stateLock) {
                if (activeJobId != jobId) return
                durationMs = totalDurationMs
            }

            if (!waitForLeaseIfNeeded(jobId, options, isCancelled)) {
                return
            }

            synchronized(stateLock) {
                if (activeJobId != jobId || isCancelled()) {
                    markCancelledIfActive(jobId)
                    return
                }
                state = DebugAudioState.STREAMING
                streamingActive = true
                sink.setSuppressingHardwareMic(true)
            }

            val frameBytes = DebugAudioPcmCodec.frameByteCount(options.frameMs)
            val speechBytesEnd = ((options.leadSilenceMs * DebugAudioPcmCodec.TARGET_SAMPLE_RATE) / 1000L).toInt() *
                DebugAudioPcmCodec.BYTES_PER_SAMPLE + rawPcm.size
            log("job=$jobId streaming source=$source pcmBytes=${rawPcm.size} totalBytes=${padded.size} frameMs=${options.frameMs}")

            var offset = 0
            var sentFrames = 0
            var sentBytes = 0
            var leaseClosedEarly = false
            var nextDeadlineMs = clockMs()
            while (offset < padded.size) {
                if (isCancelled()) {
                    markCancelledIfActive(jobId)
                    return
                }
                val now = clockMs()
                val sleepFor = nextDeadlineMs - now
                if (sleepFor > 0L) {
                    try {
                        sleepMs(sleepFor)
                    } catch (_: InterruptedException) {
                        markCancelledIfActive(jobId)
                        return
                    }
                    if (isCancelled()) {
                        markCancelledIfActive(jobId)
                        return
                    }
                }
                val chunkLen = minOf(frameBytes, padded.size - offset)
                val injected = synchronized(frameWriteLock) {
                    if (isCancelled()) {
                        null
                    } else {
                        sink.injectPcmFrame(padded, offset, chunkLen)
                    }
                }
                if (injected == null) {
                    markCancelledIfActive(jobId)
                    return
                }
                if (!injected) {
                    val pastSpeech = sentBytes >= speechBytesEnd
                    log("job=$jobId lease closed during stream sentFrames=$sentFrames pastSpeech=$pastSpeech")
                    if (!pastSpeech) {
                        leaseClosedEarly = true
                    }
                    break
                }
                sentFrames += 1
                sentBytes += chunkLen
                offset += chunkLen
                nextDeadlineMs += options.frameMs.toLong()
                synchronized(stateLock) {
                    if (activeJobId == jobId) {
                        framesSent = sentFrames
                        bytesSent = sentBytes
                    }
                }
            }

            if (isCancelled()) {
                markCancelledIfActive(jobId)
                return
            }

            if (leaseClosedEarly) {
                synchronized(stateLock) {
                    if (activeJobId == jobId) {
                        state = DebugAudioState.ERROR
                        framesSent = sentFrames
                        bytesSent = sentBytes
                        lastError = "lease_closed_early"
                    }
                }
                log("job=$jobId error source=$source reason=lease_closed_early frames=$sentFrames bytes=$sentBytes")
            } else {
                synchronized(stateLock) {
                    if (activeJobId == jobId) {
                        state = DebugAudioState.DONE
                        framesSent = sentFrames
                        bytesSent = sentBytes
                        lastError = null
                    }
                }
                log("job=$jobId done source=$source frames=$sentFrames bytes=$sentBytes durationMs=$totalDurationMs")
            }
        } catch (t: Throwable) {
            if (isCancelled() || t is InterruptedException) {
                markCancelledIfActive(jobId)
                return
            }
            val message = t.message?.take(200) ?: t.javaClass.simpleName
            synchronized(stateLock) {
                if (activeJobId == jobId) {
                    state = DebugAudioState.ERROR
                    lastError = message
                }
            }
            log("job=$jobId error source=$source msg=$message")
        } finally {
            var wakeSilencePump = false
            synchronized(stateLock) {
                if (activeJobId == jobId) {
                    streamingActive = false
                    sink.setSuppressingHardwareMic(false)
                    activeThread = null
                    wakeSilencePump = sink.isVirtualMicEnabled() && sink.hasActiveVirtualMicLease()
                }
            }
            if (wakeSilencePump) {
                synchronized(leaseLock) { leaseLock.notifyAll() }
                ensureSilencePumpRunning()
            }
        }
    }

    private fun waitForLeaseIfNeeded(
        jobId: Long,
        options: DebugAudioOptions,
        isCancelled: () -> Boolean,
    ): Boolean {
        if (sink.hasActiveAudioLease()) return true
        if (!options.waitForLease || options.waitTimeoutMs <= 0L) {
            failNoLease(jobId, "no_active_audio_lease")
            return false
        }
        synchronized(stateLock) {
            if (activeJobId != jobId || isCancelled()) {
                markCancelledIfActive(jobId)
                return false
            }
            state = DebugAudioState.WAITING_LEASE
        }
        log("job=$jobId waiting up to ${options.waitTimeoutMs}ms for active audio lease")
        val deadlineMs = clockMs() + options.waitTimeoutMs
        var outcome: String? = null
        synchronized(leaseLock) {
            while (!sink.hasActiveAudioLease()) {
                if (isCancelled()) {
                    outcome = "cancelled"
                    break
                }
                val remainingMs = deadlineMs - clockMs()
                if (remainingMs <= 0L) {
                    outcome = "timeout"
                    break
                }
                try {
                    leaseLock.wait(remainingMs.coerceAtMost(250L))
                } catch (_: InterruptedException) {
                    outcome = "cancelled"
                    break
                }
            }
        }
        return when (outcome) {
            null -> true
            "cancelled" -> {
                markCancelledIfActive(jobId)
                false
            }
            else -> {
                failNoLease(jobId, "timed_out_waiting_for_audio_lease")
                false
            }
        }
    }

    private fun failNoLease(jobId: Long, reason: String) {
        synchronized(stateLock) {
            if (activeJobId == jobId) {
                state = DebugAudioState.ERROR
                lastError = reason
            }
        }
        log("job=$jobId error reason=$reason")
    }

    private fun markCancelledIfActive(jobId: Long) {
        synchronized(stateLock) {
            if (activeJobId == jobId) {
                state = DebugAudioState.CANCELLED
                lastError = null
            }
        }
        log("job=$jobId cancelled")
    }

    private fun ensureSilencePumpRunning() {
        synchronized(stateLock) {
            if (silencePumpThread != null) return
            val thread = Thread({
                runVirtualSilencePump()
            }, "NexusDebugVirtualMic").apply {
                isDaemon = true
            }
            silencePumpThread = thread
            thread.start()
        }
    }

    private fun runVirtualSilencePump() {
        val silenceFrame = ByteArray(DebugAudioPcmCodec.frameByteCount(DebugAudioPcmCodec.DEFAULT_FRAME_MS))
        try {
            while (true) {
                while (sink.isVirtualMicEnabled()) {
                    if (!sink.hasActiveVirtualMicLease()) {
                        synchronized(leaseLock) {
                            if (sink.isVirtualMicEnabled() && !sink.hasActiveVirtualMicLease()) {
                                runCatching { leaseLock.wait(250L) }
                            }
                        }
                        continue
                    }
                    val isStreaming = synchronized(stateLock) { streamingActive }
                    if (isStreaming) {
                        synchronized(leaseLock) {
                            runCatching { leaseLock.wait(100L) }
                        }
                        continue
                    }
                    synchronized(frameWriteLock) {
                        val stillIdle = synchronized(stateLock) { !streamingActive }
                        if (stillIdle && sink.isVirtualMicEnabled() && sink.hasActiveVirtualMicLease()) {
                            runCatching { sink.injectPcmFrame(silenceFrame, 0, silenceFrame.size) }
                        }
                    }
                    try {
                        sleepMs(DebugAudioPcmCodec.DEFAULT_FRAME_MS.toLong())
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                synchronized(stateLock) {
                    if (!sink.isVirtualMicEnabled() || Thread.currentThread().isInterrupted) {
                        if (silencePumpThread === Thread.currentThread()) {
                            silencePumpThread = null
                        }
                        return
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                if (silencePumpThread === Thread.currentThread()) {
                    silencePumpThread = null
                }
            }
        }
    }

    private companion object {
        const val TAG = "NexusDebugAudio"
    }
}

internal object DebugAudioRuntime {
    private val bridgeSink = object : DebugAudioSink {
        override fun isAttached(): Boolean = DebugAudioBridge.isAttached()
        override fun hasActiveAudioLease(): Boolean = DebugAudioBridge.hasActiveAudioLease()
        override fun hasActiveVirtualMicLease(): Boolean = DebugAudioBridge.hasActiveVirtualMicLease()
        override fun activeLeaseSummary(): String? = DebugAudioBridge.activeLeaseSummary()
        override fun isSuppressingHardwareMic(): Boolean = DebugAudioBridge.isSuppressingHardwareMic()
        override fun setSuppressingHardwareMic(enabled: Boolean) = DebugAudioBridge.setSuppressingHardwareMic(enabled)
        override fun isVirtualMicEnabled(): Boolean = DebugAudioBridge.isVirtualMicEnabled()
        override fun setVirtualMicEnabled(enabled: Boolean) = DebugAudioBridge.setVirtualMicEnabled(enabled)
        override fun setLeaseObserver(observer: ((Boolean) -> Unit)?) = DebugAudioBridge.setLeaseObserver(observer)
        override fun injectPcmFrame(data: ByteArray, offset: Int, length: Int): Boolean =
            DebugAudioBridge.injectPcmFrame(data, offset, length)
    }

    val injector: DebugAudioInjector by lazy { DebugAudioInjector(bridgeSink) }

    fun injectTts(
        context: Context,
        text: String,
        languageTag: String?,
        speechRate: Float,
        pitch: Float,
        options: DebugAudioOptions,
    ): Long {
        check(BuildConfig.DEBUG) { "Debug audio injector is debug-only" }
        val appContext = context.applicationContext
        return injector.startJob(source = "tts", options = options) { isCancelled ->
            DebugAudioTtsSynthesizer.synthesizeToPcm16Le(
                context = appContext,
                text = text,
                languageTag = languageTag,
                speechRate = speechRate,
                pitch = pitch,
                gain = options.gain,
                isCancelled = isCancelled,
            )
        }
    }

    fun injectFile(
        file: File,
        sampleRate: Int,
        channels: Int,
        options: DebugAudioOptions,
    ): Long {
        check(BuildConfig.DEBUG) { "Debug audio injector is debug-only" }
        val ext = file.extension.lowercase(Locale.ROOT)
        return injector.startJob(source = "file:${file.name}", options = options) { isCancelled ->
            check(!isCancelled()) { "Debug audio file read cancelled" }
            require(file.isFile && file.canRead()) { "File not readable: ${file.absolutePath}" }
            require(file.length() in 1L..DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES) {
                "File size must be 1..${DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES} bytes"
            }
            when (ext) {
                "pcm", "raw" -> DebugAudioPcmCodec.normalizeRawPcm16Le(
                    bytes = file.readBytes(),
                    sampleRate = sampleRate,
                    channels = channels,
                    gain = options.gain,
                )
                "wav", "wave" -> DebugAudioPcmCodec.parseWavToTargetPcm16Le(
                    bytes = file.readBytes(),
                    gain = options.gain,
                )
                else -> {
                    val header = ByteArray(12)
                    val read = file.inputStream().use { it.read(header) }
                    if (read == 12 && DebugAudioPcmCodec.isWavHeader(header)) {
                        DebugAudioPcmCodec.parseWavToTargetPcm16Le(file.readBytes(), gain = options.gain)
                    } else {
                        DebugAudioMediaDecoder.decodeToTargetPcm16Le(
                            file = file,
                            gain = options.gain,
                            isCancelled = isCancelled,
                        )
                    }
                }
            }
        }
    }
}
