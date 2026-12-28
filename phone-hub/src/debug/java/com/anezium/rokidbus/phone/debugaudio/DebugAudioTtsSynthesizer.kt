package com.anezium.rokidbus.phone.debugaudio

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Synthesizes spoken text silently to a temporary WAV file via Android [TextToSpeech] and
 * converts it to 16 kHz mono PCM16LE for debug live audio injection.
 */
internal object DebugAudioTtsSynthesizer {
    const val MAX_TTS_CHARS = 2_000
    const val MIN_SPEECH_RATE = 0.5f
    const val MAX_SPEECH_RATE = 2.0f
    private const val INIT_TIMEOUT_MS = 10_000L
    private const val SYNTH_TIMEOUT_MS = 20_000L

    fun synthesizeToPcm16Le(
        context: Context,
        text: String,
        languageTag: String?,
        speechRate: Float,
        pitch: Float,
        gain: Float,
        isCancelled: () -> Boolean,
    ): ByteArray {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "TTS text is blank" }
        require(trimmed.length <= MAX_TTS_CHARS) { "TTS text exceeds $MAX_TTS_CHARS chars" }
        require(speechRate.isFinite() && speechRate in MIN_SPEECH_RATE..MAX_SPEECH_RATE) {
            "rate must be in $MIN_SPEECH_RATE..$MAX_SPEECH_RATE"
        }
        require(pitch.isFinite() && pitch in MIN_SPEECH_RATE..MAX_SPEECH_RATE) {
            "pitch must be in $MIN_SPEECH_RATE..$MAX_SPEECH_RATE"
        }

        val appContext = context.applicationContext
        val dir = File(appContext.cacheDir, "debug-audio").apply { mkdirs() }
        val tempFile = File(dir, "tts-${UUID.randomUUID()}.wav")
        val initLatch = CountDownLatch(1)
        val initStatus = AtomicInteger(TextToSpeech.ERROR)
        val initError = AtomicReference<Throwable?>(null)
        val ttsRef = AtomicReference<TextToSpeech?>(null)
        val closed = AtomicBoolean(false)

        try {
            val createTts = Runnable {
                if (closed.get() || isCancelled()) {
                    initLatch.countDown()
                    return@Runnable
                }
                try {
                    val created = TextToSpeech(appContext) { status ->
                        initStatus.set(status)
                        initLatch.countDown()
                    }
                    if (!closed.get() && ttsRef.compareAndSet(null, created)) {
                        if (closed.get()) {
                            runCatching { created.stop() }
                            runCatching { created.shutdown() }
                        }
                    } else {
                        runCatching { created.stop() }
                        runCatching { created.shutdown() }
                    }
                } catch (t: Throwable) {
                    initError.compareAndSet(null, t)
                    initLatch.countDown()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                createTts.run()
            } else {
                check(Handler(Looper.getMainLooper()).post(createTts)) {
                    "Failed to post TextToSpeech initialization to main looper"
                }
            }

            awaitWithCancellation(initLatch, INIT_TIMEOUT_MS, isCancelled, "TTS init")
            initError.get()?.let { throw it }
            val tts = ttsRef.get()
            check(tts != null && initStatus.get() == TextToSpeech.SUCCESS) {
                "Android TextToSpeech engine failed to initialize (status=${initStatus.get()})"
            }

            val locale = languageTag?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { Locale.forLanguageTag(it) }
                ?: Locale.getDefault()
            val langResult = tts.setLanguage(locale)
            check(langResult >= TextToSpeech.LANG_AVAILABLE) {
                "TTS language unavailable: ${locale.toLanguageTag()} (code=$langResult)"
            }
            tts.setSpeechRate(speechRate)
            tts.setPitch(pitch)

            val utteranceId = "debug-audio-${UUID.randomUUID()}"
            val synthLatch = CountDownLatch(1)
            val synthError = AtomicReference<String?>(null)
            val listenerStatus = tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit

                override fun onDone(id: String?) {
                    if (id == utteranceId) synthLatch.countDown()
                }

                override fun onStop(id: String?, interrupted: Boolean) {
                    if (id == utteranceId) {
                        synthError.compareAndSet(null, "TTS synthesis stopped (interrupted=$interrupted)")
                        synthLatch.countDown()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId) {
                        synthError.compareAndSet(null, "TTS synthesis failed")
                        synthLatch.countDown()
                    }
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId) {
                        synthError.compareAndSet(null, "TTS synthesis failed (code=$errorCode)")
                        synthLatch.countDown()
                    }
                }
            })
            check(listenerStatus == TextToSpeech.SUCCESS) {
                "TTS failed to register utterance listener (code=$listenerStatus)"
            }

            val queued = tts.synthesizeToFile(trimmed, Bundle(), tempFile, utteranceId)
            check(queued == TextToSpeech.SUCCESS) {
                "TTS synthesizeToFile rejected request (code=$queued)"
            }

            awaitWithCancellation(synthLatch, SYNTH_TIMEOUT_MS, isCancelled, "TTS synthesis")
            synthError.get()?.let { error(it) }
            check(tempFile.isFile && tempFile.length() > 0L) {
                "TTS synthesis produced an empty file"
            }
            check(tempFile.length() <= DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES) {
                "Synthesized TTS file exceeds ${DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES} bytes"
            }
            return DebugAudioPcmCodec.parseWavToTargetPcm16Le(tempFile.readBytes(), gain = gain)
        } finally {
            closed.set(true)
            ttsRef.getAndSet(null)?.let { instance ->
                runCatching { instance.stop() }
                runCatching { instance.shutdown() }
            }
            runCatching { tempFile.delete() }
        }
    }

    private fun awaitWithCancellation(
        latch: CountDownLatch,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
        phase: String,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            check(!isCancelled()) { "$phase cancelled" }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) error("$phase timed out after ${timeoutMs}ms")
            if (latch.await(remainingMs.coerceAtMost(100L), TimeUnit.MILLISECONDS)) return
        }
    }
}
