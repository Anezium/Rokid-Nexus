package com.anezium.rokidbus.codexprobe

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import com.anezium.rokidbus.codex.CodexClient
import com.anezium.rokidbus.codex.OfflineTurn
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Offline smoke test. Never accept a command, prompt, path or credentials from the launching intent. */
class ProbeActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val output = TextView(this).apply { text = "Starting Codex 0.179.0…"; setPadding(48, 96, 48, 48) }
        setContentView(output)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runProbe() }
            Log.i("NexusCodexProbe", result)
            output.text = result
        }
    }

    private suspend fun runProbe(): String {
        val started = SystemClock.elapsedRealtime()
        val binary = File(applicationInfo.nativeLibraryDir, "libcodex.so")
        var stage = "launch"
        var process: Process? = null
        return try {
            if (checkSelfPermission(android.Manifest.permission.INTERNET) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                stage = "fixture"
                val home = File(filesDir, "offline").apply { mkdirs() }
                return withTimeout(60_000) {
                    OfflineTurn.verifyTurn(home, filesDir, { stage = it }) {
                        start(binary, home).also { process = it }
                    }
                }
            }
            val child = start(binary, filesDir)
            process = child
            stage = "initialize"
            withTimeout(45_000) {
                coroutineScope {
                    CodexClient.child(this, child).use { client ->
                        stage = "thread/start"
                        val id = client.startThread(filesDir.absolutePath)
                        stage = "thread/read"
                        val status = client.readStatus(id)
                        check(status in setOf("idle", "active", "notLoaded"))
                        "PASS initialize + thread/start + thread/read in ${SystemClock.elapsedRealtime() - started} ms"
                    }
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException && failure !is kotlinx.coroutines.TimeoutCancellationException) throw failure
            val exit = process?.let { runCatching { it.exitValue() }.getOrNull() }
            "FAIL $stage (${failure.javaClass.simpleName}, exit=$exit, executable=${binary.canExecute()})"
        } finally {
            process?.destroy()
        }
    }

    private fun start(binary: File, home: File): Process {
        val builder = ProcessBuilder(binary.absolutePath, "app-server", "--listen", "stdio://")
            .directory(home).redirectError(File("/dev/null"))
        builder.environment().apply {
            clear()
            put("HOME", home.absolutePath)
            put("CODEX_HOME", home.absolutePath)
            put("TMPDIR", cacheDir.absolutePath)
            put("PATH", "/system/bin")
        }
        return builder.start()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
