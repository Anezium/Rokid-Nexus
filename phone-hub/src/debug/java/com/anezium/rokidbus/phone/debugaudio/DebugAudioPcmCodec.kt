package com.anezium.rokidbus.phone.debugaudio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Converts WAV and raw PCM inputs into the Rokid Nexus bus microphone format:
 * 16 kHz, mono, signed 16-bit little-endian PCM.
 */
internal object DebugAudioPcmCodec {
    const val TARGET_SAMPLE_RATE = 16_000
    const val TARGET_CHANNELS = 1
    const val BYTES_PER_SAMPLE = 2
    const val DEFAULT_FRAME_MS = 100
    const val MIN_FRAME_MS = 20
    const val MAX_FRAME_MS = 250
    const val MAX_INPUT_FILE_BYTES = 16L * 1024L * 1024L
    const val MAX_OUTPUT_PCM_BYTES = 16 * 1024 * 1024
    const val MAX_SILENCE_MS = 30_000L
    const val MIN_GAIN = 0.05f
    const val MAX_GAIN = 8.0f
    const val MIN_SAMPLE_RATE = 4_000
    const val MAX_SAMPLE_RATE = 192_000
    const val MAX_CHANNELS = 8

    private const val WAV_FORMAT_PCM = 1
    private const val WAV_FORMAT_IEEE_FLOAT = 3
    private const val WAV_FORMAT_EXTENSIBLE = 0xFFFE

    // KSDATAFORMAT_SUBTYPE_BASE tail (bytes 2..15 of standard WAV SubFormat GUID).
    internal val WAV_EXTENSIBLE_GUID_TAIL = byteArrayOf(
        0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    fun frameByteCount(frameMs: Int): Int {
        require(frameMs in MIN_FRAME_MS..MAX_FRAME_MS) {
            "frameMs must be in $MIN_FRAME_MS..$MAX_FRAME_MS"
        }
        return (TARGET_SAMPLE_RATE * frameMs / 1000) * BYTES_PER_SAMPLE
    }

    fun isWavHeader(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()

    fun parseWavToTargetPcm16Le(bytes: ByteArray, gain: Float = 1.0f): ByteArray {
        validateGain(gain)
        require(isWavHeader(bytes)) { "Not a RIFF/WAVE file" }

        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataLength = -1

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = ascii4(bytes, pos)
            val chunkSize = readU32Le(bytes, pos + 4)
            val chunkStart = pos + 8
            val chunkEnd = chunkStart.toLong() + chunkSize
            require(chunkSize >= 0L && chunkEnd <= bytes.size.toLong()) {
                "Truncated WAV chunk '$id'"
            }
            when (id) {
                "fmt " -> {
                    require(chunkSize >= 16L) { "WAV fmt chunk too short ($chunkSize bytes)" }
                    val rawFormat = readU16Le(bytes, chunkStart)
                    channels = readU16Le(bytes, chunkStart + 2)
                    sampleRate = readU32Le(bytes, chunkStart + 4).toInt()
                    bitsPerSample = readU16Le(bytes, chunkStart + 14)
                    audioFormat = if (rawFormat == WAV_FORMAT_EXTENSIBLE) {
                        require(chunkSize >= 40L) { "WAV extensible fmt chunk too short" }
                        require(matchesExtensibleGuidTail(bytes, chunkStart + 26)) {
                            "Unsupported WAV extensible SubFormat GUID"
                        }
                        readU16Le(bytes, chunkStart + 24)
                    } else {
                        rawFormat
                    }
                }
                "data" -> {
                    if (dataOffset < 0) {
                        dataOffset = chunkStart
                        dataLength = chunkSize.toInt()
                    }
                }
            }
            val paddedEnd = chunkEnd + (chunkSize and 1L)
            if (paddedEnd > bytes.size.toLong()) break
            pos = paddedEnd.toInt()
            if (audioFormat != -1 && dataOffset >= 0) break
        }

        require(audioFormat != -1) { "WAV missing fmt chunk" }
        require(dataOffset >= 0) { "WAV missing data chunk" }
        require(channels in 1..MAX_CHANNELS) { "Unsupported WAV channel count: $channels" }
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            "Unsupported WAV sample rate: $sampleRate"
        }

        if (audioFormat == WAV_FORMAT_PCM &&
            bitsPerSample == 16 &&
            channels == TARGET_CHANNELS &&
            sampleRate == TARGET_SAMPLE_RATE &&
            gain == 1.0f
        ) {
            val alignedLen = dataLength - (dataLength % BYTES_PER_SAMPLE)
            require(alignedLen <= MAX_OUTPUT_PCM_BYTES) { "Decoded PCM exceeds $MAX_OUTPUT_PCM_BYTES bytes" }
            return bytes.copyOfRange(dataOffset, dataOffset + alignedLen)
        }

        val sampleBytes = when (audioFormat) {
            WAV_FORMAT_PCM -> pcmSampleBytes(bitsPerSample)
            WAV_FORMAT_IEEE_FLOAT -> {
                require(bitsPerSample == 32) { "Unsupported IEEE float bit depth: $bitsPerSample" }
                4
            }
            else -> throw IllegalArgumentException("Unsupported WAV format code: $audioFormat")
        }
        val frameCount = dataLength / (sampleBytes * channels)
        validateOutputSize(frameCount, sampleRate)

        val mono = when (audioFormat) {
            WAV_FORMAT_PCM -> decodePcmToMonoNormalized(bytes, dataOffset, dataLength, channels, bitsPerSample)
            WAV_FORMAT_IEEE_FLOAT -> decodeFloat32ToMonoNormalized(bytes, dataOffset, dataLength, channels)
            else -> throw IllegalArgumentException("Unsupported WAV format code: $audioFormat")
        }
        return resampleMonoToPcm16Le(mono, sampleRate, gain)
    }

    fun normalizeRawPcm16Le(
        bytes: ByteArray,
        sampleRate: Int = TARGET_SAMPLE_RATE,
        channels: Int = TARGET_CHANNELS,
        gain: Float = 1.0f,
    ): ByteArray {
        validateGain(gain)
        require(channels in 1..MAX_CHANNELS) { "Unsupported channel count: $channels" }
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) { "Unsupported sample rate: $sampleRate" }
        val frameBytes = channels * BYTES_PER_SAMPLE
        val alignedLen = bytes.size - (bytes.size % frameBytes)
        if (alignedLen <= 0) return ByteArray(0)
        if (sampleRate == TARGET_SAMPLE_RATE && channels == TARGET_CHANNELS && gain == 1.0f) {
            require(alignedLen <= MAX_OUTPUT_PCM_BYTES) { "PCM exceeds $MAX_OUTPUT_PCM_BYTES bytes" }
            return if (alignedLen == bytes.size) bytes.copyOf() else bytes.copyOf(alignedLen)
        }
        validateOutputSize(alignedLen / frameBytes, sampleRate)
        val mono = decodePcmToMonoNormalized(bytes, 0, alignedLen, channels, 16)
        return resampleMonoToPcm16Le(mono, sampleRate, gain)
    }

    fun normalizeRawFloat32Le(
        bytes: ByteArray,
        sampleRate: Int,
        channels: Int,
        gain: Float = 1.0f,
    ): ByteArray {
        validateGain(gain)
        require(channels in 1..MAX_CHANNELS) { "Unsupported channel count: $channels" }
        require(sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) { "Unsupported sample rate: $sampleRate" }
        val frameBytes = channels * 4
        val alignedLen = bytes.size - (bytes.size % frameBytes)
        if (alignedLen <= 0) return ByteArray(0)
        validateOutputSize(alignedLen / frameBytes, sampleRate)
        val mono = decodeFloat32ToMonoNormalized(bytes, 0, alignedLen, channels)
        return resampleMonoToPcm16Le(mono, sampleRate, gain)
    }

    fun padWithSilence(pcm: ByteArray, leadSilenceMs: Long, trailSilenceMs: Long): ByteArray {
        require(leadSilenceMs in 0L..MAX_SILENCE_MS) { "leadSilenceMs must be in 0..$MAX_SILENCE_MS" }
        require(trailSilenceMs in 0L..MAX_SILENCE_MS) { "trailSilenceMs must be in 0..$MAX_SILENCE_MS" }
        val alignedPcmLen = pcm.size - (pcm.size % BYTES_PER_SAMPLE)
        val leadBytes = ((leadSilenceMs * TARGET_SAMPLE_RATE) / 1000L).toInt() * BYTES_PER_SAMPLE
        val trailBytes = ((trailSilenceMs * TARGET_SAMPLE_RATE) / 1000L).toInt() * BYTES_PER_SAMPLE
        val total = leadBytes.toLong() + alignedPcmLen.toLong() + trailBytes.toLong()
        require(total <= MAX_OUTPUT_PCM_BYTES.toLong()) { "Padded PCM exceeds $MAX_OUTPUT_PCM_BYTES bytes" }
        if (leadBytes == 0 && trailBytes == 0 && alignedPcmLen == pcm.size) return pcm
        val out = ByteArray(total.toInt())
        if (alignedPcmLen > 0) {
            System.arraycopy(pcm, 0, out, leadBytes, alignedPcmLen)
        }
        return out
    }

    fun durationMs(pcmBytes: Int): Long =
        ((pcmBytes / BYTES_PER_SAMPLE).toLong() * 1000L) / TARGET_SAMPLE_RATE.toLong()

    private fun validateGain(gain: Float) {
        require(gain.isFinite() && gain in MIN_GAIN..MAX_GAIN) {
            "gain must be in $MIN_GAIN..$MAX_GAIN"
        }
    }

    private fun pcmSampleBytes(bitsPerSample: Int): Int = when (bitsPerSample) {
        8 -> 1
        16 -> 2
        24 -> 3
        32 -> 4
        else -> throw IllegalArgumentException("Unsupported PCM bit depth: $bitsPerSample")
    }

    private fun projectedTargetSamples(sourceFrames: Int, sourceSampleRate: Int): Long =
        if (sourceSampleRate == TARGET_SAMPLE_RATE) {
            sourceFrames.toLong()
        } else {
            ((sourceFrames.toLong() * TARGET_SAMPLE_RATE.toLong()) + (sourceSampleRate / 2L)) / sourceSampleRate.toLong()
        }

    private fun validateOutputSize(sourceFrames: Int, sourceSampleRate: Int) {
        val targetBytesLong = projectedTargetSamples(sourceFrames, sourceSampleRate) * BYTES_PER_SAMPLE.toLong()
        require(targetBytesLong in 0L..MAX_OUTPUT_PCM_BYTES.toLong()) {
            "Resampled PCM ($targetBytesLong bytes) exceeds limit $MAX_OUTPUT_PCM_BYTES"
        }
    }

    private fun matchesExtensibleGuidTail(bytes: ByteArray, offset: Int): Boolean {
        if (offset + WAV_EXTENSIBLE_GUID_TAIL.size > bytes.size) return false
        for (i in WAV_EXTENSIBLE_GUID_TAIL.indices) {
            if (bytes[offset + i] != WAV_EXTENSIBLE_GUID_TAIL[i]) return false
        }
        return true
    }

    private fun decodePcmToMonoNormalized(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        channels: Int,
        bitsPerSample: Int,
    ): FloatArray {
        val sampleBytes = pcmSampleBytes(bitsPerSample)
        val frameBytes = sampleBytes * channels
        val frameCount = length / frameBytes
        val mono = FloatArray(frameCount)
        var cursor = offset
        for (frame in 0 until frameCount) {
            var sum = 0.0
            for (ch in 0 until channels) {
                val value = when (bitsPerSample) {
                    8 -> ((bytes[cursor].toInt() and 0xFF) - 128) / 128.0
                    16 -> {
                        val lo = bytes[cursor].toInt() and 0xFF
                        val hi = bytes[cursor + 1].toInt()
                        ((hi shl 8) or lo) / 32768.0
                    }
                    24 -> {
                        val b0 = bytes[cursor].toInt() and 0xFF
                        val b1 = bytes[cursor + 1].toInt() and 0xFF
                        val b2 = bytes[cursor + 2].toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608.0
                    }
                    32 -> {
                        val b0 = bytes[cursor].toInt() and 0xFF
                        val b1 = bytes[cursor + 1].toInt() and 0xFF
                        val b2 = bytes[cursor + 2].toInt() and 0xFF
                        val b3 = bytes[cursor + 3].toInt()
                        ((b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0) / 2147483648.0
                    }
                    else -> 0.0
                }
                sum += value
                cursor += sampleBytes
            }
            mono[frame] = (sum / channels.toDouble()).toFloat()
        }
        return mono
    }

    private fun decodeFloat32ToMonoNormalized(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        channels: Int,
    ): FloatArray {
        val frameBytes = 4 * channels
        val frameCount = length / frameBytes
        val mono = FloatArray(frameCount)
        val buffer = ByteBuffer.wrap(bytes, offset, frameCount * frameBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frameCount) {
            var sum = 0.0
            for (ch in 0 until channels) {
                val sample = buffer.float
                sum += if (sample.isFinite()) sample.toDouble().coerceIn(-1.0, 1.0) else 0.0
            }
            mono[frame] = (sum / channels.toDouble()).toFloat()
        }
        return mono
    }

    private fun resampleMonoToPcm16Le(
        mono: FloatArray,
        sourceSampleRate: Int,
        gain: Float,
    ): ByteArray {
        if (mono.isEmpty()) return ByteArray(0)
        validateOutputSize(mono.size, sourceSampleRate)
        val targetSamples = projectedTargetSamples(mono.size, sourceSampleRate).toInt()
        val out = ByteArray(targetSamples * BYTES_PER_SAMPLE)
        val gainDouble = gain.toDouble()
        val ratio = sourceSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        val lastIndex = mono.lastIndex

        for (i in 0 until targetSamples) {
            val sample = if (sourceSampleRate == TARGET_SAMPLE_RATE) {
                mono[i].toDouble()
            } else {
                val srcPos = i * ratio
                val idx0 = srcPos.toInt().coerceIn(0, lastIndex)
                val idx1 = (idx0 + 1).coerceAtMost(lastIndex)
                val frac = (srcPos - idx0).coerceIn(0.0, 1.0)
                mono[idx0].toDouble() * (1.0 - frac) + mono[idx1].toDouble() * frac
            }
            val scaled = (sample * gainDouble * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val outOffset = i * BYTES_PER_SAMPLE
            out[outOffset] = (scaled and 0xFF).toByte()
            out[outOffset + 1] = ((scaled ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun ascii4(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.US_ASCII)

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
}
