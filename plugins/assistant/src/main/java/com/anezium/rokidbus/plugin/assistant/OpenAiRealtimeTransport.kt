package com.anezium.rokidbus.plugin.assistant

import okhttp3.HttpUrl
import org.json.JSONObject

internal class OpenAiRealtimeTransport(client: LiveWebSocketClient = OkHttpLiveClient) : JsonLiveTransport(client) {
    private val resampler = LivePcmResampler()
    private val calls = mutableListOf<AssistantToolCall>()
    private val responses = Any()
    private var ready = false
    private var responding = false
    private var queued = false
    private var pendingCreate: String? = null
    private var sequence = 0L
    private var audioItem: String? = null
    private var visionSequence = 0L
    private var lastVisionItem: String? = null
    @Volatile private var fullDuplex = false
    @Volatile private var interrupted = false

    override fun url(config: LiveConfig) = HttpUrl.Builder()
        .scheme("https").host("api.openai.com").addPathSegments("v1/realtime")
        .addQueryParameter("model", config.model).build().toString().replaceFirst("https:", "wss:")

    override fun headers(config: LiveConfig) = mapOf("Authorization" to "Bearer ${config.key}")

    private fun format() = liveJson("type" to "audio/pcm", "rate" to 24000)
    private fun input(full: Boolean) = liveJson(
        "format" to format(),
        "transcription" to liveJson("model" to "gpt-4o-mini-transcribe"),
        "turn_detection" to liveJson("type" to "server_vad", "interrupt_response" to full),
    )

    override fun setup(config: LiveConfig): JSONObject {
        lastVisionItem = null
        fullDuplex = config.fullDuplex
        return liveJson("type" to "session.update", "session" to liveJson(
            "type" to "realtime", "instructions" to config.instructions,
            "output_modalities" to liveArray("audio"),
            "audio" to liveJson("input" to input(fullDuplex), "output" to liveJson(
                "format" to format(), "voice" to LiveEngine.OPENAI_REALTIME.validVoice(config.voice),
            )),
            "tools" to config.tools,
        ))
    }

    override fun duplex(full: Boolean) {
        if (fullDuplex == full) return
        fullDuplex = full
        val audio = liveJson("input" to input(full))
        send(liveJson("type" to "session.update", "session" to liveJson("type" to "realtime", "audio" to audio)))
    }

    override fun audio(pcm: ByteArray) {
        val data = synchronized(resampler) { resampler.convert(pcm) }
        if (data.isNotEmpty()) send(liveJson("type" to "input_audio_buffer.append", "audio" to data.base64Live()))
    }

    private fun item(value: JSONObject) = send(liveJson("type" to "conversation.item.create", "item" to value))
    private fun message(content: JSONObject, id: String? = null) =
        item(liveJson("type" to "message", "role" to "user", "content" to liveArray(content), "id" to id))

    private fun imageContent(jpeg: ByteArray) =
        liveJson("type" to "input_image", "image_url" to "data:image/jpeg;base64," + jpeg.base64Live())

    override fun image(jpeg: ByteArray) {
        if (jpeg.size in 1..LIVE_MAX_JPEG_BYTES) message(imageContent(jpeg))
    }

    override fun sendStreamFrame(jpeg: ByteArray): Boolean {
        val id = "live-vision-${++visionSequence}"
        message(imageContent(jpeg), id)
        lastVisionItem?.let { send(liveJson("type" to "conversation.item.delete", "item_id" to it)) }
        lastVisionItem = id
        return true
    }

    private fun requestResponse() {
        if (responding) queued = true
        else {
            // Reserve the response until response.created so two local requests cannot race.
            responding = true
            pendingCreate = "live-create-${++sequence}"
            send(liveJson("type" to "response.create", "event_id" to pendingCreate))
        }
    }

    override fun choice(text: String) = synchronized(responses) {
        interrupt()
        message(liveJson("type" to "input_text", "text" to text))
        requestResponse()
    }

    override fun pauseInput() = send(liveJson("type" to "input_audio_buffer.clear"))

    override fun interrupt() = synchronized(responses) {
        if (responding && !interrupted) {
            interrupted = true
            send(liveJson("type" to "response.cancel"))
        }
    }

    override fun truncate(item: String, playedMs: Long) =
        send(liveJson("type" to "conversation.item.truncate", "item_id" to item,
            "content_index" to 0, "audio_end_ms" to playedMs.coerceAtLeast(0)))

    private fun isQuotaError(error: JSONObject): Boolean =
        error.optString("type") == "insufficient_quota" ||
            error.optString("code") in setOf("insufficient_quota", "organization_spend_limit_exceeded", "billing_hard_limit_reached")

    override fun serverError(error: JSONObject) {
        val code = error.optString("code")
        when {
            isQuotaError(error) -> emit(LiveEvent.Fatal(QUOTA_MESSAGE))
            code == "response_cancel_not_active" -> synchronized(responses) {
                if (interrupted) {
                    responding = false
                    pendingCreate = null
                    interrupted = false
                    audioItem = null
                    calls.clear()
                    drainQueue()
                }
            }
            code == "conversation_already_has_active_response" -> synchronized(responses) {
                responding = true
                pendingCreate = null
                queued = true
            }
            !ready || error.optString("type") == "authentication_error" ||
                code in setOf("invalid_api_key", "invalid_model", "model_not_found", "unauthorized",
                    "session_expired", "session_closed", "invalid_session", "invalid_session_update") ->
                emit(LiveEvent.Failed)
            else -> synchronized(responses) {
                // A failed create has no response.done. Only release the reservation for that
                // request, never for a rejected microphone append or unrelated item.
                if (pendingCreate != null && (error.optString("event_id") == pendingCreate ||
                        code == "response_create_failed" || code == "rate_limit_exceeded")) {
                    responding = false
                    pendingCreate = null
                    interrupted = false
                    drainQueue()
                }
            }
        }
    }

    private fun drainQueue() {
        if (queued) {
            queued = false
            requestResponse()
        }
    }

    override fun receive(frame: JSONObject) {
        when (frame.getString("type")) {
            "session.created" -> Unit // Wait for acknowledgement of our tools and instructions.
            "session.updated" -> if (!ready) {
                ready = true
                emit(LiveEvent.Ready)
            }
            "response.created" -> synchronized(responses) {
                pendingCreate = null
                responding = true
                audioItem = null
            }
            "input_audio_buffer.speech_started" -> {
                val event = synchronized(responses) {
                    if (!responding) LiveEvent.SpeechStarted else {
                        if (!fullDuplex) interrupt()
                        interrupted = true
                        audioItem?.let { LiveEvent.Truncate(it) } ?: LiveEvent.Interrupted
                    }
                }
                if (event is LiveEvent.Truncate) emit(event)
                emit(if (event == LiveEvent.SpeechStarted) event else LiveEvent.Interrupted)
            }
            "input_audio_buffer.committed" -> emit(LiveEvent.InputItem(frame.getString("item_id")))
            "response.audio.delta", "response.output_audio.delta" -> if (!interrupted) {
                synchronized(responses) { frame.optString("item_id").takeIf { it.isNotBlank() }?.let { audioItem = it } }
                play(frame.getString("delta"), audioItem)
            }
            "response.audio_transcript.delta", "response.output_audio_transcript.delta" ->
                if (!interrupted) emit(LiveEvent.Transcript(false, frame.getString("delta")))
            "response.audio_transcript.done", "response.output_audio_transcript.done" ->
                if (!interrupted) emit(LiveEvent.Transcript(false, frame.getString("transcript"), replace = true))
            "conversation.item.input_audio_transcription.delta" ->
                emit(LiveEvent.Transcript(true, frame.optString("delta"),
                    itemId = frame.optString("item_id").ifBlank { null }))
            "conversation.item.input_audio_transcription.completed" ->
                emit(LiveEvent.Transcript(true, frame.getString("transcript"), replace = true,
                    itemId = frame.optString("item_id").ifBlank { null }))
            "response.function_call_arguments.done" -> if (!interrupted) {
                require(calls.size < 32)
                calls += AssistantToolCall(frame.getString("call_id"), frame.getString("name"), frame.getString("arguments"))
            }
            "response.done" -> {
                val response = frame.optJSONObject("response")
                val status = response?.optString("status", "completed") ?: "completed"
                val event = synchronized(responses) {
                    responding = false
                    pendingCreate = null
                    val result = when {
                        interrupted -> null
                        status != "completed" -> LiveEvent.Interrupted
                        calls.isNotEmpty() -> LiveEvent.Calls(calls.toList())
                        else -> LiveEvent.Done
                    }
                    interrupted = false
                    audioItem = null
                    calls.clear()
                    drainQueue()
                    result
                }
                if (status == "failed") {
                    val error = response?.optJSONObject("status_details")?.optJSONObject("error")
                    val message = when {
                        error != null && isQuotaError(error) -> QUOTA_MESSAGE
                        error?.optString("code") == "rate_limit_exceeded" -> "OpenAI rate limit reached. Try again shortly."
                        else -> "OpenAI couldn't finish this reply. Please try again."
                    }
                    emit(LiveEvent.ReplyFailed(message))
                    error?.let(::serverError)
                }
                if (event is LiveEvent.Calls) emit(LiveEvent.AudioBoundary)
                event?.let(::emit)
            }
        }
    }

    override fun results(outputs: List<Pair<AssistantToolCall, JSONObject>>) = synchronized(responses) {
        outputs.forEach { (call, output) ->
            item(liveJson("type" to "function_call_output", "call_id" to call.callId, "output" to output.toString()))
        }
        requestResponse()
    }

    private companion object {
        const val QUOTA_MESSAGE = "OpenAI quota or spend limit reached. Check your API billing."
    }
}
