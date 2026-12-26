package com.anezium.rokidbus.glasses

import android.hardware.camera2.CaptureResult
import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.junit.Assert.*
import org.junit.Test

class VisionStreamControllerTest {
    @Test fun leaseEndsOnDeadlineDisconnectOrForegroundCamera() {
        val sessions = CameraSessionTracker()
        val gate = VisionGate(sessions::isActive)
        val request = V.Start("id")
        assertTrue(gate.acquire(request, 5))
        assertFalse(gate.acquire(request, 10))
        assertTrue(gate.canEmit(request, 60004))
        assertFalse(gate.canEmit(request, 60005))
        assertNull(gate.failure(60004, true))
        assertEquals(V.Reason.EXPIRED, gate.failure(60005, true))
        assertEquals(V.Reason.LINK_DOWN, gate.failure(42, false))
        sessions.onSessionState("foreground", "opened")
        assertFalse(gate.canEmit(request, 42))
        assertEquals(V.Reason.CAMERA_PREEMPTED, gate.failure(42, true))
        assertSame(request, gate.release())
        assertNull(gate.release())
        assertFalse(gate.acquire(request, 50))
        sessions.onSessionState("foreground", "closed")
        assertTrue(gate.acquire(request, 51))
    }

    @Test fun waitsForExposureOrOneSecondFromTheFirstImage() {
        for (state in listOf(CaptureResult.CONTROL_AE_STATE_CONVERGED, CaptureResult.CONTROL_AE_STATE_LOCKED)) {
            val warmup = ExposureWarmup()
            assertFalse(warmup.canCapture(0))
            warmup.update(CaptureResult.CONTROL_AE_STATE_SEARCHING)
            assertFalse(warmup.canCapture(350))
            warmup.update(state)
            assertTrue(warmup.canCapture(400))
            warmup.update(null)
            assertTrue(warmup.canCapture(450))
        }
        val manual = ExposureWarmup()
        assertFalse(manual.canCapture(100))
        assertFalse(manual.canCapture(1099))
        assertTrue(manual.canCapture(1100))
    }

    @Test fun oneWriteAtATimeEvenOnSlowLink() {
        val gate = FrameGate(2000)
        assertTrue(gate.claim(0))
        assertFalse(gate.claim(3000))
        gate.complete()
        assertTrue(gate.claim(3001))
        gate.complete()
        assertFalse(gate.claim(5000))
        assertTrue(gate.claim(5001))
    }

    @Test fun cueSurvivesMissingOrCombinedPluginPin() {
        val cue = cameraPin(null)
        assertEquals("CAM", cue.content.title)
        val mic = cue.copy(content = cue.content.copy(title = "MIC"))
        assertEquals("MIC · CAM", cameraPin(cameraPin(mic)).content.title)
        assertEquals("MIC", mic.content.title)
    }
}
