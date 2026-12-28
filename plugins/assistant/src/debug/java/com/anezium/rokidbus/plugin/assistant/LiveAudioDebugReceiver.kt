package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Debug-only, DUMP-protected ADB control receiver for [LiveAudioDebugTap].
 *
 * Example:
 * `adb shell am broadcast -a com.anezium.rokidbus.plugin.assistant.DEBUG_LIVE_AUDIO \
 *   -n com.anezium.rokidbus.plugin.assistant/.LiveAudioDebugReceiver --es mode start --ei max_seconds 90`
 */
class LiveAudioDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || intent.action != ACTION) return
        val mode = intent.getStringExtra(EXTRA_MODE)?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { MODE_STATUS }
        val directory = File(context.cacheDir, CACHE_SUBDIR)
        val result = runCatching {
            when (mode) {
                MODE_START -> LiveAudioDebugTap.recorder.start(
                    directory = directory,
                    fileName = intent.getStringExtra(EXTRA_NAME),
                    maxSeconds = intent.getIntExtra(EXTRA_MAX_SECONDS, LiveAudioDebugRecorder.DEFAULT_SECONDS),
                )
                MODE_STOP -> LiveAudioDebugTap.recorder.stop()
                MODE_STATUS -> LiveAudioDebugTap.recorder.status()
                MODE_CLEAR -> LiveAudioDebugTap.recorder.clear(directory)
                else -> error("Unknown mode '$mode'")
            }
        }
        val (code, payload) = result.fold(
            onSuccess = { body -> Activity.RESULT_OK to JSONObject().put("ok", true).put("mode", mode).put("result", body) },
            onFailure = { err ->
                Activity.RESULT_CANCELED to JSONObject()
                    .put("ok", false)
                    .put("mode", mode)
                    .put("error", err.message ?: err.javaClass.simpleName)
            },
        )
        if (isOrderedBroadcast) setResult(code, payload.toString(), null)
    }

    companion object {
        const val ACTION = "com.anezium.rokidbus.plugin.assistant.DEBUG_LIVE_AUDIO"
        const val CACHE_SUBDIR = "debug-live-audio"
        const val EXTRA_MODE = "mode"
        const val EXTRA_NAME = "name"
        const val EXTRA_MAX_SECONDS = "max_seconds"
        const val MODE_START = "start"
        const val MODE_STOP = "stop"
        const val MODE_STATUS = "status"
        const val MODE_CLEAR = "clear"
    }
}
