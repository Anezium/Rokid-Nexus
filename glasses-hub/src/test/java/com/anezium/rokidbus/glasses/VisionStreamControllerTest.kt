package com.anezium.rokidbus.glasses

import com.anezium.rokidbus.shared.VisionStreamContract as V
import org.junit.Assert.*
import org.junit.Test

class VisionStreamControllerTest {
    @Test fun leaseEndsOnDeadlineDisconnectOrForegroundCamera() {
        val gate = VisionGate()
        val request = V.Start("id")
        assertTrue(gate.acquire(request, 5))
        assertFalse(gate.acquire(request, 10))
        assertTrue(gate.canEmit(request, 60004))
        assertFalse(gate.canEmit(request, 60005))
        assertNull(gate.failure(60004, true))
        assertEquals(V.Reason.EXPIRED, gate.failure(60005, true))
        assertEquals(V.Reason.LINK_DOWN, gate.failure(42, false))
        gate.foreground = true
        assertEquals(V.Reason.CAMERA_PREEMPTED, gate.failure(42, true))
        assertSame(request, gate.release())
        assertNull(gate.release())
        assertFalse(gate.acquire(request, 50))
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
