package com.anezium.rokidbus.codex

import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** The same fixed Responses stream drives the desktop test and the optional phone probe. */
object OfflineTurn {
    private fun nowMs() = System.nanoTime() / 1_000_000L

    suspend fun verifyTurn(
        home: File,
        project: File,
        stage: (String) -> Unit,
        server: () -> Process,
    ): String = coroutineScope {
        MockWebServer().use { provider ->
            provider.start(InetAddress.getByName("127.0.0.1"), 0)
            File(home, "config.toml").writeText("""
                model_provider = "fixture"
                model = "gpt-5"
                [analytics]
                enabled = false
                [model_providers.fixture]
                name = "fixture"
                base_url = "http://127.0.0.1:${provider.port}/v1"
                wire_api = "responses"
                requires_openai_auth = false
                request_max_retries = 0
                stream_max_retries = 0
            """.trimIndent())
            val item = """{"type":"message","id":"msg_1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"probe-ok"}]}"""
            val events = listOf(
                """{"type":"response.created","response":{"id":"resp_1"}}""",
                """{"type":"response.output_item.added","output_index":0,"item":$item}""",
                """{"type":"response.output_item.done","output_index":0,"item":$item}""",
                """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[$item]}}""",
            )
            provider.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(events.joinToString("") { "data: $it\n\n" }))
            val start = nowMs()
            stage("initialize")
            val first = server()
            val done = CompletableDeferred<TurnRef>()
            val ref = CodexClient.child(this, first) { event ->
                if (event.optString("method") == "turn/completed") {
                    val params = event.getJSONObject("params")
                    done.complete(TurnRef(params.getString("threadId"), params.getJSONObject("turn").getString("id")))
                }
            }.use { client ->
                stage("thread/start")
                val id = client.startThread(project.absolutePath)
                stage("turn/start")
                val ref = client.submit(id, "Return probe-ok")
                stage("turn/completed")
                check(done.await() == ref)
                stage("verify answer")
                check(client.recover(ref)?.answer == "probe-ok")
                ref
            }
            stage("stop")
            check(first.waitFor(5, TimeUnit.SECONDS))
            val restart = nowMs()
            stage("restart")
            CodexClient.child(this, server()).use { client ->
                stage("resume")
                client.resume(ref.threadId)
                stage("recover")
                check(client.threads(project.absolutePath).threads.any { it.id == ref.threadId })
                check(client.recover(ref)?.answer == "probe-ok")
            }
            check(provider.requestCount == 1)
            "PASS simulated turn ${restart - start} ms, recovery ${nowMs() - restart} ms, one loopback request"
        }
    }
}
