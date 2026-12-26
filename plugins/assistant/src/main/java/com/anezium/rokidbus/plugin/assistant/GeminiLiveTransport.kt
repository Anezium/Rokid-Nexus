package com.anezium.rokidbus.plugin.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.Timer
import java.util.UUID
import kotlin.concurrent.schedule

internal fun goAwayDelayMs(timeLeft: String): Long {
    if (!Regex("""[0-9]+(?:[.][0-9]{1,9})?s""").matches(timeLeft)) return 10_000
    val seconds = timeLeft.dropLast(1).toDoubleOrNull() ?: return 10_000
    return ((seconds * 1_000).toLong() - 5_000).coerceIn(1_000, 120_000)
}

internal class GeminiLiveTransport(
    client: LiveWebSocketClient = OkHttpLiveClient,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : JsonLiveTransport(client) {
    private var handle: String? = null
    private var lastResume: Long? = null
    private var resumeTimeout: Timer? = null
    private var goAwayDeadline: Timer? = null
    private var retried = false
    private var ready = false
    private var ended = false
    private val pending = ArrayDeque<JSONObject>()

    @Volatile private var suppressOutput = false
    // Reader-thread state. Gemini can finish an interrupted turn after new input transcription
    // and emits an empty turnComplete after toolCall before replying to toolResponse.
    private var awaitingInterruptedEnd = false
    private var awaitingToolTurnComplete = false

    override fun url(config: LiveConfig) = "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    override fun headers(config: LiveConfig) = mapOf("x-goog-api-key" to config.key)

    override fun setup(config: LiveConfig) = liveJson("setup" to liveJson(
        "sessionResumption" to liveJson("handle" to handle),
        "model" to "models/" + config.model.removePrefix("models/"),
        "generationConfig" to liveJson(
            "responseModalities" to liveArray("AUDIO"),
            "speechConfig" to LiveEngine.GEMINI_LIVE.validVoice(config.voice)?.let {
                liveJson("voiceConfig" to liveJson("prebuiltVoiceConfig" to liveJson("voiceName" to it)))
            },
        ),
        "systemInstruction" to liveJson("parts" to liveArray(liveJson("text" to config.instructions))),
        "contextWindowCompression" to liveJson("slidingWindow" to liveJson()),
        "inputAudioTranscription" to liveJson(),
        "outputAudioTranscription" to liveJson(),
        "tools" to if (config.tools.length() > 0) liveArray(liveJson("functionDeclarations" to config.tools)) else null,
    ))

    private fun input(kind: String, mime: String, data: ByteArray) =
        send(liveJson("realtimeInput" to liveJson(kind to liveJson("mimeType" to mime, "data" to data.base64Live()))))

    override fun resumeInput() { suppressOutput = false }
    override fun audio(pcm: ByteArray) {
        resumeInput()
        input("audio", "audio/pcm;rate=16000", pcm)
    }
    override fun image(jpeg: ByteArray) {
        if (jpeg.size in 1..LIVE_MAX_JPEG_BYTES) input("video", "image/jpeg", jpeg)
    }
    override fun sendStreamFrame(jpeg: ByteArray): Boolean {
        if (ended || resumeTimeout != null) return false
        image(jpeg)
        return true
    }
    override fun choice(text: String) {
        resumeInput()
        send(liveJson("realtimeInput" to liveJson("text" to text)))
    }
    override fun interrupt() { suppressOutput = true }
    override fun mutedKeepAlive() = input("audio", "audio/pcm;rate=16000", ByteArray(640))
    override fun pauseInput() = send(liveJson("realtimeInput" to liveJson("audioStreamEnd" to true)))

    @Synchronized
    override fun send(frame: JSONObject) {
        if (ended) return
        if (resumeTimeout == null) return super.send(frame)
        // Do not replay old microphone or camera samples into the resumed turn.
        val input = frame.optJSONObject("realtimeInput")
        if (input?.has("audio") == true || input?.has("video") == true) return
        if (pending.size >= 16) return endSession()
        pending.addLast(frame)
    }

    private fun endSession() {
        if (ended) return
        ended = true
        emit(LiveEvent.SessionEnding)
        close()
    }

    @Synchronized
    override fun connectionFailed() {
        if (ended) return
        if (goAwayDeadline != null) return endSession()
        val timer = resumeTimeout ?: return super.connectionFailed()
        if (retried) return endSession()
        retried = true
        retireSocket()
        // The retiring connection may still own the handle at the server.
        timer.schedule(500) {
            synchronized(this@GeminiLiveTransport) {
                if (resumeTimeout === timer) openReplacement()
            }
        }
    }

    @Synchronized
    override fun close() {
        ended = true
        handle = null
        pending.clear()
        goAwayDeadline?.cancel()
        goAwayDeadline = null
        resumeTimeout?.cancel()
        resumeTimeout = null
        super.close()
    }

    private fun resume() {
        val now = nowMs()
        if (handle == null || resumeTimeout != null || lastResume?.let { now - it < 10_000 } == true) {
            return endSession()
        }
        goAwayDeadline?.cancel()
        goAwayDeadline = null
        suppressOutput = false
        awaitingInterruptedEnd = false
        awaitingToolTurnComplete = false
        retried = false
        lastResume = now
        val timer = Timer(true)
        resumeTimeout = timer
        timer.schedule(10_000) {
            synchronized(this@GeminiLiveTransport) {
                if (resumeTimeout === timer) endSession()
            }
        }
        openReplacement()
    }

    private fun openReplacement() {
        try {
            openSocket()
        } catch (_: Exception) {
            connectionFailed()
        }
    }

    // Only this transport replaces sockets. Keep the generation check atomic with frame delivery.
    @Synchronized
    override fun dispatchFrame(id: Long, frame: JSONObject) = super.dispatchFrame(id, frame)

    override fun receive(frame: JSONObject) {
        if (ended) return
        frame.optJSONObject("sessionResumptionUpdate")?.let { update ->
            handle = (update.opt("newHandle") as? String)?.takeIf { update.optBoolean("resumable") && it.isNotBlank() }
        }
        val away = frame.optJSONObject("goAway")
        if (away != null && handle == null && goAwayDeadline == null) {
            // Keep the socket writable until the model has consumed the tool response.
            val timer = Timer(true)
            goAwayDeadline = timer
            timer.schedule(goAwayDelayMs(away.optString("timeLeft"))) {
                synchronized(this@GeminiLiveTransport) {
                    if (goAwayDeadline === timer) endSession()
                }
            }
        }
        if (frame.has("setupComplete")) {
            resumeTimeout?.cancel()
            resumeTimeout = null
            while (pending.isNotEmpty()) super.send(pending.removeFirst())
            if (!ready) emit(LiveEvent.Ready)
            ready = true
        }
        frame.optJSONObject("serverContent")?.let { content ->
            val interrupted = content.optBoolean("interrupted")
            val suppressed = suppressOutput
            val complete = content.optBoolean("turnComplete")
            if (interrupted || complete) suppressOutput = false
            if (interrupted) {
                awaitingInterruptedEnd = true
                awaitingToolTurnComplete = false
                emit(LiveEvent.Interrupted)
            }
            content.optJSONObject("inputTranscription")?.let { emit(LiveEvent.Transcript(true, it.optString("text"))) }
            if (!interrupted && !suppressed) {
                if (content.has("modelTurn") || content.has("outputTranscription")) {
                    awaitingInterruptedEnd = false
                    awaitingToolTurnComplete = false
                }
                content.optJSONObject("outputTranscription")?.let {
                    emit(LiveEvent.Transcript(false, it.optString("text")))
                }
                content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val data = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                        if (data.optString("mimeType").startsWith("audio/pcm")) play(data.getString("data"))
                    }
                }
            }
            if (complete) {
                if (!awaitingInterruptedEnd && !awaitingToolTurnComplete && !suppressed) emit(LiveEvent.Done)
                awaitingInterruptedEnd = false
                awaitingToolTurnComplete = false
            }
        }
        frame.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            require(calls.length() in 1..32)
            awaitingToolTurnComplete = true
            emit(LiveEvent.Calls(List(calls.length()) { i ->
                val call = calls.getJSONObject(i)
                AssistantToolCall(
                    call.optString("id").ifBlank { "local-" + UUID.randomUUID() },
                    call.getString("name"), (call.optJSONObject("args") ?: liveJson()).toString(),
                )
            }))
        }
        frame.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            emit(LiveEvent.Cancel(List(ids.length(), ids::getString).toSet()))
        }
        if (handle != null && (away != null || goAwayDeadline != null)) resume()
    }

    override fun results(outputs: List<Pair<AssistantToolCall, JSONObject>>) {
        val responses = JSONArray()
        outputs.forEach { (call, output) ->
            responses.put(liveJson("id" to call.callId.takeUnless { it.startsWith("local-") },
                "name" to call.name, "response" to output))
        }
        send(liveJson("toolResponse" to liveJson("functionResponses" to responses)))
    }
}
