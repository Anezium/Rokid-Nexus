package com.anezium.rokidbus.glasses

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.VisionStreamContract as V
import com.anezium.rokidbus.shared.VisionStreamContract.Reason
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

class VisionStreamService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var images: HandlerThread? = null
    private var capture: CameraCaptureSession? = null

    override fun onBind(intent: Intent?) = null

    private lateinit var notification: Notification

    override fun onCreate() {
        super.onCreate()
        val channel = "vision"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Camera", NotificationManager.IMPORTANCE_LOW))
        notification = Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("Camera active").build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(4792, notification)
        val request = VisionStreamController.attach(this, intent?.getStringExtra("sessionId"))
        if (request == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        } else {
            // The accessibility window attaches on the next traversal. Fail closed without it.
            main.postDelayed({
                guard(request) {
                    if (!PinOverlayRenderer.cueVisible()) VisionStreamController.cueLost()
                    else {
                        open(request)
                        watch(request)
                    }
                }
            }, 100)
        }
        return START_NOT_STICKY
    }

    private fun watch(request: V.Start) {
        main.postDelayed({
            if (VisionStreamController.check(request)) {
                if (!PinOverlayRenderer.cueVisible()) VisionStreamController.cueLost()
                else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    VisionStreamController.fail(request, Reason.PERMISSION_DENIED)
                } else watch(request)
            }
        }, 250)
    }

    private inline fun guard(request: V.Start, block: () -> Unit) {
        if (!VisionStreamController.check(request)) return
        try {
            block()
        } catch (_: SecurityException) {
            VisionStreamController.fail(request, Reason.PERMISSION_DENIED)
        } catch (_: Exception) {
            VisionStreamController.fail(request, Reason.CAPTURE_FAILED)
        }
    }

    @Suppress("DEPRECATION")
    private fun open(request: V.Start) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException()
        }
        val manager = getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.first()
        val info = manager.getCameraCharacteristics(id)
        val size = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.YUV_420_888)
            .filter { maxOf(it.width, it.height) <= V.MAX_LONG_EDGE_PX && it.width % 2 == 0 && it.height % 2 == 0 }
            .maxBy { it.width * it.height }
        val rotation = CameraOrientation.sensorToDisplayRotationDegrees(
            info[CameraCharacteristics.SENSOR_ORIENTATION]!!,
            CameraOrientation.displayRotationDegrees(getSystemService(WindowManager::class.java).defaultDisplay.rotation),
            info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT,
        )
        val fps = info[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
            ?.filter { it.lower == it.upper && it.lower >= 5 }?.minByOrNull { it.upper }
        val thread = HandlerThread("VisionImages").also { images = it; it.start() }
        val output = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        reader = output
        val imageHandler = Handler(thread.looper)
        val listener = VisionImages(request, rotation, getSystemService(PowerManager::class.java))
        output.setOnImageAvailableListener(listener, imageHandler)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                VisionStreamController.fail(request, Reason.CAMERA_PREEMPTED)
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                VisionStreamController.fail(request, when (error) {
                    ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> Reason.BUSY
                    ERROR_CAMERA_DISABLED -> Reason.PERMISSION_DENIED
                    else -> Reason.CAPTURE_FAILED
                })
            }

            override fun onOpened(camera: CameraDevice) {
                if (!VisionStreamController.check(request)) return camera.close()
                device = camera
                guard(request) {
                    val preview = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(output.surface)
                        fps?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                    }.build()
                    camera.createCaptureSession(listOf(output.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            VisionStreamController.fail(request, Reason.CAPTURE_FAILED)
                        }

                        override fun onConfigured(session: CameraCaptureSession) {
                            if (!VisionStreamController.check(request)) return session.close()
                            capture = session
                            guard(request) {
                                session.setRepeatingRequest(preview, listener, imageHandler)
                                VisionStreamController.report(request.sessionId)
                            }
                        }
                    }, main)
                }
            }
        }, main)
    }

    internal fun shutdown() {
        runCatching { capture?.close() }
        capture = null
        runCatching { device?.close() }
        device = null
        val output = reader
        reader = null
        images?.let { thread ->
            // Close after any image currently borrowed by the conversion thread.
            Handler(thread.looper).post { output?.close(); thread.quitSafely() }
        }
        images = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        VisionStreamController.destroyed(this)
        super.onDestroy()
    }
}

internal class ExposureWarmup {
    private var ready = false
    private var firstFrameMs: Long? = null

    fun update(state: Int?) {
        if (state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            state == CaptureResult.CONTROL_AE_STATE_LOCKED) ready = true
    }

    fun canCapture(nowMs: Long): Boolean {
        val first = firstFrameMs ?: nowMs.also { firstFrameMs = it }
        return ready || nowMs - first >= 1_000L
    }
}

private class VisionImages(
    private val request: V.Start,
    private val rotation: Int,
    private val power: PowerManager,
) :
    CameraCaptureSession.CaptureCallback(), ImageReader.OnImageAvailableListener {
    private val gate = FrameGate(request.intervalMs)
    private var seq = 0L
    private val warmup = ExposureWarmup()

    override fun onCaptureCompleted(
        session: CameraCaptureSession,
        request: CaptureRequest,
        result: TotalCaptureResult,
    ) {
        warmup.update(result[CaptureResult.CONTROL_AE_STATE])
    }

    override fun onImageAvailable(reader: ImageReader) {
        try {
            val now = SystemClock.elapsedRealtime()
            val jpeg = reader.acquireLatestImage()?.use { image ->
                if (!warmup.canCapture(now) || !canSend() || !gate.claim(now)) return
                image.jpeg(rotation)
            } ?: return
            val size = CameraOrientation.orientedSize(reader.width, reader.height, rotation)
            val frame = V.Frame(request.sessionId, seq++, size.width, size.height, now)
            sender.execute {
                try {
                    if (canSend() &&
                        !GlassesHub.sendToPhone(BusPaths.CAMERA_VISION_FRAME, frame.json(), jpeg)
                    ) VisionStreamController.fail(request, Reason.LINK_DOWN)
                } finally {
                    gate.complete()
                }
            }
        } catch (_: Exception) {
            VisionStreamController.fail(request, Reason.CAPTURE_FAILED)
        }
    }

    private fun canSend(): Boolean {
        if (!VisionStreamController.canEmit(request)) return false
        if (power.isInteractive) return true
        VisionStreamController.fail(request, Reason.ERROR)
        return false
    }

    private fun Image.jpeg(rotation: Int): ByteArray {
        val out = CameraOrientation.orientedSize(width, height, rotation)
        val bytes = ByteArray(width * height * 3 / 2)
        // Rotate each plane directly into NV21, respecting padded and interleaved chroma.
        planes.forEachIndexed { index, plane ->
            val w = if (index == 0) width else width / 2
            val h = if (index == 0) height else height / 2
            val buffer = plane.buffer
            val base = buffer.position()
            for (y in 0 until h) for (x in 0 until w) {
                val pos = when (rotation) {
                    90 -> x * h + h - 1 - y
                    180 -> w * h - 1 - y * w - x
                    270 -> (w - 1 - x) * h + y
                    else -> y * w + x
                }
                val dest = if (index == 0) pos else width * height + 2 * pos + (2 - index)
                bytes[dest] = buffer.get(base + y * plane.rowStride + x * plane.pixelStride)
            }
        }
        val yuv = YuvImage(bytes, ImageFormat.NV21, out.width, out.height, null)
        val stream = ByteArrayOutputStream()
        for (quality in intArrayOf(V.DEFAULT_JPEG_QUALITY, 40, 25)) {
            stream.reset()
            check(yuv.compressToJpeg(Rect(0, 0, out.width, out.height), quality, stream))
            if (stream.size() in 1..V.MAX_FRAME_BYTES) return stream.toByteArray()
        }
        error("Oversized vision frame")
    }

    companion object {
        private val sender = Executors.newSingleThreadExecutor()
    }
}
