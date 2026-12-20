package com.anezium.rokidbus.codex

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.buffer
import okio.source
import org.json.JSONObject

internal const val FRAME_LIMIT = 2L * 1024 * 1024

internal interface Wire : Closeable {
    val incoming: Channel<String>
    fun send(text: String): Boolean
}

/** One generation per connection. Never retransmit a timed-out turn or decision. */
internal class CodexRpc(
    private val wire: Wire,
    scope: CoroutineScope,
    private val event: (JSONObject) -> Unit,
) : Closeable {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val next = AtomicLong()
    private val closed = AtomicBoolean()
    init {
        scope.launch(Dispatchers.IO) { readFrames() }.invokeOnCompletion { close() }
    }

    private suspend fun readFrames() {
        try {
            for (text in wire.incoming) {
                val frame = JSONObject(text)
                val id = frame.opt("id")
                if (frame.has("method")) {
                    if (id == null) {
                        event(frame)
                    } else {
                        // This client has no approval UI. Never infer consent from a prompt.
                        send(JSONObject().put("id", id).put("error", JSONObject()
                            .put("code", -32601).put("message", "Interactive requests are unsupported")))
                    }
                } else {
                    val waiter = pending.remove(id as? String ?: continue) ?: continue
                    val result = frame.optJSONObject("result")
                    if (result != null && !frame.has("error")) waiter.complete(result)
                    else waiter.completeExceptionally(IOException("Codex RPC rejected (code " +
                        (frame.optJSONObject("error")?.optInt("code") ?: 0) + ")"))
                }
            }
        } catch (_: Exception) {
            // Frames and server errors can contain prompts or secrets.
        }
    }

    suspend fun request(method: String, params: JSONObject = JSONObject()): JSONObject {
        if (pending.size >= 32) throw IOException("Too many pending Codex requests")
        val id = "nexus-" + next.incrementAndGet()
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        try {
            send(JSONObject().put("id", id).put("method", method).put("params", params))
            return withTimeout(30_000) { waiter.await() }
        } finally {
            pending.remove(id)
        }
    }

    fun send(frame: JSONObject) {
        val text = frame.toString()
        if (text.toByteArray().size > FRAME_LIMIT) throw IOException("Codex request too large")
        if (closed.get() || !wire.send(text)) throw IOException("Codex connection closed")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending.values.forEach { it.completeExceptionally(IOException("Codex connection closed")) }
        pending.clear()
        wire.incoming.cancel()
        wire.close()
    }
}

/** Only an app-owned executable with a private stdin/stdout pair. No listening port. */
internal class ProcessWire(private val process: Process, scope: CoroutineScope) : Wire {
    override val incoming = Channel<String>(16)
    private val outgoing = Channel<String>(16)
    private val jobs = mutableListOf<Job>()

    init {
        jobs += scope.launch(Dispatchers.IO) {
            try {
                process.inputStream.source().buffer().use { source ->
                    while (!source.exhausted()) incoming.send(source.readUtf8LineStrict(FRAME_LIMIT))
                }
            } catch (_: IOException) {
                // EOF and malformed/oversize lines both close this connection.
            } finally {
                incoming.close()
            }
        }
        jobs += scope.launch(Dispatchers.IO) {
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (line in outgoing) {
                        writer.write(line)
                        writer.write("\n")
                        writer.flush()
                    }
                }
            } catch (_: IOException) {
                incoming.close()
            }
        }
    }

    override fun send(text: String) = outgoing.trySend(text).isSuccess

    override fun close() {
        outgoing.cancel()
        process.destroy()
        jobs.forEach { it.cancel() }
    }
}

internal class SocketWire : WebSocketListener(), Wire {
    override val incoming = Channel<String>(32)
    private val opened = CompletableDeferred<Unit>()
    private var socket: WebSocket? = null

    suspend fun connect(endpoint: String, token: String) {
        require(endpoint.startsWith("wss://") || endpoint.startsWith("ws://"))
        val request = Request.Builder().url(endpoint).apply {
            if (token.isNotEmpty()) header("Authorization", "Bearer $token")
        }.build()
        val url = request.url
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        require(url.isHttps || url.host in setOf("127.0.0.1", "::1"))
        socket = http.newWebSocket(request, this)
        withTimeout(15_000) { opened.await() }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > FRAME_LIMIT || text.toByteArray().size > FRAME_LIMIT ||
            !incoming.trySend(text).isSuccess) close()
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = close()

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { incoming.close() }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        opened.completeExceptionally(IOException("Codex connection failed (HTTP ${response?.code ?: 0})"))
        incoming.close()
    }

    override fun send(text: String) = socket?.send(text) == true
    override fun close() {
        incoming.close()
        socket?.cancel()
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
    }
}
