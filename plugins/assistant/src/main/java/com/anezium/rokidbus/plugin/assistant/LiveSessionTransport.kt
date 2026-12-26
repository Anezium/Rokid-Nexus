package com.anezium.rokidbus.plugin.assistant

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

internal enum class LiveEngine(val title: String, val defaultModel: String) {
    GEMINI_LIVE("Gemini Live", "gemini-live-1"),
    OPENAI_REALTIME("OpenAI Realtime", "gpt-realtime"),
}
internal val LiveEngine.voices: List<String>
    get() = when (this) {
        LiveEngine.GEMINI_LIVE -> listOf("Aoede", "Puck", "Kore", "Charon", "Fenrir", "Leda", "Orus", "Zephyr")
        LiveEngine.OPENAI_REALTIME -> listOf("coral", "sage", "alloy", "ash", "ballad", "echo", "shimmer", "verse", "marin", "cedar")
    }

internal fun LiveEngine.validVoice(value: String?) = value?.takeIf { it in voices }

internal enum class VoiceMode { TAP, LIVE }
internal enum class LiveVisionPolicy { ON_REQUEST, OFF }

internal class LiveConfig(
    val key: String,
    val model: String,
    val instructions: String,
    val fullDuplex: Boolean,
    val tools: JSONArray,
    val voice: String? = null,
)

internal sealed interface LiveEvent {
    data object Ready : LiveEvent
    data object AudioBoundary : LiveEvent
    data object SpeechStarted : LiveEvent
    data object SessionEnding : LiveEvent
    class Truncate(val item: String) : LiveEvent
    data object Interrupted : LiveEvent
    data object Done : LiveEvent
    data object Failed : LiveEvent
    class Fatal(val message: String) : LiveEvent
    class ReplyFailed(val message: String) : LiveEvent
    class Audio(val pcm: ByteArray, val item: String? = null) : LiveEvent
    class InputItem(val id: String) : LiveEvent
    class Transcript(
        val user: Boolean,
        val text: String,
        val replace: Boolean = false,
        val itemId: String? = null,
    ) : LiveEvent
    class Calls(val calls: List<AssistantToolCall>) : LiveEvent
    class Cancel(val ids: Set<String>) : LiveEvent
}

internal interface LiveSessionTransport {
    fun connect(config: LiveConfig, listener: (LiveEvent) -> Unit)
    fun audio(pcm: ByteArray)
    fun image(jpeg: ByteArray)
    fun streamFrame(jpeg: ByteArray): Boolean
    fun choice(text: String)
    fun results(outputs: List<Pair<AssistantToolCall, JSONObject>>)
    fun duplex(full: Boolean) = Unit
    fun resumeInput() = Unit
    fun pauseInput() = Unit
    fun mutedKeepAlive() = Unit
    fun truncate(item: String, playedMs: Long) = Unit
    fun interrupt()
    fun close()
}

internal interface LiveSocket {
    fun queueSize(): Long
    fun send(text: String): Boolean
    fun close()
}

internal fun interface LiveWebSocketClient {
    fun open(url: String, headers: Map<String, String>, listener: Listener): LiveSocket

    interface Listener {
        fun opened()
        fun received(text: String)
        fun failed()
    }
}

internal object OkHttpLiveClient : LiveWebSocketClient {
    private val http = OkHttpClient.Builder().followRedirects(false).pingInterval(20, TimeUnit.SECONDS).build()

    override fun open(url: String, headers: Map<String, String>, listener: LiveWebSocketClient.Listener): LiveSocket {
        val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.opened()
            override fun onMessage(webSocket: WebSocket, text: String) = listener.received(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.received(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.failed()
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.failed()
        })
        return object : LiveSocket {
            override fun queueSize() = socket.queueSize()
            override fun send(text: String) = socket.queueSize() < 1_048_576 && socket.send(text)
            override fun close() {
                if (socket.queueSize() > 0 || !socket.close(1000, null)) socket.cancel()
            }
        }
    }
}

internal abstract class JsonLiveTransport(private val client: LiveWebSocketClient) : LiveSessionTransport {
    protected abstract fun url(config: LiveConfig): String
    protected abstract fun headers(config: LiveConfig): Map<String, String>
    protected abstract fun setup(config: LiveConfig): JSONObject
    protected abstract fun receive(frame: JSONObject)
    private var socket: LiveSocket? = null
    private var listener: ((LiveEvent) -> Unit)? = null

    private var generation = 0L
    private var configuration: LiveConfig? = null

    @Synchronized
    override fun connect(config: LiveConfig, listener: (LiveEvent) -> Unit) {
        this.listener = listener
        configuration = config
        openSocket()
    }

    // Retire the listener before closing its socket. OkHttp can report a late close or failure.
    @Synchronized
    protected fun openSocket() {
        val config = configuration ?: return
        retireSocket()
        val id = generation
        val initial = setup(config)
        var opened = false
        val connection = client.open(url(config), headers(config), object : LiveWebSocketClient.Listener {
            override fun opened() = synchronized(this@JsonLiveTransport) {
                if (id == generation) {
                    opened = true
                    socket?.let { write(it, initial) }
                }
            }

            override fun received(text: String) {
                try {
                    require(text.length <= 2_000_000)
                    val frame = JSONObject(text)
                    dispatchFrame(id, frame)
                } catch (_: Exception) {
                    failed()
                }
            }

            override fun failed() = synchronized(this@JsonLiveTransport) {
                if (id == generation) connectionFailed()
            }
        })
        if (id != generation) return connection.close()
        socket = connection
        if (opened) write(connection, initial)
    }

    protected open fun dispatchFrame(id: Long, frame: JSONObject) {
        if (synchronized(this) { id != generation }) return
        if (frame.has("error")) serverError(frame.getJSONObject("error")) else receive(frame)
    }

    protected open fun connectionFailed() = emit(LiveEvent.Failed)
    protected open fun serverError(error: JSONObject) = connectionFailed()

    protected fun emit(event: LiveEvent) {
        val callback = synchronized(this) { listener }
        callback?.invoke(event)
    }

    @Synchronized
    protected open fun send(frame: JSONObject) {
        socket?.let { write(it, frame) }
    }

    // Check under the same lock as send, before encoding. Leave room for audio and control.
    @Synchronized
    final override fun streamFrame(jpeg: ByteArray): Boolean {
        val connection = socket ?: return false
        if (jpeg.size !in 1..LIVE_MAX_JPEG_BYTES || connection.queueSize() >= 256 * 1024L) return false
        return sendStreamFrame(jpeg)
    }

    protected abstract fun sendStreamFrame(jpeg: ByteArray): Boolean

    private fun write(connection: LiveSocket, frame: JSONObject) {
        if (!connection.send(frame.toString())) connectionFailed()
    }

    protected fun play(data: String, item: String? = null) {
        val bytes = Base64.getDecoder().decode(data)
        if (bytes.isNotEmpty() && bytes.size % 2 == 0) emit(LiveEvent.Audio(bytes, item))
    }

    @Synchronized
    protected fun retireSocket() {
        generation++
        socket?.close()
        socket = null
    }

    @Synchronized
    override fun close() {
        configuration = null
        listener = null
        retireSocket()
    }
}

internal fun liveJson(vararg entries: Pair<String, Any?>) = JSONObject().apply {
    entries.forEach { (key, value) -> put(key, value) }
}
internal fun liveArray(vararg entries: Any) = JSONArray().apply { entries.forEach { put(it) } }
internal fun ByteArray.base64Live(): String = Base64.getEncoder().encodeToString(this)
internal const val LIVE_MAX_JPEG_BYTES = 384 * 1024
