package com.anezium.rokidbus.plugin.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusVisionStopReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

internal fun interface LiveStream {
    fun stop()
}

/** Main thread only. A capture and a stream share a single camera and privacy cue. */
internal class LiveVisionController(
    private val allowed: () -> Boolean,
    private val pin: (NexusPin?) -> Boolean,
    private val capture: suspend () -> ByteArray?,
    private val send: (ByteArray) -> Unit,
    private val changed: (Boolean) -> Unit,
    private val supported: () -> Boolean = { false },
    private val open: ((ByteArray) -> Unit, (NexusVisionStopReason?) -> Unit) -> LiveStream? = { _, _ -> null },
    private val now: () -> Long = { 0L },
    private val failed: () -> Unit = {},
    private val sendFrame: (ByteArray) -> Unit = send,
) {
    private var camera: Job? = null
    private var stream: LiveStream? = null
    private var token: CompletableDeferred<NexusVisionStopReason?>? = null
    private var deadline = 0L
    val streaming get() = token != null
    val capturing get() = camera != null || streaming
    val supportsStream get() = supported()
    val remainingSeconds: Long? get() =
        if (streaming) ((deadline - now()).coerceAtLeast(0) + 999) / 1000 else null

    fun startStream(): Boolean = beginStream(CompletableDeferred())

    /** The HUD accepts submission immediately. A tool needs the glasses' actual result. */
    suspend fun startStreamAndAwaitError(): String? {
        if (streaming) return "already_watching"
        if (!supported()) return "unsupported"
        val startup = CompletableDeferred<NexusVisionStopReason?>()
        if (!beginStream(startup) && !startup.isCompleted) return "camera_unavailable"
        var confirmed = false
        return try {
            val reason = withTimeout(5_000) { startup.await() }
            confirmed = reason == null && token === startup
            if (confirmed) null else (reason ?: NexusVisionStopReason.STOPPED).name.lowercase()
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            "timeout"
        } finally {
            if (!confirmed && token === startup) stopStream()
        }
    }

    private fun beginStream(generation: CompletableDeferred<NexusVisionStopReason?>): Boolean {
        if (capturing || !allowed() || !supported()) return false
        if (!pin(NexusPin("CAM", ttlMs = 61_000L))) {
            pin(null)
            return false
        }
        token = generation
        deadline = now() + 60_000
        val opened = runCatching {
            open({ bytes ->
                if (token === generation && generation.isCompleted) {
                    tick()
                    if (streaming && bytes.size in 1..LIVE_MAX_JPEG_BYTES) {
                        runCatching { sendFrame(bytes) }.onFailure { stopStream(); failed() }
                    }
                }
            }, { reason ->
                if (token === generation) {
                    if (reason != null) {
                        token = null
                        stream = null
                        finish()
                        if (reason != NexusVisionStopReason.STOPPED && reason != NexusVisionStopReason.EXPIRED) failed()
                    }
                    generation.complete(reason)
                }
            })
        }.getOrNull()
        if (token !== generation) return false
        if (opened == null) {
            token = null
            finish()
            return false
        }
        stream = opened
        changed(true)
        return true
    }

    fun tick() {
        if (streaming && (now() >= deadline || !allowed() || !supported())) stopStream()
    }

    fun stopStream() {
        val startup = token ?: return
        token = null
        val previous = stream
        stream = null
        try {
            previous?.stop()
        } finally {
            finish()
            startup.complete(NexusVisionStopReason.STOPPED)
        }
    }

    suspend fun photo(): Boolean = shoot() == true

    /** Whether the photo was sent, or null when [stop] ended the capture. */
    suspend fun shoot(): Boolean? {
        if (capturing || !allowed()) return false
        if (!pin(NexusPin("CAM", ttlMs = PIN_TTL_MS))) {
            pin(null)
            return false
        }
        return coroutineScope {
            // Lazy: on an immediate dispatcher the capture would otherwise run before it is announced.
            val request = async(start = CoroutineStart.LAZY) {
                withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { frame() } == true
            }
            camera = request
            try {
                changed(true)
                request.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                request.cancel()
                if (camera === request) finish()
            }
        }
    }

    private suspend fun frame(): Boolean = try {
        val jpeg = capture()
        currentCoroutineContext().ensureActive()
        if (jpeg == null || jpeg.size !in 1..LIVE_MAX_JPEG_BYTES || !allowed()) false
        else {
            send(jpeg)
            true
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun stop() {
        stopStream()
        val request = camera ?: return
        request.cancel()
        finish()
    }

    private fun finish() {
        camera = null
        pin(null)
        changed(false)
    }

    private companion object {
        const val CAPTURE_TIMEOUT_MS = 8_000L
        /** Outlives the capture, so the cue never expires under a slow one. */
        const val PIN_TTL_MS = 9_000L
    }
}

internal suspend fun liveJpeg(jpeg: ByteArray): ByteArray? = withContext(Dispatchers.Default) {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
    val edge = maxOf(opts.outWidth, opts.outHeight)
    if (edge !in 1..16384) return@withContext null
    opts.inJustDecodeBounds = false
    while (edge / opts.inSampleSize.coerceAtLeast(1) > 1536) opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
    val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return@withContext null
    try {
        val scale = (768f / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1f)
        val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        try {
            val stream = ByteArrayOutputStream()
            if (scaled.compress(Bitmap.CompressFormat.JPEG, 70, stream) && stream.size() <= LIVE_MAX_JPEG_BYTES) {
                stream.toByteArray()
            } else null
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    } finally {
        bitmap.recycle()
    }
}
