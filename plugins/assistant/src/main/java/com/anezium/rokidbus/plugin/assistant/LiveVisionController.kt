package com.anezium.rokidbus.plugin.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anezium.rokidbus.client.plugin.NexusPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
    private val open: ((ByteArray) -> Unit, (Boolean) -> Unit) -> LiveStream? = { _, _ -> null },
    private val now: () -> Long = { 0L },
    private val failed: () -> Unit = {},
) {
    private var camera: Job? = null
    private var stream: LiveStream? = null
    private var token: Any? = null
    private var deadline = 0L
    val streaming get() = token != null
    val capturing get() = camera != null || streaming
    val supportsStream get() = supported()
    val remainingSeconds: Long? get() =
        if (streaming) ((deadline - now()).coerceAtLeast(0) + 999) / 1000 else null

    fun startStream(): Boolean {
        if (capturing || !allowed() || !supported()) return false
        if (!pin(NexusPin("CAM", ttlMs = 61_000L))) {
            pin(null)
            return false
        }
        val generation = Any()
        token = generation
        deadline = now() + 60_000
        val opened = runCatching {
            open({ bytes ->
                if (token === generation) {
                    tick()
                    if (streaming && bytes.size in 1..LIVE_MAX_JPEG_BYTES) {
                        runCatching { send(bytes) }.onFailure { stopStream(); failed() }
                    }
                }
            }, { error ->
                if (token === generation) {
                    token = null
                    stream = null
                    finish()
                    if (error) failed()
                }
            })
        }.getOrNull()
        if (token !== generation) return false
        if (opened == null) {
            stopStream()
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
        if (!streaming) return
        token = null
        val previous = stream
        stream = null
        try {
            previous?.stop()
        } finally {
            finish()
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
