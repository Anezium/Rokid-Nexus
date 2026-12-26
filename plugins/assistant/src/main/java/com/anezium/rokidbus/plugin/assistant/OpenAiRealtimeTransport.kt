package com.anezium.rokidbus.plugin.assistant

import org.json.JSONObject
import java.net.URLEncoder

internal class OpenAiRealtimeTransport(client: LiveWebSocketClient = OkHttpLiveClient) : JsonLiveTransport(client) {
    private val resampler = LivePcmResampler()
    private val calls = mutableListOf<AssistantToolCall>()
    private var responding = false
    private var fullDuplex = false
    private var interrupted = false

    override fun url(config: LiveConfig) =
        "wss://api.openai.com/v1/realtime?model=" + URLEncoder.encode(config.model, "UTF-8")
    override fun headers(config: LiveConfig) = mapOf("Authorization" to "Bearer ${config.key}")

    // GA nests formats and VAD under audio. Audio output includes a transcript.
    override fun setup(config: LiveConfig): JSONObject {
        fullDuplex = config.fullDuplex
        val pcm = liveJson("type" to "audio/pcm", "rate" to 24000)
        val input = liveJson(
            "format" to pcm,
            "transcription" to liveJson("model" to "gpt-4o-mini-transcribe"),
            "turn_detection" to liveJson("type" to "server_vad", "interrupt_response" to config.fullDuplex),
        )
        return liveJson("type" to "session.update", "session" to liveJson(
            "type" to "realtime", "instructions" to config.instructions,
            "output_modalities" to liveArray("audio"),
            "audio" to liveJson("input" to input, "output" to liveJson("format" to pcm)),
            "tools" to config.tools,
        ))
    }

    @Synchronized
    override fun duplex(full: Boolean) {
        if (fullDuplex == full) return
        fullDuplex = full
        val vad = liveJson("type" to "server_vad", "interrupt_response" to full)
        val audio = liveJson("input" to liveJson("turn_detection" to vad))
        send(liveJson("type" to "session.update", "session" to liveJson("type" to "realtime", "audio" to audio)))
    }

    override fun audio(pcm: ByteArray) {
        val data = resampler.convert(pcm)
        if (data.isNotEmpty()) send(liveJson("type" to "input_audio_buffer.append", "audio" to data.base64Live()))
    }

    private fun item(value: JSONObject) = send(liveJson("type" to "conversation.item.create", "item" to value))
    private fun message(content: JSONObject) =
        item(liveJson("type" to "message", "role" to "user", "content" to liveArray(content)))

    override fun image(jpeg: ByteArray) {
        if (jpeg.size in 1..LIVE_MAX_JPEG_BYTES) {
            message(liveJson("type" to "input_image", "image_url" to "data:image/jpeg;base64," + jpeg.base64Live()))
        }
    }

    override fun choice(text: String) {
        message(liveJson("type" to "input_text", "text" to text))
        send(liveJson("type" to "response.create"))
    }

    @Synchronized
    override fun interrupt() {
        if (responding && !interrupted) {
            interrupted = true
            send(liveJson("type" to "response.cancel"))
        }
    }

    override fun receive(frame: JSONObject) {
        when (frame.getString("type")) {
            "session.created" -> Unit // Wait for acknowledgement of our tools and instructions.
            "session.updated" -> emit(LiveEvent.Ready)
            "response.created" -> {
                responding = true
                interrupted = false
            }
            "input_audio_buffer.speech_started" -> {
                if (responding && !fullDuplex) interrupt()
                interrupted = responding
                emit(LiveEvent.Interrupted)
            }
            "input_audio_buffer.committed" -> emit(LiveEvent.InputItem(frame.getString("item_id")))
            "response.audio.delta", "response.output_audio.delta" -> if (!interrupted) play(frame.getString("delta"))
            "response.audio_transcript.delta", "response.output_audio_transcript.delta" ->
                if (!interrupted) emit(LiveEvent.Transcript(false, frame.getString("delta")))
            "response.audio_transcript.done", "response.output_audio_transcript.done" ->
                if (!interrupted) emit(LiveEvent.Transcript(false, frame.getString("transcript"), replace = true))
            "conversation.item.input_audio_transcription.completed" ->
                emit(LiveEvent.Transcript(true, frame.getString("transcript"), replace = true,
                    itemId = frame.optString("item_id").ifBlank { null }))
            "response.function_call_arguments.done" -> if (!interrupted) {
                require(calls.size < 32)
                calls += AssistantToolCall(frame.getString("call_id"), frame.getString("name"), frame.getString("arguments"))
            }
            "response.done" -> {
                responding = false
                val status = frame.optJSONObject("response")?.optString("status", "completed") ?: "completed"
                when {
                    status == "failed" -> emit(LiveEvent.Failed)
                    interrupted -> Unit
                    status != "completed" -> emit(LiveEvent.Interrupted)
                    calls.isNotEmpty() -> emit(LiveEvent.Calls(calls.toList()))
                    else -> emit(LiveEvent.Done)
                }
                interrupted = false
                calls.clear()
            }
        }
    }

    override fun results(outputs: List<Pair<AssistantToolCall, JSONObject>>) {
        outputs.forEach { (call, output) ->
            item(liveJson("type" to "function_call_output", "call_id" to call.callId, "output" to output.toString()))
        }
        send(liveJson("type" to "response.create"))
    }
}
