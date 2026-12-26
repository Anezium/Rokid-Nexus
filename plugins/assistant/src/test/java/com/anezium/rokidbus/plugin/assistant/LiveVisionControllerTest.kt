package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusPin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVisionControllerTest {
    private class Rig(var allowed: Boolean = true, val shot: suspend () -> ByteArray?) {
        var pin: NexusPin? = null
        var captures = 0
        var sent = 0
        val changes = mutableListOf<Boolean>()
        val camera = LiveVisionController({ allowed }, { pin = it; true }, {
            assertEquals("CAM", pin?.title)
            assertEquals(9_000L, pin?.ttlMs)
            captures++
            shot()
        }, { sent++ }, { changes += it })

        fun assertIdle() {
            assertFalse(camera.capturing)
            assertNull(pin)
            assertEquals(listOf(true, false), changes)
        }
    }

    @Test fun onePhotoShowsItsCueOnlyWhileItIsTaken() = runTest {
        val rig = Rig { delay(2_000); byteArrayOf(1) }
        val photo = async { rig.camera.photo() }
        runCurrent()
        assertTrue(rig.camera.capturing)
        assertEquals(listOf(true), rig.changes)
        assertEquals("CAM", rig.pin?.title)
        assertTrue(photo.await())
        assertEquals(2_000L, testScheduler.currentTime)
        rig.assertIdle()
        advanceTimeBy(120_000)
        assertEquals("nothing is captured after the first photo", 1, rig.captures)
        assertEquals(1, rig.sent)
        assertTrue(rig.camera.photo())
        assertEquals(2, rig.captures)
    }

    @Test fun aSecondRequestDuringACaptureIsRejected() = runTest {
        val rig = Rig { delay(2_000); byteArrayOf(1) }
        val photo = async { rig.camera.photo() }
        runCurrent()
        assertFalse(rig.camera.photo())
        assertTrue(rig.camera.capturing)
        assertEquals("CAM", rig.pin?.title)
        assertTrue(photo.await())
        assertEquals(1, rig.captures)
        rig.assertIdle()
    }

    @Test fun failedCapturesClearTheCue() = runTest {
        val shots = listOf<suspend () -> ByteArray?>(
            { null }, { ByteArray(0) }, { ByteArray(LIVE_MAX_JPEG_BYTES + 1) }, { error("camera") },
        )
        for (shot in shots) {
            val rig = Rig(shot = shot)
            assertEquals(false, rig.camera.shoot())
            assertEquals(0, rig.sent)
            rig.assertIdle()
        }
    }

    @Test fun aPhotoTimesOutAfterEightSeconds() = runTest {
        val rig = Rig { delay(8_100); byteArrayOf(1) }
        assertEquals(false, rig.camera.shoot())
        assertEquals(8_000L, testScheduler.currentTime)
        assertEquals(0, rig.sent)
        rig.assertIdle()
    }

    @Test fun stopCancelsTheCaptureAndClearsTheCueAtOnce() = runTest {
        var cancelled = false
        val rig = Rig { try { delay(3_000); byteArrayOf(1) } finally { cancelled = true } }
        rig.camera.stop()
        assertTrue("nothing to stop", rig.changes.isEmpty())
        val photo = async { rig.camera.shoot() }
        runCurrent()
        rig.camera.stop()
        rig.assertIdle()
        assertNull(photo.await())
        assertTrue(cancelled)
        assertEquals(0, rig.sent)
        rig.assertIdle()
    }

    @Test fun cancellingTheCallerClearsTheCue() = runTest {
        val rig = Rig { delay(3_000); byteArrayOf(1) }
        val caller = launch { rig.camera.photo() }
        runCurrent()
        caller.cancelAndJoin()
        assertEquals(0, rig.sent)
        rig.assertIdle()
    }

    @Test fun permissionIsCheckedBeforeAndAfterTheCapture() = runTest {
        val rig = Rig(allowed = false) { delay(1_000); byteArrayOf(1) }
        assertFalse(rig.camera.photo())
        assertEquals(0, rig.captures)
        rig.allowed = true
        val photo = async { rig.camera.photo() }
        runCurrent()
        rig.allowed = false
        assertFalse(photo.await())
        assertEquals(0, rig.sent)
        rig.assertIdle()
    }

    @Test fun noCueNoCamera() = runTest {
        val pins = mutableListOf<NexusPin?>()
        val camera = LiveVisionController({ true }, { pins += it; false }, { error("must not capture") }, {}, {})
        assertFalse(camera.photo())
        assertFalse(camera.capturing)
        assertNull("a refused cue is not left for the microphone cue to show", pins.last())
    }

    @Test fun theSharedPinReturnsToTheMicrophoneAfterThePhoto() = runTest {
        val pins = mutableListOf<Pair<Long, String?>>()
        val cue = LivePrivacyCue({ testScheduler.currentTime }, { pins.add(testScheduler.currentTime to it?.title) })
        cue.microphone(true)
        val camera = LiveVisionController({ true }, cue::camera, {
            assertTrue(cue.beforeCapture())
            assertEquals("MIC · CAM", pins.last().second)
            delay(2_000)
            byteArrayOf(1)
        }, {}, {})
        assertTrue(camera.photo())
        assertEquals(listOf(0L to "MIC", 650L to "MIC · CAM", 2_650L to null, 2_650L to "MIC"), pins)
    }
}
