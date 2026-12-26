package com.anezium.rokidbus.plugin.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anezium.rokidbus.client.plugin.NexusPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

internal fun liveDuration(seconds: Int) = seconds.takeIf { it == 30 || it == 60 || it == 120 } ?: 60
internal fun liveCountdown(seconds: Int) = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

/** Main-thread owner. The deadline runs independently of the snapshot callback and JPEG worker. */
internal class LiveVisionController(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val allowed: () -> Boolean,
    private val duration: () -> Int,
    private val pin: (NexusPin?) -> Boolean,
    private val capture: suspend () -> ByteArray?,
    private val send: (ByteArray) -> Unit,
    private val changed: (Int) -> Unit,
) {
    var seconds = 0
        private set
    private var deadline = 0L
    private var timer: Job? = null
    private var camera: Job? = null
    private var single = false
    private var lastPinAt: Long? = null

    private var cutoff = false

    fun start(wearer: Boolean = false): Boolean {
        if (cutoff && !wearer) return false
        if (!allowed() || single) return false
        if (seconds > 0) return true
        val limit = liveDuration(duration())
        if (!indicate(limit)) return false
        if (wearer) cutoff = false
        deadline = now() + limit * 1000L
        seconds = limit
        changed(seconds)
        timer = scope.launch {
            while (true) {
                delay(1000)
                val left = ((deadline - now() + 999) / 1000).toInt()
                if (left <= 0) cutoff = true
                val refresh = now() - (lastPinAt ?: 0) >= 1_000L
                if (left <= 0 || !allowed() || (refresh && !indicate(left))) {
                    stop()
                    break
                }
                seconds = left
                changed(left)
            }
        }
        camera = scope.launch {
            while (now() < deadline && allowed()) {
                val started = now()
                if (!frame()) {
                    stop()
                    break
                }
                delay((4000 - (now() - started)).coerceAtLeast(200))
            }
        }
        return true
    }

    fun cameraShown(at: Long) {
        lastPinAt = at
    }

    private fun indicate(left: Int, ttl: Long = 5_000L): Boolean {
        // The hub rejects a second show inside 500 ms, even after an explicit hide.
        val time = now()
        if (lastPinAt?.let { time - it < LivePrivacyCue.MIN_SHOW_INTERVAL_MS } == true) return false
        if (!pin(NexusPin("CAM", listOf("Live vision · ${liveCountdown(left)}"), ttlMs = ttl))) return false
        lastPinAt = maxOf(time, lastPinAt ?: time)
        return true
    }

    suspend fun photo(): Boolean {
        if (!allowed() || seconds > 0 || single || !indicate(8, 9_000L)) return false
        single = true
        deadline = now() + 8_000L
        return coroutineScope {
            val request = async { withTimeoutOrNull(8_000L) { frame() } == true }
            camera = request
            try {
                request.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                false
            } finally {
                if (camera === request && single) {
                    single = false
                    pin(null)
                }
            }
        }
    }

    private suspend fun frame(): Boolean {
        if (now() - (lastPinAt ?: return false) >= (if (single) 9_000L else 5_000L)) return false
        val jpeg = try {
            withTimeoutOrNull(8000) { capture() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (jpeg == null || jpeg.size !in 1..LIVE_MAX_JPEG_BYTES || now() >= deadline || !allowed()) return false
        if (now() - (lastPinAt ?: return false) >= (if (single) 9_000L else 5_000L)) return false
        send(jpeg)
        return true
    }

    fun stop(wearer: Boolean = false) {
        if (wearer || seconds > 0 && now() >= deadline) cutoff = true
        deadline = 0
        timer?.cancel()
        camera?.cancel()
        if (seconds == 0 && !single) return
        single = false
        seconds = 0
        pin(null)
        changed(0)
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
