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
                assertTrue(pin?.lines.orEmpty().isEmpty())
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

    @Test fun earlyWakeRechecksTheClockAndDelayedCameraPinMovesTheFirstRefresh() = runTest {
        val pins = mutableListOf<Pair<Long, String?>>()
        lateinit var camera: LiveVisionController
        fun clock() = testScheduler.currentTime.let { if (it >= 650) it - 40 else it }
        val cue = LivePrivacyCue(::clock, { pins.add(clock() to it?.title) }, { camera.cameraShown(it) })
        cue.microphone(true)
        var captures = 0
        camera = LiveVisionController(this, ::clock, { true }, { 30 }, cue::camera, {
            assertTrue(cue.beforeCapture())
            assertEquals("MIC · CAM", pins.last().second)
            captures++
            byteArrayOf(1)
        }, {}, {})
        assertTrue(camera.start())
        advanceTimeBy(689)
        assertEquals(0, captures)
        advanceTimeBy(312)
        assertEquals(1, captures)
        assertEquals(listOf(0L to "MIC", 650L to "MIC · CAM"), pins)
        advanceTimeBy(1000)
        assertEquals(1960L, pins.last().first)
        camera.stop()
    }

    @Test fun wearerCutoffSurvivesUnavailableRestartAndMuteUpdatesSingleCapture() = runTest {
        var granted = true
        val pins = mutableListOf<NexusPin?>()
        val cue = LivePrivacyCue({ testScheduler.currentTime }, pins::add)
        val camera = LiveVisionController(this, { testScheduler.currentTime }, { granted }, { 30 },
            cue::camera, { assertTrue(cue.beforeCapture()); delay(2000); byteArrayOf(1) }, {}, {})
        assertTrue(camera.start())
        camera.stop(wearer = true)
        granted = false
        assertFalse(camera.start(wearer = true))
        granted = true
        advanceTimeBy(700)
        assertFalse(camera.start())
        cue.microphone(true)
        val photo = async { camera.photo() }
        advanceTimeBy(1400)
        assertEquals("MIC · CAM", pins.last()?.title)
        cue.microphone(false)
        assertEquals("CAM", pins.last()?.title)
        assertFalse(camera.start(wearer = true))
        assertTrue(photo.await())
        assertFalse(camera.start())
        assertTrue(camera.start(wearer = true))
        camera.stop()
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

    @Test fun continuousVisionToleratesSlowFramesAndStopsAfterThreeConsecutiveMisses() = runTest {
        var pin: NexusPin? = null
        var attempt = 0
        var sent = 0
        val camera = LiveVisionController(this, { testScheduler.currentTime }, { true }, { 60 }, { pin = it; true }, {
            when (++attempt) {
                1 -> { delay(10_000); byteArrayOf(1) }
                2 -> null
                3 -> byteArrayOf(2)
                else -> null
            }
        }, { sent++ }, {})
        assertTrue(camera.start())
        advanceTimeBy(16_000)
        runCurrent()
        assertEquals(2, sent)
        assertTrue(camera.seconds > 0)
        assertEquals("CAM", pin?.title)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, camera.seconds)
        assertNull(pin)
    }
}
