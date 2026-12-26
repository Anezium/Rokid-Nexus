package com.anezium.rokidbus.glasses

import android.app.Service
import android.content.Intent
import android.os.SystemClock
import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class VisionStreamServiceTest {
    private val gate = VisionStreamController::class.java.getDeclaredField("gate").apply {
        isAccessible = true
    }.get(VisionStreamController) as VisionGate

    private fun rejectedStart(id: String) {
        val service = Robolectric.setupService(VisionStreamService::class.java)
        val intent = Intent().putExtra("sessionId", id)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 17))
        val shadow = shadowOf(service)
        assertEquals(4792, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isForegroundStopped)
        assertTrue(service.getSystemService(android.app.NotificationManager::class.java).activeNotifications.isEmpty())
        assertEquals(17, shadow.stopSelfId)
        assertFalse(PinController.visionActive)
    }

    @Test fun openingForegroundCameraPreemptsTheMainProcessLease() {
        val tracker = GlassesHub::class.java.getDeclaredField("cameraSessionTracker").apply {
            isAccessible = true
        }.get(GlassesHub) as CameraSessionTracker
        assertTrue(gate.acquire(V.Start("vision"), SystemClock.elapsedRealtime()))
        tracker.onSessionState("camera", "opened")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(gate.active)
        assertFalse(gate.acquire(V.Start("vision"), SystemClock.elapsedRealtime()))
        tracker.onSessionState("camera", "closed")
    }

    @Test fun cancelledBeforeDeliveryStillEntersForeground() {
        assertTrue(gate.acquire(V.Start("cancelled"), SystemClock.elapsedRealtime()))
        gate.release()
        rejectedStart("cancelled")
    }

    @Test fun staleDeliveryLeavesNewLeaseIntact() {
        val next = V.Start("next")
        assertTrue(gate.acquire(next, SystemClock.elapsedRealtime()))
        rejectedStart("stale")
        assertSame(next, gate.release())
    }

    @Test fun linkDownBeforeDeliveryReleasesLeaseAndStopsOnlyThisStart() {
        assertTrue(gate.acquire(V.Start("lost"), SystemClock.elapsedRealtime()))
        rejectedStart("lost")
        assertNull(gate.active)
    }

    @Test fun attachHoldsBoundedScreenBrightWakeLockUntilStop() {
        ShadowPowerManager.reset()
        val previousLinkUp = VisionStreamController.linkUp
        VisionStreamController.linkUp = { true }
        val service = Robolectric.setupService(VisionStreamService::class.java)
        try {
            val request = V.Start("wake", maxDurationMs = 30_000L)
            assertTrue(gate.acquire(request, SystemClock.elapsedRealtime()))
            val attached = VisionStreamController.attach(service, "wake")
            assertSame(request, attached)
            val lock = ShadowPowerManager.getLatestWakeLock()
            assertNotNull(lock)
            assertTrue(lock!!.isHeld)
            assertFalse(shadowOf(lock).isReferenceCounted)
            assertEquals("rokidbus:vision-stream", shadowOf(lock).tag)
            VisionStreamController.cueLost()
            assertFalse(lock.isHeld)
            assertFalse(PinController.visionActive)
            assertNull(gate.active)
        } finally {
            VisionStreamController.cueLost()
            VisionStreamController.linkUp = previousLinkUp
            shadowOf(android.os.Looper.getMainLooper()).idle()
            ShadowPowerManager.reset()
        }
    }
}
