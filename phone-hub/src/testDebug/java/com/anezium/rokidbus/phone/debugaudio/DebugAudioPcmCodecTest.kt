package com.anezium.rokidbus.phone.debugaudio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class DebugAudioPcmCodecTest {
    @Test
    fun `16 kHz mono pcm16 wav passes through unchanged`() {
        val samples = ShortArray(160) { i -> ((i - 80) * 200).toShort() }
        val pcm = shortsToLeBytes(samples)
        val wav = buildWav(sampleRate = 16_000, channels = 1, bitsPerSample = 16, format = 1, data = pcm)

        assertTrue(DebugAudioPcmCodec.isWavHeader(wav))
        val out = DebugAudioPcmCodec.parseWavToTargetPcm16Le(wav)
        assertArrayEquals(pcm, out)
    }

    @Test
    fun `48 kHz stereo wav downmixes and resamples to 16 kHz mono`() {
        val frames = 4_800 // 100 ms at 48 kHz
        val stereo = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val left = 16_000.toShort()
            val right = 8_000.toShort()
            stereo[i * 2] = left
            stereo[i * 2 + 1] = right
        }
        val wav = buildWav(sampleRate = 48_000, channels = 2, bitsPerSample = 16, format = 1, data = shortsToLeBytes(stereo))

        val out = DebugAudioPcmCodec.parseWavToTargetPcm16Le(wav)
        assertEquals(1_600 * 2, out.size) // 100 ms at 16 kHz mono
        val decoded = leBytesToShorts(out)
        for (s in decoded) {
            assertTrue("expected ~12000 average, got $s", abs(s - 12_000) <= 5)
        }
    }

    @Test
    fun `24 kHz tts style wav resamples cleanly and skips odd-padded extra chunks`() {
        val frames = 2_400 // 100 ms at 24 kHz
        val samples = ShortArray(frames) { i ->
            (sin(2.0 * PI * 440.0 * i / 24_000.0) * 12_000.0).roundToInt().toShort()
        }
        val wav = buildWav(
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
            format = 1,
            data = shortsToLeBytes(samples),
            extraChunkId = "LIST",
            extraChunkBytes = byteArrayOf(1, 2, 3), // odd length triggers RIFF 1-byte pad
        )

        val out = DebugAudioPcmCodec.parseWavToTargetPcm16Le(wav)
        assertEquals(1_600 * 2, out.size)
        val peak = leBytesToShorts(out).maxOf { abs(it.toInt()) }
        assertTrue("expected strong sine peak, got $peak", peak in 10_000..12_500)
    }

    @Test
    fun `ieee float32 and extensible wav formats decode accurately`() {
        val floats = FloatArray(160) { 0.5f }
        val floatBuf = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        floats.forEach { floatBuf.putFloat(it) }
        val floatWav = buildWav(sampleRate = 16_000, channels = 1, bitsPerSample = 32, format = 3, data = floatBuf.array())
        val outFloat = leBytesToShorts(DebugAudioPcmCodec.parseWavToTargetPcm16Le(floatWav))
        assertEquals(160, outFloat.size)
        assertTrue(outFloat.all { abs(it - 16_384) <= 2 })

        val pcm24 = ByteArray(160 * 3)
        for (i in 0 until 160) {
            val v = 4_194_304 // +0.5 of 24-bit signed
            pcm24[i * 3] = (v and 0xFF).toByte()
            pcm24[i * 3 + 1] = ((v ushr 8) and 0xFF).toByte()
            pcm24[i * 3 + 2] = ((v ushr 16) and 0xFF).toByte()
        }
        val extensibleWav = buildExtensibleWav(sampleRate = 16_000, channels = 1, bitsPerSample = 24, subFormat = 1, data = pcm24)
        val outExt = leBytesToShorts(DebugAudioPcmCodec.parseWavToTargetPcm16Le(extensibleWav))
        assertEquals(160, outExt.size)
        assertTrue(outExt.all { abs(it - 16_384) <= 2 })
    }

    @Test
    fun `gain clamps without overflow and padding adds exact silence boundaries`() {
        val raw = shortsToLeBytes(shortArrayOf(20_000, (-20_000).toShort()))
        val amplified = leBytesToShorts(DebugAudioPcmCodec.normalizeRawPcm16Le(raw, gain = 4.0f))
        assertEquals(Short.MAX_VALUE, amplified[0])
        assertEquals(Short.MIN_VALUE, amplified[1])

        val padded = DebugAudioPcmCodec.padWithSilence(raw, leadSilenceMs = 50L, trailSilenceMs = 100L)
        val leadBytes = 800 * 2
        val trailBytes = 1_600 * 2
        assertEquals(leadBytes + raw.size + trailBytes, padded.size)
        assertTrue(padded.copyOfRange(0, leadBytes).all { it == 0.toByte() })
        assertArrayEquals(raw, padded.copyOfRange(leadBytes, leadBytes + raw.size))
        assertTrue(padded.copyOfRange(leadBytes + raw.size, padded.size).all { it == 0.toByte() })
    }

    @Test
    fun `raw pcm truncates odd trailing byte and invalid wav is rejected`() {
        val odd = byteArrayOf(1, 2, 3, 4, 5)
        val normalized = DebugAudioPcmCodec.normalizeRawPcm16Le(odd)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), normalized)

        assertFalse(DebugAudioPcmCodec.isWavHeader(byteArrayOf(0, 1, 2)))
        assertThrows(IllegalArgumentException::class.java) {
            DebugAudioPcmCodec.parseWavToTargetPcm16Le("not a wav file".toByteArray())
        }
        val truncated = buildWav(16_000, 1, 16, 1, ByteArray(100)).copyOf(50)
        assertThrows(IllegalArgumentException::class.java) {
            DebugAudioPcmCodec.parseWavToTargetPcm16Le(truncated)
        }
    }

    private fun shortsToLeBytes(samples: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        return buf.array()
    }

    private fun leBytesToShorts(bytes: ByteArray): ShortArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { buf.short }
    }

    private fun buildWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        format: Int,
        data: ByteArray,
        extraChunkId: String? = null,
        extraChunkBytes: ByteArray? = null,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(Charsets.US_ASCII))
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(format.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            putInt(byteRate)
            putShort((channels * (bitsPerSample / 8)).toShort())
            putShort(bitsPerSample.toShort())
        }.array()
        writeChunk(body, "fmt ", fmt)
        if (extraChunkId != null && extraChunkBytes != null) {
            writeChunk(body, extraChunkId, extraChunkBytes)
        }
        writeChunk(body, "data", data)
        val payload = body.toByteArray()
        val riff = ByteArrayOutputStream()
        riff.write("RIFF".toByteArray(Charsets.US_ASCII))
        riff.write(intLe(payload.size))
        riff.write(payload)
        return riff.toByteArray()
    }

    private fun buildExtensibleWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        subFormat: Int,
        data: ByteArray,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(Charsets.US_ASCII))
        val fmt = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0xFFFE.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * (bitsPerSample / 8))
            putShort((channels * (bitsPerSample / 8)).toShort())
            putShort(bitsPerSample.toShort())
            putShort(22.toShort())
            putShort(bitsPerSample.toShort())
            putInt(0)
            putShort(subFormat.toShort())
            put(ByteArray(14))
        }.array()
        writeChunk(body, "fmt ", fmt)
        writeChunk(body, "data", data)
        val payload = body.toByteArray()
        val riff = ByteArrayOutputStream()
        riff.write("RIFF".toByteArray(Charsets.US_ASCII))
        riff.write(intLe(payload.size))
        riff.write(payload)
        return riff.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, id: String, content: ByteArray) {
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(intLe(content.size))
        out.write(content)
        if (content.size and 1 != 0) out.write(0)
    }

    private fun intLe(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
