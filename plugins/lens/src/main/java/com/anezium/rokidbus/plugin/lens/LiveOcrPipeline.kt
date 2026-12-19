package com.anezium.rokidbus.plugin.lens

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import com.anezium.rokidbus.shared.CameraFrameGeometry
import com.anezium.rokidbus.shared.CameraLinkPacket
import com.anezium.rokidbus.shared.CameraLinkPacketFlags
import com.anezium.rokidbus.shared.CameraLinkPacketType
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class Nv21BufferPool(private val capacity: Int = 3) : AutoCloseable {
    private val buffers = ArrayDeque<ByteArray>()
    private var closed = false

    @Synchronized
    fun acquire(size: Int): ByteArray {
        val iterator = buffers.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate.size == size) {
                iterator.remove()
                return candidate
            }
        }
        return ByteArray(size)
    }

    @Synchronized
    fun recycle(buffer: ByteArray) {
        if (!closed && buffers.size < capacity) buffers.addLast(buffer)
    }

    @Synchronized
    override fun close() {
        closed = true
        buffers.clear()
    }
}

internal class DecodedFrame(
    val nv21: ByteArray,
    val geometry: CameraFrameGeometry,
    val frameId: Long,
    private val pool: Nv21BufferPool,
) : AutoCloseable {
    private val released = AtomicBoolean(false)
    override fun close() {
        if (released.compareAndSet(false, true)) pool.recycle(nv21)
    }
}

internal class LatestFrameHolder : AutoCloseable {
    private val latest = AtomicReference<DecodedFrame?>(null)
    fun offer(frame: DecodedFrame) {
        latest.getAndSet(frame)?.close()
    }
    fun takeNewest(): DecodedFrame? = latest.getAndSet(null)
    override fun close() {
        latest.getAndSet(null)?.close()
    }
}

internal class DecoderConfiguration private constructor(
    val payload: ByteArray,
    val geometry: CameraFrameGeometry,
    val fps: Int,
) {
    fun matches(other: DecoderConfiguration): Boolean = matches(other.payload, other.geometry)

    fun matches(otherPayload: ByteArray, otherGeometry: CameraFrameGeometry): Boolean =
        geometry == otherGeometry && payload.contentEquals(otherPayload)

    companion object {
        fun copyOf(payload: ByteArray, geometry: CameraFrameGeometry, fps: Int) =
            DecoderConfiguration(payload.copyOf(), geometry, fps)
    }
}

/** Deduplicates producer configs while the decoder worker owns and applies the latest one. */
internal class DecoderConfigurationStage : AutoCloseable {
    private var applied: DecoderConfiguration? = null
    private var applying: DecoderConfiguration? = null
    private var pending: DecoderConfiguration? = null
    private var preview: CameraLinkPacket? = null
    private var closed = false

    @Synchronized
    fun offer(
        payload: ByteArray,
        geometry: CameraFrameGeometry,
        fps: Int,
        previewFrame: CameraLinkPacket? = null,
    ): Boolean {
        if (closed) return false
        // Codec changes flush the ordinary video queue. Keep a single sparse key frame
        // with its configuration until the worker has successfully applied it.
        preview = previewFrame
        val latest = pending ?: applying ?: applied
        if (latest?.matches(payload, geometry) == true) return previewFrame != null
        pending = DecoderConfiguration.copyOf(payload, geometry, fps)
        return true
    }

    @Synchronized
    fun takePreview(): CameraLinkPacket? {
        if (pending != null || applying != null || applied == null) return null
        return preview?.also { preview = null }
    }

    @Synchronized
    fun takePending(): DecoderConfiguration? {
        if (closed) return null
        return pending?.also {
            pending = null
            applying = it
        }
    }

    @Synchronized
    fun markApplied(value: DecoderConfiguration) {
        if (closed || applying !== value) return
        applying = null
        applied = value
        if (pending?.matches(value) == true) pending = null
    }

    @Synchronized
    fun markRejected(value: DecoderConfiguration) {
        if (applying !== value) return
        applying = null
        if (pending == null) preview = null
    }

    @Synchronized
    fun markFailed(value: DecoderConfiguration) {
        markRejected(value)
        applied = null
    }

    @Synchronized
    override fun close() {
        closed = true
        applied = null
        applying = null
        pending = null
        preview = null
    }
}

/** No-surface AVC decoder using flexible YUV output and stride-aware pooled NV21 conversion. */
internal class LatestFrameDecoder(
    private val holder: LatestFrameHolder,
    private val pool: Nv21BufferPool,
    private val onFrameReady: () -> Unit,
    private val onGeometry: (CameraFrameGeometry) -> Unit,
    private val onError: (String, Throwable?) -> Unit,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val frames = LinkedBlockingDeque<EncodedFrame>(FRAME_QUEUE_CAPACITY)
    private val configurationStage = DecoderConfigurationStage()
    private val workAvailable = Semaphore(0)
    private val received = LinkedHashMap<Long, Unit>()
    private var codec: MediaCodec? = null
    private var config: ByteArray? = null
    private var configuredGeometry: CameraFrameGeometry? = null
    private var reportedGeometry: CameraFrameGeometry? = null
    @Volatile private var waitingForKeyFrame = true
    private val worker = Thread(::decodeLoop, "lens-live-decoder").also { it.start() }

    fun configure(
        configPayload: ByteArray,
        geometry: CameraFrameGeometry,
        fps: Int,
        preview: CameraLinkPacket? = null,
    ) {
        if (!running.get() || geometry.rasterWidth !in 1..MAX_EDGE ||
            geometry.rasterHeight !in 1..MAX_EDGE
        ) return
        if (configurationStage.offer(configPayload, geometry, fps, preview)) workAvailable.release()
    }

    fun queue(packet: CameraLinkPacket) {
        if (!running.get() || packet.type != CameraLinkPacketType.VIDEO_FRAME) return
        val keyFrame = packet.flags and CameraLinkPacketFlags.KEY_FRAME != 0
        if (waitingForKeyFrame && !keyFrame) return
        if (keyFrame) waitingForKeyFrame = false
        val frame = EncodedFrame(packet.requestId, keyFrame, packet.payload)
        if (!frames.offerLast(frame)) {
            frames.clear()
            waitingForKeyFrame = !keyFrame
            if (keyFrame) frames.offerLast(frame)
        }
        workAvailable.release()
    }

    private fun decodeLoop() {
        try {
            while (running.get()) {
                applyPendingConfigurations()
                if (!running.get()) break
                val preview = configurationStage.takePreview()
                if (preview != null) {
                    decode(EncodedFrame(preview.requestId, true, preview.payload), sparse = true)
                    continue
                }
                val frame = frames.pollFirst()
                if (frame != null) {
                    decode(frame)
                } else {
                    runCatching { workAvailable.tryAcquire(250, TimeUnit.MILLISECONDS) }
                }
            }
        } finally {
            releaseCodec()
            received.clear()
        }
    }

    private fun applyPendingConfigurations() {
        while (running.get()) {
            val next = configurationStage.takePending() ?: return
            if (config?.contentEquals(next.payload) == true &&
                configuredGeometry == next.geometry && codec != null
            ) {
                configurationStage.markApplied(next)
                continue
            }
            val sets = parameterSets(next.payload)
            if (sets == null) {
                configurationStage.markRejected(next)
                onError("Incomplete H.264 codec config", null)
                continue
            }
            frames.clear()
            received.clear()
            releaseCodec()
            var nextCodec: MediaCodec? = null
            runCatching {
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC,
                    next.geometry.rasterWidth,
                    next.geometry.rasterHeight,
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(sets.first))
                    setByteBuffer("csd-1", ByteBuffer.wrap(sets.second))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PACKET_BYTES)
                    setInteger(MediaFormat.KEY_FRAME_RATE, next.fps.coerceIn(1, 60))
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    )
                }
                nextCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                requireNotNull(nextCodec).configure(format, null, null, 0)
                requireNotNull(nextCodec).start()
                codec = nextCodec
                config = next.payload
                configuredGeometry = next.geometry
                reportedGeometry = null
                waitingForKeyFrame = true
                configurationStage.markApplied(next)
            }.onFailure {
                runCatching { nextCodec?.stop() }
                runCatching { nextCodec?.release() }
                codec = null
                configurationStage.markFailed(next)
                onError("H.264 decoder configure failed", it)
            }
        }
    }

    private fun decode(frame: EncodedFrame, sparse: Boolean = false) {
        val decoder = codec ?: return
        runCatching {
            drain(decoder)
            val index = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (index < 0) return@runCatching
            val input = decoder.getInputBuffer(index) ?: error("Decoder input buffer unavailable")
            require(frame.payload.size <= input.capacity()) { "Encoded frame exceeds input buffer" }
            input.clear()
            input.put(frame.payload)
            received[frame.id] = Unit
            while (received.size > MAX_RECEIVE_IDS) received.remove(received.keys.first())
            decoder.queueInputBuffer(index, 0, frame.payload.size, frame.id, 0)
            // A sparse preview has no following video packet to drain its output.
            drain(decoder, if (sparse) frame.id else null)
        }.onFailure {
            received.remove(frame.id)
            onError("H.264 decoder input failed", it)
        }
    }

    private fun drain(decoder: MediaCodec, waitFor: Long? = null) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val timeoutUs = if (waitFor != null && received.containsKey(waitFor)) 100_000L else 0L
            when (val index = decoder.dequeueOutputBuffer(info, timeoutUs)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                else -> if (index >= 0) {
                    if (info.size <= 0) {
                        decoder.releaseOutputBuffer(index, false)
                        continue
                    }
                    val frameId = info.presentationTimeUs
                    var image: Image? = null
                    try {
                        image = decoder.getOutputImage(index) ?: error("Decoder output image unavailable")
                        val converted = imageToNv21(image)
                        if (received.remove(frameId) != null) {
                            val configured = configuredGeometry
                                ?: error("Decoder frame geometry unavailable")
                            val decodedGeometry = LiveFrameGeometry.withDecoderCrop(
                                configured,
                                converted.width,
                                converted.height,
                            )
                            if (reportedGeometry != decodedGeometry) {
                                reportedGeometry = decodedGeometry
                                onGeometry(decodedGeometry)
                            }
                            holder.offer(
                                DecodedFrame(
                                    nv21 = converted.bytes,
                                    geometry = decodedGeometry,
                                    frameId = frameId,
                                    pool = pool,
                                ),
                            )
                            onFrameReady()
                        } else {
                            pool.recycle(converted.bytes)
                        }
                    } catch (failure: Throwable) {
                        onError("H.264 output conversion failed", failure)
                    } finally {
                        image?.close()
                        decoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun imageToNv21(image: Image): Nv21Frame {
        require(image.planes.size == 3) { "Expected YUV_420_888 output" }
        val crop = image.cropRect
        val width = crop.width()
        val height = crop.height()
        require(width > 0 && height > 0) { "Invalid output crop" }
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val ySize = width * height
        val output = pool.acquire(ySize + chromaWidth * chromaHeight * 2)
        try {
            copyPlane(image.planes[0], crop.left, crop.top, width, height, output, 0, 1)
            copyPlane(image.planes[2], crop.left / 2, crop.top / 2, chromaWidth, chromaHeight, output, ySize, 2)
            copyPlane(image.planes[1], crop.left / 2, crop.top / 2, chromaWidth, chromaHeight, output, ySize + 1, 2)
            return Nv21Frame(output, width, height)
        } catch (failure: Throwable) {
            pool.recycle(output)
            throw failure
        }
    }

    private fun copyPlane(
        plane: Image.Plane,
        cropLeft: Int,
        cropTop: Int,
        width: Int,
        height: Int,
        output: ByteArray,
        outputOffset: Int,
        outputPixelStride: Int,
    ) {
        val buffer = plane.buffer.duplicate()
        val start = buffer.position()
        var outputIndex = outputOffset
        repeat(height) { row ->
            var inputIndex = start + (cropTop + row) * plane.rowStride + cropLeft * plane.pixelStride
            repeat(width) {
                output[outputIndex] = buffer.get(inputIndex)
                inputIndex += plane.pixelStride
                outputIndex += outputPixelStride
            }
        }
    }

    private fun parameterSets(payload: ByteArray): Pair<ByteArray, ByteArray>? {
        val units = annexBUnits(payload)
        return (units.firstOrNull { nalType(it) == 7 } ?: return null) to
            (units.firstOrNull { nalType(it) == 8 } ?: return null)
    }

    private fun annexBUnits(payload: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var index = 0
        while (index <= payload.size - 3) {
            val length = startCodeLength(payload, index)
            if (length > 0) {
                starts += index
                index += length
            } else index++
        }
        return starts.mapIndexed { i, start -> payload.copyOfRange(start, starts.getOrNull(i + 1) ?: payload.size) }
    }

    private fun nalType(unit: ByteArray): Int {
        val offset = startCodeLength(unit, 0)
        return if (offset in 1 until unit.size) unit[offset].toInt() and 0x1f else -1
    }

    private fun startCodeLength(bytes: ByteArray, offset: Int): Int = when {
        offset + 3 < bytes.size && bytes[offset] == 0.toByte() && bytes[offset + 1] == 0.toByte() &&
            bytes[offset + 2] == 0.toByte() && bytes[offset + 3] == 1.toByte() -> 4
        offset + 2 < bytes.size && bytes[offset] == 0.toByte() && bytes[offset + 1] == 0.toByte() &&
            bytes[offset + 2] == 1.toByte() -> 3
        else -> 0
    }

    private fun releaseCodec() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        configurationStage.close()
        frames.clear()
        workAvailable.release()
        worker.join()
        frames.clear()
        holder.close()
    }

    private data class EncodedFrame(val id: Long, val keyFrame: Boolean, val payload: ByteArray)
    private data class Nv21Frame(val bytes: ByteArray, val width: Int, val height: Int)

    private companion object {
        const val FRAME_QUEUE_CAPACITY = 8
        const val MAX_RECEIVE_IDS = 32
        const val MAX_PACKET_BYTES = 4 * 1024 * 1024
        const val MAX_EDGE = 4096
        const val DEQUEUE_TIMEOUT_US = 2_000L
    }
}

/**
 * Holds frame ownership only through synchronous OCR reconciliation. The consumer continuation
 * releases the frame immediately; translation and overlay callbacks run independently afterward.
 */
internal class LiveOcrRunner(
    private val holder: LatestFrameHolder,
    private val onRecognized: (DecodedFrame, Text, OcrScript, () -> Unit) -> Unit,
    private val onError: (String) -> Unit,
) : AutoCloseable {
    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val runLock = Any()
    private val current = AtomicReference<DecodedFrame?>(null)
    private val recognizerLock = Any()
    private val recognizers = mutableMapOf<OcrScript, TextRecognizer>()
    private val policyLock = Any()
    private var cadenceState = OcrCadenceState()
    private var autoScriptState = AutoScriptState()
    private var lastNonLatinScript: OcrScript? = null

    fun kick() {
        synchronized(runLock) {
            if (closed.get() || paused.get() || !inFlight.compareAndSet(false, true)) return
            val startedAtMs = SystemClock.elapsedRealtime()
            val cadenceAccepted = synchronized(policyLock) {
                OcrCadencePolicy.evaluate(
                    state = cadenceState,
                    nowMs = startedAtMs,
                    minIntervalMs = LIVE_OCR_MIN_INTERVAL_MS,
                ).also { cadenceState = it.nextState }.shouldStart
            }
            if (!cadenceAccepted) {
                inFlight.set(false)
                return
            }
            val frame = holder.takeNewest()
            if (frame == null) {
                inFlight.set(false)
                return
            }
            current.set(frame)
            val scriptPlan = synchronized(policyLock) {
                AutoScriptPolicy.planLiveFrame(autoScriptState, startedAtMs)
                    .also { autoScriptState = it.nextState }
            }
            val task = runCatching {
                recognizerFor(scriptPlan.script).process(
                    InputImage.fromByteArray(
                        frame.nv21,
                        frame.geometry.rasterWidth,
                        frame.geometry.rasterHeight,
                        frame.geometry.remainingRotationDegrees,
                        InputImage.IMAGE_FORMAT_NV21,
                    ),
                )
            }.getOrElse {
                finish(frame, null, scriptPlan, it.message)
                return
            }
            task.addOnCompleteListener {
                finish(
                    frame,
                    if (it.isSuccessful) it.result else null,
                    scriptPlan,
                    it.exception?.message,
                )
            }
        }
    }

    fun pause() = synchronized(runLock) {
        paused.set(true)
    }

    fun resume() {
        val shouldKick = synchronized(runLock) {
            !closed.get() && paused.compareAndSet(true, false)
        }
        if (shouldKick) kick()
    }

    fun activeScript(): OcrScript = synchronized(policyLock) { autoScriptState.effectiveScript }

    private fun finish(
        frame: DecodedFrame,
        result: Text?,
        scriptPlan: LiveScriptPlan,
        error: String?,
    ) {
        if (closed.get() || paused.get() || result == null) {
            if (error != null && !closed.get() && !paused.get()) onError(error)
            releaseAndContinue(frame)
            return
        }
        val observation = synchronized(policyLock) {
            val observed = AutoScriptPolicy.observeLiveResult(
                state = autoScriptState,
                nowMs = SystemClock.elapsedRealtime(),
                script = scriptPlan.script,
                isProbe = scriptPlan.isProbe,
                isBurstProbe = scriptPlan.isBurstProbe,
                text = result.text,
            )
            if (observed.switched && observed.effectiveScript != OcrScript.LATIN) {
                lastNonLatinScript = observed.effectiveScript
            }
            autoScriptState = AutoScriptPolicy.biasNextProbe(
                state = observed.nextState,
                script = lastNonLatinScript.takeIf { observed.switched },
            )
            observed
        }
        if (!observation.acceptResult) {
            releaseAndContinue(frame)
            return
        }
        val completed = AtomicBoolean(false)
        val continuation = {
            if (completed.compareAndSet(false, true)) releaseAndContinue(frame)
        }
        runCatching { onRecognized(frame, result, scriptPlan.script, continuation) }
            .onFailure {
                onError(it.message.orEmpty())
                continuation()
            }
    }

    fun resetPolicies() {
        synchronized(policyLock) {
            cadenceState = OcrCadenceState()
            autoScriptState = AutoScriptState()
            lastNonLatinScript = null
        }
    }

    private fun recognizerFor(script: OcrScript): TextRecognizer = synchronized(recognizerLock) {
        check(!closed.get()) { "Live OCR runner is closed" }
        recognizers.getOrPut(script) {
            when (script) {
                OcrScript.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                OcrScript.JAPANESE -> TextRecognition.getClient(
                    JapaneseTextRecognizerOptions.Builder().build(),
                )
                OcrScript.CHINESE -> TextRecognition.getClient(
                    ChineseTextRecognizerOptions.Builder().build(),
                )
                OcrScript.KOREAN -> TextRecognition.getClient(
                    KoreanTextRecognizerOptions.Builder().build(),
                )
                OcrScript.DEVANAGARI -> TextRecognition.getClient(
                    DevanagariTextRecognizerOptions.Builder().build(),
                )
            }
        }
    }

    private fun releaseAndContinue(frame: DecodedFrame) {
        current.compareAndSet(frame, null)
        frame.close()
        inFlight.set(false)
        if (!closed.get() && !paused.get()) kick()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        holder.close()
        synchronized(recognizerLock) {
            recognizers.values.forEach(TextRecognizer::close)
            recognizers.clear()
        }
        current.getAndSet(null)?.close()
        inFlight.set(false)
    }

    private companion object {
        const val LIVE_OCR_MIN_INTERVAL_MS = 300L
    }
}

internal class OverlayEmissionPolicy {
    private var previous: String? = null

    fun shouldEmit(recognizedText: String): Boolean {
        val normalized = recognizedText.lineSequence()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter(String::isNotBlank)
            .joinToString("\n")
        if (normalized.isBlank() || normalized == previous) return false
        previous = normalized
        return true
    }

    fun reset() {
        previous = null
    }
}
