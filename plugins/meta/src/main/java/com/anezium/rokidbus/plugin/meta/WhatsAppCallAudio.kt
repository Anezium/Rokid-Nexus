package com.anezium.rokidbus.plugin.meta

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.anezium.rokidbus.plugin.meta.nativebridge.whatsapp.Call
import java.util.concurrent.atomic.AtomicBoolean

internal class WhatsAppCallAudio private constructor(
    private val call: Call,
    private val input: AudioRecord,
    private val output: AudioTrack,
    private val onFailure: () -> Unit,
) : AutoCloseable {
    private val live = AtomicBoolean(true)
    private val captureThread = Thread({ runAudio(::capture) }, "whatsapp-call-mic")
    private val playbackThread = Thread({ runAudio(::playback) }, "whatsapp-call-speaker")

    private fun capture() {
        val frame = ByteArray(FRAME_BYTES)
        var filled = 0
        while (live.get()) {
            val read = input.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
            check(read >= 0)
            filled += read
            if (filled == frame.size) {
                if (live.get()) call.pushAudio(frame)
                filled = 0
            }
        }
    }

    private fun playback() {
        while (live.get() && call.state() == "active") {
            val pcm = call.pullAudio() ?: continue
            var written = 0
            while (live.get() && written < pcm.size) {
                val count = output.write(pcm, written, pcm.size - written, AudioTrack.WRITE_BLOCKING)
                check(count >= 0)
                written += count
            }
        }
    }

    private fun runAudio(work: () -> Unit) {
        try {
            work()
        } catch (_: Exception) {
            if (live.get()) onFailure()
        }
    }

    override fun close() {
        if (!live.getAndSet(false)) return
        runCatching { input.stop() }
        runCatching { output.pause() }
        // Release only after blocking reads/writes have left the Android devices.
        Thread({
            captureThread.join()
            playbackThread.join()
            input.release()
            output.release()
        }, "whatsapp-call-audio-close").start()
    }

    companion object {
        private const val RATE = 16_000
        private const val FRAME_BYTES = 1920
        private const val PCM = AudioFormat.ENCODING_PCM_16BIT
        val attributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        @SuppressLint("MissingPermission") // The activity checks RECORD_AUDIO before an explicit dial.
        fun open(call: Call, onFailure: () -> Unit): WhatsAppCallAudio {
            val inputBytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, PCM)
            val outputBytes = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, PCM)
            check(inputBytes > 0 && outputBytes > 0)
            val input = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                PCM, maxOf(inputBytes, FRAME_BYTES * 2),
            )
            var output: AudioTrack? = null
            try {
                check(input.state == AudioRecord.STATE_INITIALIZED)
                val speaker = AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(PCM).setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(outputBytes, FRAME_BYTES * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                output = speaker
                check(speaker.state == AudioTrack.STATE_INITIALIZED)
                input.startRecording()
                check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                speaker.play()
                return WhatsAppCallAudio(call, input, speaker, onFailure).also {
                    it.captureThread.start()
                    it.playbackThread.start()
                }
            } catch (error: Exception) {
                input.release()
                output?.release()
                throw error
            }
        }
    }
}
