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
    var queuedBytes = 0L
    override fun queueSize() = queuedBytes
    override fun open(url: String, headers: Map<String, String>, listener: LiveWebSocketClient.Listener): LiveSocket {
        this.url = url
        this.headers = headers
        this.listener = listener
        return this
    }
    fun start(transport: LiveSessionTransport, voice: String? = null) {
        transport.connect(LiveConfig("secret", "a/b", "prompt", true, liveArray(), voice), events::add)
        listener.opened()
        assertFalse(url.contains("secret"))
        assertFalse(sent.toString().contains("secret"))
    }
    override fun send(text: String) = queuedBytes < 1_048_576 && sent.add(JSONObject(text))
    override fun close() { closed = true }
}

class GeminiLiveTransportTest {
    private val update = """{"sessionResumptionUpdate":{"resumable":true,"newHandle":"ephemeral"}}"""
    private val away = """{"goAway":{}}"""
    private val ready = """{"setupComplete":{}}"""

    @Test fun congestionShedsVisionBeforeItCanFailTheAudioSession() {
        for (engine in LiveEngine.entries) {
            val socket = FakeLiveSocket()
            val transport = when (engine) {
                LiveEngine.GEMINI_LIVE -> GeminiLiveTransport(socket)
                LiveEngine.OPENAI_REALTIME -> OpenAiRealtimeTransport(socket)
            }
            socket.start(transport)
            val jpeg = byteArrayOf(1)
            socket.queuedBytes = 1_048_576L
            assertFalse(transport.streamFrame(jpeg))
            socket.queuedBytes = 256 * 1024L
            assertFalse(transport.streamFrame(jpeg))
            assertEquals(1, socket.sent.size)
            transport.audio(ByteArray(320))
            assertEquals(2, socket.sent.size)
            socket.queuedBytes--
            assertTrue(transport.streamFrame(jpeg))
            assertEquals(3, socket.sent.size)
            assertFalse(socket.closed)
            assertTrue(socket.events.isEmpty())
        }
    }

    @Test fun reconnectRetiresOnlyOldSocketAndPreservesVoiceAndReady() {
        val first = FakeLiveSocket()
        val second = FakeLiveSocket()
        val sockets = ArrayDeque(listOf(first, second))
        val transport = GeminiLiveTransport(LiveWebSocketClient { url, headers, listener ->
            sockets.removeFirst().open(url, headers, listener)
        }) { 0L }
        first.start(transport, "Aoede")
        assertEquals(0, first.sent.single().getJSONObject("setup").getJSONObject("sessionResumption").length())
        first.listener.received(ready)
        first.listener.received(update)
        first.listener.received(away)
        assertTrue(first.closed)
        first.listener.failed()
        first.listener.received(away)
        transport.audio(ByteArray(2))
        second.listener.opened()
        transport.audio(ByteArray(2))
        val setup = second.sent.single().getJSONObject("setup")
        assertEquals("ephemeral", setup.getJSONObject("sessionResumption").getString("handle"))
        assertEquals("Aoede", setup.getJSONObject("generationConfig").getJSONObject("speechConfig")
            .getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        second.listener.received(ready)
        assertEquals(listOf(LiveEvent.Ready), first.events)
        transport.audio(ByteArray(2))
        assertTrue(second.sent.last().has("realtimeInput"))
        second.listener.received(away)
        assertEquals(listOf(LiveEvent.Ready, LiveEvent.SessionEnding), first.events)
        assertTrue(second.closed)
    }

    @Test fun resumeForwardsPendingToolResultsAndUsesUpdatedHandleAfterCooldown() {
        var time = 0L
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket) { time }
        socket.start(transport)
        socket.listener.received(ready)
        socket.listener.received(update)
        socket.listener.received(away)
        transport.results(listOf(AssistantToolCall("id", "read", "{}") to liveJson("ok" to true)))
        socket.listener.opened()
        assertEquals(2, socket.sent.size)
        socket.listener.received(ready)
        assertTrue(socket.sent.last().has("toolResponse"))
        time += 10_000
        socket.listener.received(update.replace("ephemeral", "fresh"))
        socket.listener.received(away)
        socket.listener.opened()
        assertEquals("fresh", socket.sent.last().getJSONObject("setup").getJSONObject("sessionResumption").getString("handle"))
        socket.listener.received(ready)
        assertEquals(listOf(LiveEvent.Ready), socket.events)
        transport.close()
    }

    @Test fun goAwayWaitsForToolResponseAndFreshHandleAndResetsTurnState() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        val old = socket.listener
        old.received(ready)
        old.received(update)
        old.received("""{"sessionResumptionUpdate":{"resumable":false,"newHandle":""}}""")
        old.received("""{"toolCall":{"functionCalls":[{"id":"x","name":"read"}]}}""")
        old.received(away)
        transport.results(listOf(AssistantToolCall("x", "read", "{}") to liveJson()))
        assertTrue(socket.sent.last().has("toolResponse"))
        assertFalse(socket.closed)
        old.received(update)
        assertNotSame(old, socket.listener)
        socket.listener.opened()
        socket.listener.received(ready)
        socket.listener.received("""{"serverContent":{"turnComplete":true}}""")
        assertSame(LiveEvent.Done, socket.events.last())
        transport.close()
    }

    @Test fun goAwayDeadlineAndSocketLossEndPendingSession() {
        assertEquals(50_500L, goAwayDelayMs("55.5s"))
        assertEquals(115_000L, goAwayDelayMs("120s"))
        assertEquals(120_000L, goAwayDelayMs("300s"))
        assertEquals(10_000L, goAwayDelayMs("bad"))
        for (fail in listOf(false, true)) {
            val socket = FakeLiveSocket()
            val transport = GeminiLiveTransport(socket)
            val ending = java.util.concurrent.CountDownLatch(1)
            transport.connect(LiveConfig("", "", "", true, liveArray())) {
                if (it == LiveEvent.SessionEnding) ending.countDown()
            }
            socket.listener.received("""{"goAway":{"timeLeft":"1s"}}""")
            assertEquals(1L, ending.count)
            if (fail) socket.listener.failed()
            assertTrue(ending.await(3, java.util.concurrent.TimeUnit.SECONDS))
            transport.close()
        }
    }

    @Test fun failedReplacementRetriesOnlyOnceAndCloseCancelsRetry() {
        for (scenario in listOf("success", "failed", "close")) {
            val socket = FakeLiveSocket()
            val retried = java.util.concurrent.CountDownLatch(1)
            var attempts = 0
            val transport = GeminiLiveTransport(LiveWebSocketClient { url, headers, listener ->
                socket.open(url, headers, listener).also { if (++attempts == 3) retried.countDown() }
            })
            socket.start(transport)
            socket.listener.received(ready)
            socket.listener.received(update)
            socket.listener.received(away)
            val failed = socket.listener
            failed.received("""{"error":{"code":409}}""")
            failed.failed()
            if (scenario == "close") {
                transport.close()
                assertFalse(retried.await(800, java.util.concurrent.TimeUnit.MILLISECONDS))
            } else {
                assertTrue(retried.await(2, java.util.concurrent.TimeUnit.SECONDS))
                socket.listener.opened()
                if (scenario == "failed") socket.listener.failed() else socket.listener.received(ready)
                assertEquals(3, attempts)
                assertSame(if (scenario == "failed") LiveEvent.SessionEnding else LiveEvent.Ready, socket.events.last())
                transport.close()
            }
        }
    }

    @Test fun duplexAudioVisionAndFunctionCalls() {
        val socket = FakeLiveSocket()
        val transport = GeminiLiveTransport(socket)
        socket.start(transport)
        assertEquals("secret", socket.headers["x-goog-api-key"])
        val setup = socket.sent.single().getJSONObject("setup")
        assertFalse(setup.getJSONObject("generationConfig").has("speechConfig"))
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
        assertTrue(socket.events.last() is LiveEvent.Cancel)
        socket.listener.failed()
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
