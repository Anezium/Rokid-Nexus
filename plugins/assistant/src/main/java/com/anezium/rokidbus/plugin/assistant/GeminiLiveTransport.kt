package com.anezium.rokidbus.plugin.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class GeminiLiveTransport(client: LiveWebSocketClient = OkHttpLiveClient) : JsonLiveTransport(client) {
    @Volatile private var suppressOutput = false
    // Reader-thread state. Gemini can finish an interrupted turn after new input transcription
    // and emits an empty turnComplete after toolCall before replying to toolResponse.
    private var awaitingInterruptedEnd = false
    private var awaitingToolTurnComplete = false

    override fun url(config: LiveConfig) = "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    override fun headers(config: LiveConfig) = mapOf("x-goog-api-key" to config.key)

    override fun setup(config: LiveConfig) = liveJson("setup" to liveJson(
        "model" to "models/" + config.model.removePrefix("models/"),
        "generationConfig" to liveJson("responseModalities" to liveArray("AUDIO")),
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
    override fun choice(text: String) {
        resumeInput()
        send(liveJson("realtimeInput" to liveJson("text" to text)))
    }
    override fun interrupt() { suppressOutput = true }
    override fun mutedKeepAlive() = input("audio", "audio/pcm;rate=16000", ByteArray(640))
    override fun pauseInput() = send(liveJson("realtimeInput" to liveJson("audioStreamEnd" to true)))

    override fun receive(frame: JSONObject) {
        // Resumption handles are ephemeral. Never persist one or silently restart the microphone.
        if (frame.has("goAway")) return emit(LiveEvent.SessionEnding)
        if (frame.has("sessionResumptionUpdate")) return
        if (frame.has("setupComplete")) emit(LiveEvent.Ready)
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
