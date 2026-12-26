package com.anezium.rokidbus.phone.debugaudio

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.anezium.rokidbus.phone.BuildConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Debug-build-only, DUMP-permission-protected bridge for injecting live microphone audio into
 * `phone-hub` from `adb` without physically speaking into the glasses.
 *
 * Feeds the unified `BusHubService.forwardAudioFrame` path, so it exercises both hub STT
 * (Assistant, Relay/Meta/LINE dictation, composer dictation) and raw `microphone` plugins
 * (including future continuous/live multimodal sessions).
 *
 * File inputs must reside inside `externalCacheDir/debug-audio` or `cacheDir/debug-audio`
 * (checked via canonical path containment).
 */
class DebugAudioBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG || intent.action != ACTION) return
        val (code, json) = handle(context, intent)
        if (isOrderedBroadcast) {
            setResult(code, json.toString(), null)
        }
    }

    internal fun handle(context: Context, intent: Intent): Pair<Int, JSONObject> {
        var resolvedMode = MODE_STATUS
        val result = runCatching {
            val explicitMode = intent.getStringExtra(EXTRA_MODE)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val text = intent.getStringExtra(EXTRA_TEXT)
            val path = intent.getStringExtra(EXTRA_PATH)
            val relativeFile = intent.getStringExtra(EXTRA_FILE)

            val mode = explicitMode.ifEmpty {
                when {
                    !text.isNullOrBlank() -> MODE_TTS
                    !path.isNullOrBlank() || !relativeFile.isNullOrBlank() -> MODE_FILE
                    else -> MODE_STATUS
                }
            }
            resolvedMode = mode

            when (mode) {
                MODE_STATUS -> okResponse(mode, DebugAudioRuntime.injector.status().toJson())
                MODE_STOP -> okResponse(mode, DebugAudioRuntime.injector.stop().toJson())
                MODE_VIRTUAL_MIC_ON -> okResponse(mode, DebugAudioRuntime.injector.setVirtualMic(true).toJson())
                MODE_VIRTUAL_MIC_OFF -> okResponse(mode, DebugAudioRuntime.injector.setVirtualMic(false).toJson())
                MODE_TTS -> handleTts(context, intent, text)
                MODE_FILE -> handleFile(context, intent, path, relativeFile)
                else -> throw IllegalArgumentException("Unknown mode '$mode'")
            }
        }

        return result.fold(
            onSuccess = { json ->
                Log.i(TAG, "DEBUG_AUDIO mode=$resolvedMode ok=true")
                Activity.RESULT_OK to json
            },
            onFailure = { err ->
                val msg = err.message ?: err.javaClass.simpleName
                Log.w(TAG, "DEBUG_AUDIO mode=$resolvedMode ok=false error=$msg")
                val json = JSONObject()
                    .put("ok", false)
                    .put("mode", resolvedMode)
                    .put("error", msg)
                Activity.RESULT_CANCELED to json
            },
        )
    }

    private fun handleTts(context: Context, intent: Intent, text: String?): JSONObject {
        val trimmed = text?.trim().orEmpty()
        require(trimmed.isNotEmpty()) { "Missing --es text for tts mode" }
        require(trimmed.length <= DebugAudioTtsSynthesizer.MAX_TTS_CHARS) {
            "text exceeds ${DebugAudioTtsSynthesizer.MAX_TTS_CHARS} chars"
        }
        val lang = intent.getStringExtra(EXTRA_LANG)?.trim()?.takeIf { it.isNotEmpty() }
        val rate = readFloatExtra(intent, EXTRA_RATE, 1.0f)
        val pitch = readFloatExtra(intent, EXTRA_PITCH, 1.0f)
        require(rate in DebugAudioTtsSynthesizer.MIN_SPEECH_RATE..DebugAudioTtsSynthesizer.MAX_SPEECH_RATE) {
            "rate must be in ${DebugAudioTtsSynthesizer.MIN_SPEECH_RATE}..${DebugAudioTtsSynthesizer.MAX_SPEECH_RATE}"
        }
        require(pitch in DebugAudioTtsSynthesizer.MIN_SPEECH_RATE..DebugAudioTtsSynthesizer.MAX_SPEECH_RATE) {
            "pitch must be in ${DebugAudioTtsSynthesizer.MIN_SPEECH_RATE}..${DebugAudioTtsSynthesizer.MAX_SPEECH_RATE}"
        }
        val options = parseOptions(intent)
        val jobId = DebugAudioRuntime.injectTts(
            context = context,
            text = trimmed,
            languageTag = lang,
            speechRate = rate,
            pitch = pitch,
            options = options,
        )
        val snapshot = DebugAudioRuntime.injector.status()
        return JSONObject()
            .put("ok", true)
            .put("mode", MODE_TTS)
            .put("jobId", jobId)
            .put("chars", trimmed.length)
            .put("lang", lang ?: Locale.getDefault().toLanguageTag())
            .put("hubAttached", snapshot.hubAttached)
            .put("activeLease", snapshot.activeLease ?: JSONObject.NULL)
    }

    private fun handleFile(
        context: Context,
        intent: Intent,
        path: String?,
        relativeFile: String?,
    ): JSONObject {
        val resolved = resolveAudioFile(context, path, relativeFile)
        require(resolved.isFile && resolved.canRead()) {
            "Audio file not found or unreadable: ${resolved.name}. " +
                "Push into ${defaultDropDir(context).absolutePath} and pass --es file <name>."
        }
        require(resolved.length() in 1L..DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES) {
            "Audio file size (${resolved.length()}) must be in 1..${DebugAudioPcmCodec.MAX_INPUT_FILE_BYTES} bytes"
        }
        val sampleRate = readIntExtra(intent, EXTRA_SAMPLE_RATE, DebugAudioPcmCodec.TARGET_SAMPLE_RATE)
        val channels = readIntExtra(intent, EXTRA_CHANNELS, DebugAudioPcmCodec.TARGET_CHANNELS)
        require(sampleRate in DebugAudioPcmCodec.MIN_SAMPLE_RATE..DebugAudioPcmCodec.MAX_SAMPLE_RATE) {
            "sample_rate must be in ${DebugAudioPcmCodec.MIN_SAMPLE_RATE}..${DebugAudioPcmCodec.MAX_SAMPLE_RATE}"
        }
        require(channels in 1..DebugAudioPcmCodec.MAX_CHANNELS) {
            "channels must be in 1..${DebugAudioPcmCodec.MAX_CHANNELS}"
        }
        val options = parseOptions(intent)
        val jobId = DebugAudioRuntime.injectFile(
            file = resolved,
            sampleRate = sampleRate,
            channels = channels,
            options = options,
        )
        val snapshot = DebugAudioRuntime.injector.status()
        return JSONObject()
            .put("ok", true)
            .put("mode", MODE_FILE)
            .put("jobId", jobId)
            .put("file", resolved.name)
            .put("bytes", resolved.length())
            .put("hubAttached", snapshot.hubAttached)
            .put("activeLease", snapshot.activeLease ?: JSONObject.NULL)
    }

    internal companion object {
        const val ACTION = "com.anezium.rokidbus.phone.DEBUG_AUDIO"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TEXT = "text"
        const val EXTRA_LANG = "lang"
        const val EXTRA_RATE = "rate"
        const val EXTRA_PITCH = "pitch"
        const val EXTRA_PATH = "path"
        const val EXTRA_FILE = "file"
        const val EXTRA_SAMPLE_RATE = "sample_rate"
        const val EXTRA_CHANNELS = "channels"
        const val EXTRA_GAIN = "gain"
        const val EXTRA_LEAD_SILENCE_MS = "lead_silence_ms"
        const val EXTRA_TRAIL_SILENCE_MS = "trail_silence_ms"
        const val EXTRA_FRAME_MS = "frame_ms"
        const val EXTRA_WAIT_FOR_LEASE = "wait_for_lease"
        const val EXTRA_WAIT_MS = "wait_ms"

        const val MODE_TTS = "tts"
        const val MODE_FILE = "file"
        const val MODE_STOP = "stop"
        const val MODE_STATUS = "status"
        const val MODE_VIRTUAL_MIC_ON = "virtual_mic_on"
        const val MODE_VIRTUAL_MIC_OFF = "virtual_mic_off"

        private const val TAG = "NexusDebugAudio"

        internal fun defaultDropDir(context: Context): File =
            File(context.externalCacheDir ?: context.cacheDir, "debug-audio")

        private fun allowedDropDirs(context: Context): List<File> =
            listOfNotNull(
                context.externalCacheDir?.let { File(it, "debug-audio").canonicalFile },
                File(context.cacheDir, "debug-audio").canonicalFile,
            ).distinctBy { it.path }

        private fun isContainedInAny(canonicalTarget: File, roots: List<File>): Boolean {
            val targetPath = canonicalTarget.path
            return roots.any { root ->
                val rootPath = root.path
                val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
                targetPath.startsWith(prefix)
            }
        }

        internal fun resolveAudioFile(context: Context, path: String?, relativeFile: String?): File {
            val roots = allowedDropDirs(context)
            val cleanRelative = relativeFile?.trim().orEmpty()
            val candidate = if (cleanRelative.isNotEmpty()) {
                require(
                    !cleanRelative.contains('/') &&
                        !cleanRelative.contains('\\') &&
                        cleanRelative != "." &&
                        cleanRelative != "..",
                ) { "Relative file name must not contain path separators" }
                roots.map { File(it, cleanRelative) }.firstOrNull { it.exists() }
                    ?: File(roots.first(), cleanRelative)
            } else {
                val cleanPath = path?.trim().orEmpty()
                require(cleanPath.isNotEmpty()) { "Missing --es path or --es file for file mode" }
                val raw = File(cleanPath)
                if (raw.isAbsolute) {
                    raw
                } else {
                    return resolveAudioFile(context, path = null, relativeFile = cleanPath)
                }
            }
            val canonical = candidate.canonicalFile
            require(isContainedInAny(canonical, roots)) {
                "Audio file must reside inside debug-audio cache directory (${defaultDropDir(context).absolutePath})"
            }
            return canonical
        }

        internal fun parseOptions(intent: Intent): DebugAudioOptions = DebugAudioOptions(
            gain = readFloatExtra(intent, EXTRA_GAIN, 1.0f),
            leadSilenceMs = readLongExtra(intent, EXTRA_LEAD_SILENCE_MS, DebugAudioOptions.DEFAULT_LEAD_SILENCE_MS),
            trailSilenceMs = readLongExtra(intent, EXTRA_TRAIL_SILENCE_MS, DebugAudioOptions.DEFAULT_TRAIL_SILENCE_MS),
            frameMs = readIntExtra(intent, EXTRA_FRAME_MS, DebugAudioPcmCodec.DEFAULT_FRAME_MS),
            waitForLease = readBooleanExtra(intent, EXTRA_WAIT_FOR_LEASE, true),
            waitTimeoutMs = readLongExtra(intent, EXTRA_WAIT_MS, DebugAudioOptions.DEFAULT_WAIT_TIMEOUT_MS),
        )

        private fun okResponse(mode: String, status: JSONObject): JSONObject =
            JSONObject()
                .put("ok", true)
                .put("mode", mode)
                .put("status", status)

        private fun readFloatExtra(intent: Intent, key: String, default: Float): Float {
            val extras = intent.extras ?: return default
            if (!extras.containsKey(key)) return default
            @Suppress("DEPRECATION")
            return when (val v = extras.get(key)) {
                is Float -> v
                is Double -> v.toFloat()
                is Int -> v.toFloat()
                is Long -> v.toFloat()
                is String -> v.trim().toFloatOrNull()
                    ?: throw IllegalArgumentException("Invalid float for $key: '$v'")
                else -> throw IllegalArgumentException("Invalid type for $key")
            }
        }

        private fun readLongExtra(intent: Intent, key: String, default: Long): Long {
            val extras = intent.extras ?: return default
            if (!extras.containsKey(key)) return default
            @Suppress("DEPRECATION")
            return when (val v = extras.get(key)) {
                is Long -> v
                is Int -> v.toLong()
                is String -> v.trim().toLongOrNull()
                    ?: throw IllegalArgumentException("Invalid integer for $key: '$v'")
                else -> throw IllegalArgumentException("Invalid type for $key")
            }
        }

        private fun readIntExtra(intent: Intent, key: String, default: Int): Int {
            val extras = intent.extras ?: return default
            if (!extras.containsKey(key)) return default
            @Suppress("DEPRECATION")
            return when (val v = extras.get(key)) {
                is Int -> v
                is Long -> {
                    require(v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                        "Integer out of range for $key: $v"
                    }
                    v.toInt()
                }
                is String -> v.trim().toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid integer for $key: '$v'")
                else -> throw IllegalArgumentException("Invalid type for $key")
            }
        }

        private fun readBooleanExtra(intent: Intent, key: String, default: Boolean): Boolean {
            val extras = intent.extras ?: return default
            if (!extras.containsKey(key)) return default
            @Suppress("DEPRECATION")
            return when (val v = extras.get(key)) {
                is Boolean -> v
                is String -> when (v.trim().lowercase(Locale.ROOT)) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> throw IllegalArgumentException("Invalid boolean for $key: '$v'")
                }
                else -> throw IllegalArgumentException("Invalid type for $key")
            }
        }
    }
}
