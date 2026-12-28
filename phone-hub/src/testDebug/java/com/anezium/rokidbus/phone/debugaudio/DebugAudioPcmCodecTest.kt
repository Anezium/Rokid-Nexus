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
            stereo[i * 2] = 16_000.toShort()
            stereo[i * 2 + 1] = 8_000.toShort()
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
    fun `data chunk before fmt chunk parses accurately`() {
        val pcm = shortsToLeBytes(shortArrayOf(4_000, (-4_000).toShort(), 8_000, (-8_000).toShort()))
        val body = ByteArrayOutputStream().apply {
            write("WAVE".toByteArray(Charsets.US_ASCII))
            writeChunk(this, "data", pcm)
            writeChunk(this, "fmt ", fmtChunk(16_000, 1, 16, 1))
        }.toByteArray()
        val wav = wrapRiff(body)
        assertArrayEquals(pcm, DebugAudioPcmCodec.parseWavToTargetPcm16Le(wav))
    }

    @Test
    fun `ieee float32 with NaN Inf and extensible wav with signed negative 24 and 32 bit decode accurately`() {
        val floats = floatArrayOf(0.5f, -0.5f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
        val floatBuf = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        floats.forEach { floatBuf.putFloat(it) }
        val floatWav = buildWav(sampleRate = 16_000, channels = 1, bitsPerSample = 32, format = 3, data = floatBuf.array())
        val outFloat = leBytesToShorts(DebugAudioPcmCodec.parseWavToTargetPcm16Le(floatWav))
        assertEquals(5, outFloat.size)
        assertTrue(abs(outFloat[0] - 16_384) <= 2)
        assertTrue(abs(outFloat[1] + 16_384) <= 2)
        assertEquals(0.toShort(), outFloat[2])
        assertEquals(0.toShort(), outFloat[3])
        assertEquals(0.toShort(), outFloat[4])

        // 24-bit signed: +0.5 and -0.5 (tests sign extension of negative top byte)
        val pcm24 = ByteArray(2 * 3)
        val pos24 = 4_194_304
        val neg24 = -4_194_304
        pcm24[0] = (pos24 and 0xFF).toByte()
        pcm24[1] = ((pos24 ushr 8) and 0xFF).toByte()
        pcm24[2] = ((pos24 ushr 16) and 0xFF).toByte()
        pcm24[3] = (neg24 and 0xFF).toByte()
        pcm24[4] = ((neg24 ushr 8) and 0xFF).toByte()
        pcm24[5] = ((neg24 ushr 16) and 0xFF).toByte()
        val extensibleWav = buildExtensibleWav(sampleRate = 16_000, channels = 1, bitsPerSample = 24, subFormat = 1, data = pcm24)
        val outExt = leBytesToShorts(DebugAudioPcmCodec.parseWavToTargetPcm16Le(extensibleWav))
        assertTrue(abs(outExt[0] - 16_384) <= 2)
        assertTrue(abs(outExt[1] + 16_384) <= 2)

        // 32-bit signed negative
        val pcm32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1_073_741_824)
            .putInt(-1_073_741_824)
            .array()
        val wav32 = buildWav(16_000, 1, 32, 1, pcm32)
        val out32 = leBytesToShorts(DebugAudioPcmCodec.parseWavToTargetPcm16Le(wav32))
        assertTrue(abs(out32[0] - 16_384) <= 2)
        assertTrue(abs(out32[1] + 16_384) <= 2)

        // Extensible WAV with bogus SubFormat GUID tail must fail closed
        val badGuidWav = buildExtensibleWav(
            sampleRate = 16_000,
            channels = 1,
            bitsPerSample = 24,
            subFormat = 1,
            data = pcm24,
            guidTail = ByteArray(14),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DebugAudioPcmCodec.parseWavToTargetPcm16Le(badGuidWav)
        }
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

    private fun fmtChunk(sampleRate: Int, channels: Int, bitsPerSample: Int, format: Int): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(format.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * (bitsPerSample / 8))
            putShort((channels * (bitsPerSample / 8)).toShort())
            putShort(bitsPerSample.toShort())
        }.array()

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
        writeChunk(body, "fmt ", fmtChunk(sampleRate, channels, bitsPerSample, format))
        if (extraChunkId != null && extraChunkBytes != null) {
            writeChunk(body, extraChunkId, extraChunkBytes)
        }
        writeChunk(body, "data", data)
        return wrapRiff(body.toByteArray())
    }

    private fun buildExtensibleWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        subFormat: Int,
        data: ByteArray,
        guidTail: ByteArray = DebugAudioPcmCodec.WAV_EXTENSIBLE_GUID_TAIL,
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
            put(guidTail)
        }.array()
        writeChunk(body, "fmt ", fmt)
        writeChunk(body, "data", data)
        return wrapRiff(body.toByteArray())
    }

    private fun wrapRiff(payload: ByteArray): ByteArray {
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
