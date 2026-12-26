package com.anezium.rokidbus.plugin.assistant

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class FakeLiveSocket : LiveWebSocketClient, LiveSocket {
    lateinit var listener: LiveWebSocketClient.Listener
    lateinit var url: String
    lateinit var headers: Map<String, String>
    val sent = mutableListOf<JSONObject>()
    val events = mutableListOf<LiveEvent>()
    var closed = false
    override fun open(url: String, headers: Map<String, String>, listener: LiveWebSocketClient.Listener): LiveSocket {
        this.url = url
        this.headers = headers
        this.listener = listener
        return this
    }
    fun start(transport: LiveSessionTransport) {
        transport.connect(LiveConfig("secret", "a/b", "prompt", true, liveArray()), events::add)
        listener.opened()
        assertFalse(url.contains("secret"))
        assertFalse(sent.toString().contains("secret"))
    }
    override fun send(text: String) = sent.add(JSONObject(text))
    override fun close() { closed = true }
}

class GeminiLiveTransportTest {
    @Test fun duplexAudioVisionAndFunctionCalls() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        assertEquals("secret", socket.headers["x-goog-api-key"])
        val setup = socket.sent.single().getJSONObject("setup")
        assertEquals("models/a/b", setup.getString("model"))
        assertTrue(setup.has("outputAudioTranscription"))
        socket.listener.received("""{"setupComplete":{}}""")
        transport.audio(byteArrayOf(1, 2))
        transport.image(byteArrayOf(3))
        assertEquals("AQI=", socket.sent[1].getJSONObject("realtimeInput").getJSONObject("audio").getString("data"))
        assertTrue(socket.sent.last().getJSONObject("realtimeInput").has("video"))
        socket.listener.received("""{"serverContent":{"inputTranscription":{"text":"hi"},"outputTranscription":{"text":"yes"},
            "modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQI="}}]},"turnComplete":true}}""")
        assertEquals(LiveEvent.Ready, socket.events.first())
        assertArrayEquals(byteArrayOf(1, 2), (socket.events[3] as LiveEvent.Audio).pcm)
        assertEquals(LiveEvent.Done, socket.events.last())
        socket.listener.received("""{"serverContent":{"interrupted":true}}""")
        assertEquals(LiveEvent.Interrupted, socket.events.last())
        socket.listener.received("""{"toolCall":{"functionCalls":[{"id":"x","name":"read","args":{}}]}}""")
        val call = (socket.events.last() as LiveEvent.Calls).calls.single()
        transport.results(listOf(call to liveJson("ok" to true)))
        assertEquals("x", socket.sent.last().getJSONObject("toolResponse")
            .getJSONArray("functionResponses").getJSONObject(0).getString("id"))
        socket.listener.received("broken")
        assertEquals(LiveEvent.Failed, socket.events.last())
    }

    @Test fun mutedSilenceCannotResumeOutputButEveryFreshInputCan() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        val audio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"AQI="}}]}}}"""
        for (resume in listOf<() -> Unit>(transport::resumeInput, { transport.audio(ByteArray(2)) }, { transport.choice("x") })) {
            socket.listener.received("""{"serverContent":{"turnComplete":true}}""")
            socket.events.clear()
            transport.interrupt()
            transport.mutedKeepAlive()
            socket.listener.received(audio)
            assertTrue(socket.events.isEmpty())
            resume()
            socket.listener.received(audio)
            assertTrue(socket.events.single() is LiveEvent.Audio)
        }
    }

    @Test fun pauseSilenceSuppressionCancellationAndExpiry() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        assertTrue(socket.sent.first().getJSONObject("setup").getJSONObject("contextWindowCompression").has("slidingWindow"))
        transport.pauseInput()
        assertTrue(socket.sent.last().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        transport.mutedKeepAlive()
        val silence = socket.sent.last().getJSONObject("realtimeInput").getJSONObject("audio")
        assertArrayEquals(ByteArray(640), java.util.Base64.getDecoder().decode(silence.getString("data")))
        transport.interrupt()
        assertEquals(3, socket.sent.size)
        val audio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"AQI="}}]}}}"""
        socket.listener.received(audio)
        assertTrue(socket.events.isEmpty())
        socket.listener.received("""{"serverContent":{"turnComplete":true}}""")
        socket.listener.received(audio)
        assertTrue(socket.events.single() is LiveEvent.Audio)
        socket.listener.received("""{"toolCallCancellation":{"ids":["b"]}}""")
        assertEquals(setOf("b"), (socket.events.last() as LiveEvent.Cancel).ids)
        socket.listener.received("""{"sessionResumptionUpdate":{"resumable":true}}""")
        socket.listener.received("""{"goAway":{"timeLeft":"5s"}}""")
        assertEquals(LiveEvent.SessionEnding, socket.events.last())
    }

    @Test fun emptyTurnCompleteAfterToolCallDoesNotFinishTurnBeforeModelReply() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        socket.listener.received("""{"setupComplete":{}}""")
        socket.listener.received("""{"serverContent":{"inputTranscription":{"text":"Save a note"}}}""")
        socket.listener.received("""{"toolCall":{"functionCalls":[{"id":"c1","name":"take_note","args":{"text":"hello"}}]}}""")
        socket.listener.received("""{"serverContent":{"turnComplete":true}}""")
        assertFalse(socket.events.contains(LiveEvent.Done))
        socket.listener.received("""{"serverContent":{"outputTranscription":{"text":"Note saved."}}}""")
        socket.listener.received("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(LiveEvent.Done, socket.events.last())
    }
}
