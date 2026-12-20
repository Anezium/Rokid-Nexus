package com.anezium.rokidbus.codex

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexClientTest {
    private class FakeWire(val respond: (String, JSONObject) -> JSONObject?) : Wire {
        override val incoming = Channel<String>(16)
        val sent = mutableListOf<JSONObject>()

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            sent.add(frame)
            if (frame.has("method") && frame.has("id")) {
                val method = frame.getString("method")
                val result = if (method == "initialize") JSONObject() else respond(method, frame.getJSONObject("params"))
                if (result == null) incoming.close()
                else incoming.trySend(JSONObject().put("id", frame.get("id")).put("result", result).toString())
            }
            return true
        }

        override fun close() { incoming.close() }
    }

    @Test fun resumeLoadsOnlyTheRequestedPageAndMatchesAnswersByTurn() = runBlocking {
        val wire = FakeWire { method, params ->
            assertEquals("t", params.getString("threadId"))
            when (method) {
                "thread/resume" -> {
                    assertTrue(params.getBoolean("excludeTurns"))
                    JSONObject("""{"thread":{"id":"t"}}""")
                }
                "thread/turns/list" -> {
                    assertEquals("full", params.getString("itemsView"))
                    assertEquals("older", params.getString("cursor"))
                    JSONObject("""{"data":[
                        {"id":"a","status":"inProgress","items":[{"type":"agentMessage","text":"draft"}]},
                        {"id":"b","status":"completed","items":[
                            {"type":"agentMessage","phase":"final_answer","text":"done"},
                            {"type":"agentMessage","phase":"commentary","text":"progress"}]},
                        {"id":"c","status":"failed","items":[{"type":"agentMessage","text":"partial"}]}
                    ]}""")
                }
                else -> error(method)
            }
        }
        CodexClient.initialize(this, wire) {}.use {
            it.resume("t")
            val turns = it.history("t", "older").turns
            assertEquals(listOf(null, "done", null), turns.map { turn -> turn.answer })
            assertEquals(TurnRef("t", "b"), turns[1].ref)
        }
    }

    @Test fun recoverySkipsAnEmptyPageAndNeverReturnsANewerAnswer() = runBlocking {
        val wire = FakeWire { method, params ->
            assertEquals("thread/turns/list", method)
            when (params.optString("cursor")) {
                "" -> JSONObject("""{"data":[],"nextCursor":"page2"}""")
                "page2" -> JSONObject("""{"data":[{"id":"new","status":"completed","items":[]}],"nextCursor":"page3"}""")
                else -> JSONObject("""{"data":[{"id":"old","status":"completed","items":[{"type":"agentMessage","text":"old result"}]}]}""")
            }
        }
        CodexClient.initialize(this, wire) {}.use {
            assertEquals("old result", it.recover(TurnRef("t", "old"))?.answer)
            assertNull(it.recover(TurnRef("t", "missing")))
        }
    }

    @Test fun staleResumeAndRepeatedCursorFailClosed() = runBlocking {
        val wire = FakeWire { method, _ ->
            if (method == "thread/resume") JSONObject("""{"thread":{"id":"other"}}""")
            else JSONObject().put("data", JSONArray()).put("nextCursor", "stale")
        }
        CodexClient.initialize(this, wire) {}.use {
            assertTrue(runCatching { it.resume("t") }.exceptionOrNull() is IOException)
            assertTrue(runCatching { it.history("t", "stale") }.exceptionOrNull() is IOException)
        }
    }

    @Test fun resumedSnapshotsReplaceTextAndLateDeltasCannotChangeACompletedItem() {
        val preview = TurnPreview(TurnRef("t", "u"))
        fun event(method: String, data: String, turn: String = "u"): String? =
            preview.accept(JSONObject().put("method", method).put("params", JSONObject(data)
                .put("threadId", "t").put("turnId", turn)))
        val start = """{"item":{"type":"agentMessage","id":"i","text":"hello"}}"""
        val delta = """{"itemId":"i","delta":" world"}"""
        assertEquals("hello", event("item/started", start))
        assertNull(event("item/agentMessage/delta", delta, "other"))
        assertNull(event("item/started", start))
        assertEquals("hello world", event("item/agentMessage/delta", delta))
        assertNull(event("item/started", start.replace("hello", "hello world")))
        assertEquals("done", event("item/completed", start.replace("hello", "done")))
        assertNull(event("item/agentMessage/delta", delta))
        assertNull(event("turn/completed", """{"turn":{"id":"u"}}"""))
        assertNull(event("item/started", start.replace("hello", "late")))
    }

    @Test fun lostAcknowledgementNeverReplaysThePrompt() = runBlocking {
        val wire = FakeWire { _, _ -> null }
        CodexClient.initialize(this, wire) {}.use {
            assertTrue(runCatching { it.submit("t", "hello") }.exceptionOrNull() is IOException)
            assertEquals(1, wire.sent.count { frame -> frame.optString("method") == "turn/start" })
        }
    }

    @Test fun controlRequestsAreScopedToOneTurn() = runBlocking {
        val wire = FakeWire { method, params ->
            assertEquals("t", params.getString("threadId"))
            when (method) {
                "turn/start" -> JSONObject("""{"turn":{"id":"v"}}""")
                "turn/steer" -> JSONObject().put("turnId", params.getString("expectedTurnId"))
                "turn/interrupt" -> JSONObject().also { assertEquals("v", params.getString("turnId")) }
                else -> error(method)
            }
        }
        CodexClient.initialize(this, wire) {}.use {
            val ref = it.submit("t", "one")
            it.steer(ref, "two")
            it.interrupt(ref)
        }
    }

    @Test fun socketDeclinesServerRequestsAndDeliversOnlyNotifications() = runBlocking {
        MockWebServer().use { server ->
            val answers = Channel<JSONObject>(4)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = JSONObject(text)
                    when (frame.optString("method")) {
                        "initialize" -> webSocket.send(JSONObject().put("id", frame.get("id"))
                            .put("result", JSONObject()).toString())
                        "initialized" -> {
                            webSocket.send("""{"method":"item/commandExecution/requestApproval","id":9}""")
                            webSocket.send("""{"method":"turn/completed","params":{}}""")
                        }
                        else -> answers.trySend(frame)
                    }
                }
            }))
            server.start()
            val events = Channel<String>(4)
            CodexClient.remote(this, "ws://127.0.0.1:${server.port}", "fixture") {
                events.trySend(it.getString("method"))
            }.use {
                withTimeout(5_000) {
                    val reply = answers.receive()
                    assertEquals(9, reply.getInt("id"))
                    assertEquals(-32601, reply.getJSONObject("error").getInt("code"))
                    assertEquals("turn/completed", events.receive())
                }
                assertEquals("Bearer fixture", server.takeRequest().getHeader("Authorization"))
            }
        }
    }

    @Test fun rejectUnencryptedNetworkAndCredentialsInUrl() = runBlocking {
        for (url in listOf("ws://192.0.2.1:8080", "wss://user@host", "wss://host?key=test")) {
            assertTrue(runCatching { CodexClient.remote(this, url, "") }.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
