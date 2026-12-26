package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveAudioDebugTapTest {
    @get:Rule val folder = TemporaryFolder()

    private fun pcm(samples: Int, amplitude: Short): ByteArray = ByteArray(samples * 2).also { out ->
        for (i in 0 until samples) {
            out[i * 2] = (amplitude.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((amplitude.toInt() shr 8) and 0xFF).toByte()
        }
    }

    @Test fun mixesResampledInputAndOutputOnWallClockTimelineAndWritesValidWav() {
        var time = 1_000L
        val dir = folder.newFolder("debug-live-audio")
        val recorder = LiveAudioDebugRecorder { time }

        val started = recorder.start(dir, "qa-demo", maxSeconds = 10)
        assertTrue(started.getBoolean("recording"))
        assertEquals("qa-demo.wav", started.getString("file"))

        // 100 ms of 16 kHz input at t = 500 ms
        time = 1_500L
        recorder.onInput(pcm(1_600, 10_000))

        // 50 ms of 24 kHz output at t = 1500 ms (and overlapping clip test at t = 1500 ms)
        time = 2_500L
        recorder.onOutput(pcm(1_200, 25_000), 0, 2_400)
        recorder.onInput(pcm(800, 25_000))

        time = 3_000L
        val summary = recorder.stop()
        assertFalse(summary.getBoolean("recording"))
        assertEquals(2_000L, summary.getLong("durationMs"))
        assertEquals(4_800L, summary.getLong("inputBytes"))
        assertEquals(2_400L, summary.getLong("outputBytes"))

        val wav = File(summary.getString("path"))
        assertTrue(wav.isFile)
        val bytes = wav.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        val header = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24_000, header.getInt(24))
        assertEquals(2_000 * 24 * 2, header.getInt(40))
        assertEquals(44 + 2_000 * 24 * 2, bytes.size)

        // Silence before t=500ms, non-zero input around t=520ms, clamped overlap at t=1510ms
        val data = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, data.getShort(100 * 2).toInt())
        assertEquals(10_000, data.getShort((520 * 24) * 2).toInt())
        assertEquals(Short.MAX_VALUE.toInt(), data.getShort((1510 * 24) * 2).toInt())

        val cleared = recorder.clear(dir)
        assertEquals(1, cleared.getInt("deleted"))
        assertFalse(wav.exists())
    }

    @Test fun rejectsPathTraversalAndAutoCapsDuration() {
        var time = 0L
        val dir = folder.newFolder("safe")
        val recorder = LiveAudioDebugRecorder { time }
        try {
            recorder.start(dir, "../escape.wav")
            fail("Expected invalid file name rejection")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        recorder.start(dir, "cap.wav", maxSeconds = 1) // clamped to MIN_SECONDS (5s)
        time = 6_000L
        recorder.onOutput(pcm(480, 1_000), 0, 960)
        val status = recorder.status()
        assertFalse(status.getBoolean("recording"))
        assertTrue(File(dir, "cap.wav").isFile)
    }
}
