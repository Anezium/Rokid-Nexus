package com.anezium.rokidbus.plugin.assistant

import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object LiveAudioDebugTap {
    internal val recorder = LiveAudioDebugRecorder()

    fun onInput(pcm16k: ByteArray) = recorder.onInput(pcm16k)

    fun onOutput(pcm24k: ByteArray, offset: Int, count: Int) = recorder.onOutput(pcm24k, offset, count)
}

/**
 * Debug-only, opt-in timeline mixer that captures both Live mic input (16 kHz resampled to 24 kHz)
 * and verified playback output (24 kHz) into a single app-private WAV for QA video captures.
 * Inactive unless explicitly started via [LiveAudioDebugReceiver] and auto-capped at [MAX_SECONDS].
 */
internal class LiveAudioDebugRecorder(
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()
    @Volatile private var active = false
    private var resampler = LivePcmResampler()
    private var buffer = ShortArray(0)
    private var outputFile: File? = null
    private var startedAtMs = 0L
    private var maxDurationMs = 0L
    private var inputCursor = -1
    private var outputCursor = -1
    private var writtenSamples = 0
    private var inputBytes = 0L
    private var outputBytes = 0L
    private var lastCompleted: JSONObject? = null

    fun start(directory: File, fileName: String? = null, maxSeconds: Int = DEFAULT_SECONDS): JSONObject {
        val seconds = maxSeconds.coerceIn(MIN_SECONDS, MAX_SECONDS)
        val safeName = sanitizeName(fileName)
        val target = resolveContainedFile(directory, safeName)
        synchronized(lock) {
            if (active) finishLocked()
            resampler = LivePcmResampler()
            buffer = ShortArray(seconds * SAMPLE_RATE)
            outputFile = target
            startedAtMs = now()
            maxDurationMs = seconds * 1_000L
            inputCursor = -1
            outputCursor = -1
            writtenSamples = 0
            inputBytes = 0L
            outputBytes = 0L
            lastCompleted = null
            active = true
            return statusLocked()
        }
    }

    fun onInput(pcm16k: ByteArray) {
        if (!active || pcm16k.size < 2 || pcm16k.size % 2 != 0) return
        synchronized(lock) {
            if (!active) return
            val elapsedMs = (now() - startedAtMs).coerceAtLeast(0L)
            if (elapsedMs >= maxDurationMs) {
                finishLocked()
                return
            }
            val converted = resampler.convert(pcm16k)
            if (converted.size < 2) return
            val target = (elapsedMs * SAMPLES_PER_MS).toInt()
            if (inputCursor < 0 || target - inputCursor > INPUT_GAP_SNAP_SAMPLES || inputCursor - target > MAX_LEAD_SAMPLES) {
                inputCursor = target
            }
            inputCursor = mixLocked(converted, 0, converted.size, inputCursor)
            inputBytes += pcm16k.size
        }
    }

    fun onOutput(pcm24k: ByteArray, offset: Int, count: Int) {
        if (!active || count < 2 || count % 2 != 0 || offset < 0 || offset + count > pcm24k.size) return
        synchronized(lock) {
            if (!active) return
            val elapsedMs = (now() - startedAtMs).coerceAtLeast(0L)
            if (elapsedMs >= maxDurationMs) {
                finishLocked()
                return
            }
            val target = (elapsedMs * SAMPLES_PER_MS).toInt()
            if (outputCursor < 0 || target - outputCursor > OUTPUT_GAP_SNAP_SAMPLES || outputCursor - target > MAX_LEAD_SAMPLES) {
                outputCursor = target
            }
            outputCursor = mixLocked(pcm24k, offset, count, outputCursor)
            outputBytes += count
        }
    }

    fun stop(): JSONObject = synchronized(lock) {
        if (active) finishLocked() else (lastCompleted ?: statusLocked())
    }

    fun status(): JSONObject = synchronized(lock) {
        if (active && (now() - startedAtMs) >= maxDurationMs) finishLocked()
        statusLocked()
    }

    fun clear(directory: File): JSONObject = synchronized(lock) {
        if (active) {
            active = false
            buffer = ShortArray(0)
            outputFile = null
        }
        lastCompleted = null
        var deleted = 0
        directory.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".wav") || file.name.endsWith(".tmp")) && file.delete()) {
                deleted++
            }
        }
        JSONObject().put("deleted", deleted)
    }

    private fun mixLocked(pcm24k: ByteArray, offset: Int, count: Int, startIndex: Int): Int {
        var pos = startIndex
        val limit = buffer.size
        var index = offset
        val end = offset + count
        while (index + 1 < end && pos < limit) {
            val sample = (pcm24k[index].toInt() and 0xFF) or (pcm24k[index + 1].toInt() shl 8)
            val mixed = (buffer[pos].toInt() + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer[pos] = mixed.toShort()
            pos++
            index += 2
        }
        if (pos > writtenSamples) writtenSamples = pos
        return pos
    }

    private fun finishLocked(): JSONObject {
        active = false
        val target = outputFile
        val elapsedMs = (now() - startedAtMs).coerceIn(0L, maxDurationMs)
        val totalSamples = maxOf(writtenSamples, (elapsedMs * SAMPLES_PER_MS).toInt()).coerceAtMost(buffer.size)
        val samples = buffer
        buffer = ShortArray(0)
        outputFile = null
        val savedPath = if (target != null) {
            writeWavAtomically(target, samples, totalSamples)
            target.absolutePath
        } else null
        val summary = JSONObject()
            .put("recording", false)
            .put("file", target?.name ?: JSONObject.NULL)
            .put("path", savedPath ?: JSONObject.NULL)
            .put("sampleRate", SAMPLE_RATE)
            .put("durationMs", totalSamples / SAMPLES_PER_MS)
            .put("inputBytes", inputBytes)
            .put("outputBytes", outputBytes)
        lastCompleted = summary
        return summary
    }

    private fun statusLocked(): JSONObject {
        val elapsedMs = if (active) (now() - startedAtMs).coerceAtLeast(0L) else 0L
        return JSONObject()
            .put("recording", active)
            .put("file", outputFile?.name ?: lastCompleted?.opt("file") ?: JSONObject.NULL)
            .put("path", outputFile?.absolutePath ?: lastCompleted?.opt("path") ?: JSONObject.NULL)
            .put("elapsedMs", elapsedMs)
            .put("maxDurationMs", maxDurationMs)
            .put("inputBytes", inputBytes)
            .put("outputBytes", outputBytes)
    }

    private fun writeWavAtomically(target: File, samples: ShortArray, count: Int) {
        val parent = target.parentFile ?: error("Missing output directory")
        if (!parent.exists()) parent.mkdirs()
        val temp = File(parent, "${target.name}.tmp")
        val dataBytes = count * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2) // byte rate
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
        BufferedOutputStream(FileOutputStream(temp)).use { out ->
            out.write(header)
            val chunk = ByteArray(8192)
            var i = 0
            while (i < count) {
                var pos = 0
                while (i < count && pos + 1 < chunk.size) {
                    val v = samples[i++].toInt()
                    chunk[pos++] = (v and 0xFF).toByte()
                    chunk[pos++] = ((v shr 8) and 0xFF).toByte()
                }
                out.write(chunk, 0, pos)
            }
            out.flush()
        }
        if (target.exists() && !target.delete()) {
            temp.delete()
            error("Unable to replace existing debug WAV")
        }
        if (!temp.renameTo(target)) {
            temp.delete()
            error("Unable to finalize debug WAV")
        }
    }

    companion object {
        const val SAMPLE_RATE = 24_000
        const val SAMPLES_PER_MS = 24
        const val MIN_SECONDS = 5
        const val DEFAULT_SECONDS = 90
        const val MAX_SECONDS = 180
        private const val INPUT_GAP_SNAP_SAMPLES = 3_600 // 150 ms
        private const val OUTPUT_GAP_SNAP_SAMPLES = 4_800 // 200 ms
        private const val MAX_LEAD_SAMPLES = 12_000 // 500 ms
        private val SAFE_NAME = Regex("[A-Za-z0-9._-]{1,60}")

        internal fun sanitizeName(raw: String?): String {
            val base = raw?.trim().orEmpty().ifEmpty { "live-debug.wav" }
            require(SAFE_NAME.matches(base) && !base.contains("..")) { "Invalid debug audio file name" }
            return if (base.endsWith(".wav", ignoreCase = true)) base else "$base.wav"
        }

        internal fun resolveContainedFile(directory: File, fileName: String): File {
            if (!directory.exists()) directory.mkdirs()
            val root = directory.canonicalFile
            val candidate = File(root, fileName).canonicalFile
            require(candidate.parentFile == root) { "Output path escapes debug audio directory" }
            return candidate
        }
    }
}
