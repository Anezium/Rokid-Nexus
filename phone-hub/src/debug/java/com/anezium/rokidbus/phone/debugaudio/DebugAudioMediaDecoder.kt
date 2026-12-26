package com.anezium.rokidbus.phone.debugaudio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Decodes compressed audio files (MP3, M4A/AAC, OGG/Opus, FLAC, etc.) via Android's built-in
 * [MediaExtractor] and [MediaCodec] into 16 kHz mono PCM16LE.
 */
internal object DebugAudioMediaDecoder {
    private const val DECODE_TIMEOUT_MS = 20_000L
    private const val CODEC_POLL_US = 10_000L
    private const val MAX_RAW_DECODED_BYTES = 64L * 1024L * 1024L

    fun decodeToTargetPcm16Le(
        file: File,
        gain: Float,
        isCancelled: () -> Boolean,
    ): ByteArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = format
                    break
                }
            }
            require(trackIndex >= 0 && trackFormat != null) {
                "No audio track found in ${file.name}"
            }
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("Audio track missing MIME type")
            extractor.selectTrack(trackIndex)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                -1
            }
            var channels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                -1
            }
            var pcmEncoding = if (trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val rawOutput = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            val deadlineMs = SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                check(!isCancelled()) { "Debug audio decode cancelled" }
                check(SystemClock.elapsedRealtime() < deadlineMs) {
                    "Timed out decoding ${file.name}"
                }

                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(CODEC_POLL_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            val read = extractor.readSampleData(inputBuffer, 0)
                            if (read < 0) {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    read,
                                    extractor.sampleTime.coerceAtLeast(0L),
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_POLL_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        val newSampleRate = if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else {
                            sampleRate
                        }
                        val newChannels = if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else {
                            channels
                        }
                        val newEncoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            pcmEncoding
                        }
                        if (rawOutput.size() > 0 &&
                            (newSampleRate != sampleRate || newChannels != channels || newEncoding != pcmEncoding)
                        ) {
                            throw IllegalArgumentException(
                                "Mid-stream PCM format change not supported (${sampleRate}Hz/${channels}ch -> ${newSampleRate}Hz/${newChannels}ch)",
                            )
                        }
                        sampleRate = newSampleRate
                        channels = newChannels
                        pcmEncoding = newEncoding
                    }
                    outputIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            val projectedRaw = rawOutput.size().toLong() + bufferInfo.size.toLong()
                            require(projectedRaw <= MAX_RAW_DECODED_BYTES) {
                                "Decoded audio exceeds $MAX_RAW_DECODED_BYTES bytes"
                            }
                            outputBuffer.clear()
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            outputBuffer.position(bufferInfo.offset)
                            val chunk = ByteArray(bufferInfo.size)
                            outputBuffer.get(chunk)
                            rawOutput.write(chunk)
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            require(sampleRate > 0 && channels > 0) {
                "Decoded audio missing sample rate or channel count"
            }
            val rawBytes = rawOutput.toByteArray()
            return when (pcmEncoding) {
                AudioFormat.ENCODING_PCM_16BIT ->
                    DebugAudioPcmCodec.normalizeRawPcm16Le(rawBytes, sampleRate, channels, gain)
                AudioFormat.ENCODING_PCM_FLOAT ->
                    DebugAudioPcmCodec.normalizeRawFloat32Le(rawBytes, sampleRate, channels, gain)
                else -> throw IllegalArgumentException("Unsupported decoded PCM encoding: $pcmEncoding")
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
