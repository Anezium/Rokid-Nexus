package com.anezium.rokidbus.glasses

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.anezium.rokidbus.shared.BusEnvelope
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.PinSurfaceContent
import com.anezium.rokidbus.shared.PinSurfacePosition
import com.anezium.rokidbus.shared.VisionStreamContract as V
import com.anezium.rokidbus.shared.VisionStreamContract.Reason
import java.util.concurrent.Executors

internal fun cameraPin(pin: NexusPinSurface?): NexusPinSurface {
    val title = when (pin?.content?.title) {
        "MIC", "MIC · CAM" -> "MIC · CAM"
        else -> "CAM"
    }
    val content = pin?.content?.copy(title = title, position = PinSurfacePosition.BOTTOM_RIGHT) ?:
        PinSurfaceContent(title, emptyList(), PinSurfacePosition.BOTTOM_RIGHT, null)
    return NexusPinSurface("hub:vision", 0, content, null)
}

internal class VisionGate(private val foreground: () -> Boolean) {
    @Volatile var active: V.Start? = null
        private set
    @Volatile private var deadline = 0L

    fun acquire(request: V.Start, now: Long): Boolean {
        if (foreground() || active != null) return false
        deadline = now + request.maxDurationMs
        active = request
        return true
    }

    fun failure(now: Long, connected: Boolean): Reason? = when {
        foreground() -> Reason.CAMERA_PREEMPTED
        !connected -> Reason.LINK_DOWN
        now >= deadline -> Reason.EXPIRED
        else -> null
    }

    fun canEmit(request: V.Start, now: Long) = active === request && now < deadline && !foreground()

    fun remainingMs(now: Long): Long = (deadline - now).coerceAtLeast(0L)

    fun release() = active.also { active = null }
}

internal class FrameGate(private val interval: Long) {
    private var next = 0L
    @Volatile private var busy = false

    fun claim(now: Long): Boolean {
        if (busy || now < next) return false
        busy = true
        next = now + interval
        return true
    }

    fun complete() { busy = false }
}

/** All lease transitions and camera device callbacks run on main. Never wait for SPP there. */
internal object VisionStreamController {
    private val main = Handler(Looper.getMainLooper())
    private val replies = Executors.newSingleThreadExecutor()
    private val gate = VisionGate(GlassesHub::isCameraSessionActive)
    internal var linkUp: () -> Boolean = GlassesHub::visionLinkUp
    private var service: VisionStreamService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val expiry = Runnable { stop(Reason.EXPIRED) }

    fun receive(context: Context, envelope: BusEnvelope) {
        val id = V.id(envelope.payload) ?: return
        main.post {
            when (envelope.path) {
                BusPaths.CAMERA_VISION_STOP -> if (gate.active?.sessionId == id) stop(Reason.STOPPED)
                BusPaths.CAMERA_VISION_START -> {
                    val request = V.start(envelope.payload) ?: return@post report(id, Reason.ERROR)
                    if (!linkUp()) return@post report(id, Reason.LINK_DOWN)
                    if (!gate.acquire(request, SystemClock.elapsedRealtime())) return@post report(id, Reason.BUSY)
                    main.postDelayed(expiry, request.maxDurationMs)
                    runCatching {
                        context.startForegroundService(Intent(context, VisionStreamService::class.java)
                            .putExtra("sessionId", id))
                    }.onFailure { stop(if (it is SecurityException) Reason.PERMISSION_DENIED else Reason.ERROR) }
                }
            }
        }
    }

    fun attach(sender: VisionStreamService, id: String?): V.Start? {
        val request = gate.active?.takeIf { it.sessionId == id } ?: return null
        // Check before binding the service so a refusal only stops this startId.
        if (!check(request)) return null
        val remainingMs = gate.remainingMs(SystemClock.elapsedRealtime())
        if (remainingMs <= 0L) {
            stop(Reason.EXPIRED)
            return null
        }
        service = sender
        acquireWakeLock(sender, remainingMs)
        PinController.vision(true)
        return request
    }

    fun current(request: V.Start) = gate.active === request
    fun canEmit(request: V.Start) = gate.canEmit(request, SystemClock.elapsedRealtime()) && linkUp()

    fun cameraOpened() {
        val request = gate.active ?: return
        fail(request, Reason.CAMERA_PREEMPTED)
    }

    fun linkDown() { main.post { stop(Reason.LINK_DOWN) } }
    fun cueLost() = stop(Reason.ERROR)
    fun destroyed(sender: VisionStreamService) {
        if (service === sender) stop(Reason.CAPTURE_FAILED)
    }

    fun check(request: V.Start): Boolean {
        if (!current(request)) return false
        val reason = gate.failure(SystemClock.elapsedRealtime(), linkUp())
        if (reason != null) stop(reason)
        return reason == null
    }

    fun fail(request: V.Start, reason: Reason) {
        main.post { if (current(request)) stop(reason) }
    }

    fun report(id: String, reason: Reason? = null) {
        replies.execute { GlassesHub.sendToPhone(BusPaths.CAMERA_VISION_STATE, V.State(id, reason).json()) }
    }

    // The ROM sleeps the display after 5 s despite FLAG_KEEP_SCREEN_ON on non-focusable overlays.
    @Suppress("DEPRECATION")
    private fun acquireWakeLock(context: Context, timeoutMs: Long) {
        releaseWakeLock()
        if (timeoutMs <= 0L) return
        val power = context.getSystemService(PowerManager::class.java) ?: return
        runCatching {
            power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "rokidbus:vision-stream").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.onSuccess { wakeLock = it }
    }

    private fun releaseWakeLock() {
        val held = wakeLock ?: return
        wakeLock = null
        runCatching { if (held.isHeld) held.release() }
    }

    private fun stop(reason: Reason) {
        val request = gate.release() ?: return
        main.removeCallbacks(expiry)
        releaseWakeLock()
        service?.shutdown()
        service = null
        PinController.vision(false)
        report(request.sessionId, reason)
    }
}
