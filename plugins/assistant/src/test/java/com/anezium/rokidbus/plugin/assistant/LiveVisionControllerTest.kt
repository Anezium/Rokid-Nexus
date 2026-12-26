package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusPin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVisionControllerTest {
    @Test fun indicationPrecedesCaptureAndExpiryCancelsSlowFrame() = runTest {
        var granted = false
        var pin: NexusPin? = null
        var captures = 0
        var sent = 0
        val ticks = mutableListOf<Int>()
        val camera = LiveVisionController(this, { testScheduler.currentTime }, { granted }, { 30 },
            { pin = it; true }, {
                assertEquals("CAM", pin?.title)
                assertEquals(5000L, pin?.ttlMs)
                captures++
                delay(5100)
                byteArrayOf(1)
            }, { sent++ }, ticks::add)
        assertFalse(camera.start())
        granted = true
        assertTrue(camera.start())
        advanceTimeBy(30000)
        runCurrent()
        assertEquals(6, captures)
        assertEquals(5, sent)
        assertEquals((30 downTo 0).toList(), ticks)
        assertNull(pin)
        assertEquals(60, liveDuration(0))
        assertFalse(camera.start())
        assertTrue(camera.start(wearer = true))
        camera.stop()
    }

    @Test fun stoppingSinglePhotoCancelsPendingCapture() = runTest {
        var cancelled = false
        var cue: NexusPin? = null
        val camera = LiveVisionController(this, { testScheduler.currentTime }, { true }, { 60 }, { cue = it; true },
            { try { delay(3000); byteArrayOf(1) } finally { cancelled = true } },
            { error("must not send a cancelled image") }, {})
        val pending = async { camera.photo() }
        runCurrent()
        camera.stop()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(pending.await())
        assertNull(cue)
        assertFalse(camera.start())
    }

    @Test fun noCueNoCamera() = runTest {
        val camera = LiveVisionController(this, { 0 }, { true }, { 120 }, { false },
            { error("must not capture") }, {}, {})
        assertFalse(camera.start())
        assertFalse(camera.photo())
    }

    @Test fun jitterDoesNotEndVisionAndSlowPhotoKeepsItsCue() = runTest {
        var clock = 0L
        val pins = mutableListOf<NexusPin?>()
        val camera = LiveVisionController(this, { clock }, { true }, { 30 }, { pins.add(it) },
            { delay(7900); clock += 7900; byteArrayOf(1) }, {}, {})
        assertTrue(camera.start())
        clock = 440
        advanceTimeBy(1100)
        assertEquals(1, pins.size)
        assertTrue(camera.seconds > 0)
        clock = 1500
        advanceTimeBy(1000)
        assertEquals(2, pins.size)
        camera.stop()
        clock += 1000
        assertTrue(camera.photo())
        assertEquals(9_000L, pins.dropLast(1).last()?.ttlMs)
        assertNull(pins.last())
    }

    @Test fun photoTimesOutAndHidesCueAfterEightSeconds() = runTest {
        var pin: NexusPin? = null
        val camera = LiveVisionController(this, { testScheduler.currentTime }, { true }, { 60 }, { pin = it; true },
            { delay(8100); byteArrayOf(1) }, { error("late frame") }, {})
        assertFalse(camera.photo())
        assertEquals(8000L, testScheduler.currentTime)
        assertNull(pin)
    }
}
