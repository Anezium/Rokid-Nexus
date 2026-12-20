package com.anezium.rokidbus.codex

import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import org.json.JSONArray
import org.json.JSONObject

data class TurnRef(val threadId: String, val turnId: String)
data class SavedTurn(val ref: TurnRef, val status: String, val answer: String?)
data class TurnPage(val turns: List<SavedTurn>, val nextCursor: String?)
data class ThreadSummary(val id: String, val title: String?, val status: String)
data class ThreadPage(val threads: List<ThreadSummary>, val nextCursor: String?)

/** The stable app-server v2 subset shared by a remote connection and a private child. */
class CodexClient private constructor(private val rpc: CodexRpc) : Closeable {
    companion object {
        suspend fun remote(
            scope: CoroutineScope,
            endpoint: String,
            token: String,
            onEvent: (JSONObject) -> Unit = {},
        ): CodexClient {
            val wire = SocketWire()
            try {
                wire.connect(endpoint, token)
            } catch (failure: Throwable) {
                wire.close()
                throw failure
            }
            return initialize(scope, wire, onEvent)
        }

        /** Takes ownership of the child. Its stderr must be redirected separately. */
        suspend fun child(
            scope: CoroutineScope,
            process: Process,
            onEvent: (JSONObject) -> Unit = {},
        ): CodexClient = initialize(scope, ProcessWire(process, scope), onEvent)

        internal suspend fun initialize(scope: CoroutineScope, wire: Wire, event: (JSONObject) -> Unit): CodexClient {
            val rpc = CodexRpc(wire, scope, event)
            try {
                val info = JSONObject().put("name", "nexus_codex").put("version", "0.1.0")
                rpc.request("initialize", JSONObject().put("clientInfo", info))
                rpc.send(JSONObject().put("method", "initialized").put("params", JSONObject()))
                return CodexClient(rpc)
            } catch (failure: Throwable) {
                rpc.close()
                throw failure
            }
        }
    }

    suspend fun threads(cwd: String, cursor: String? = null): ThreadPage {
        require(cwd.isNotBlank())
        val params = JSONObject().put("cwd", cwd).put("limit", 30).put("sortKey", "updated_at")
            .put("sourceKinds", JSONArray(listOf("cli", "vscode", "appServer", "exec", "unknown")))
        if (cursor != null) params.put("cursor", cursor)
        val result = rpc.request("thread/list", params)
        val data = result.getJSONArray("data")
        if (data.length() > 30) throw IOException("Oversized session page")
        return ThreadPage((0 until data.length()).map { index ->
            val thread = data.getJSONObject(index)
            val title = thread.opt("name") as? String ?: thread.opt("preview") as? String
            ThreadSummary(thread.id(), title?.take(240), thread.getJSONObject("status").getString("type"))
        }, result.nextCursor(cursor))
    }

    suspend fun startThread(cwd: String): String {
        require(cwd.isNotBlank())
        val result = rpc.request("thread/start", JSONObject().put("cwd", cwd)
            .put("sandbox", "read-only").put("approvalPolicy", "untrusted"))
        return result.getJSONObject("thread").id()
    }

    suspend fun resume(threadId: String) {
        val result = rpc.request("thread/resume", thread(threadId).put("excludeTurns", true)
            .put("sandbox", "read-only").put("approvalPolicy", "untrusted"))
        if (result.getJSONObject("thread").id() != threadId) throw IOException("Wrong resumed thread")
    }

    suspend fun readStatus(threadId: String): String {
        val result = rpc.request("thread/read", thread(threadId).put("includeTurns", false)).getJSONObject("thread")
        if (result.id() != threadId) throw IOException("Wrong thread")
        return result.getJSONObject("status").getString("type")
    }

    /** Fetch a bounded page on demand. A missing turn never means the work failed. */
    suspend fun history(threadId: String, cursor: String? = null): TurnPage {
        val params = thread(threadId).put("itemsView", "full").put("limit", 10).put("sortDirection", "desc")
        if (cursor != null) params.put("cursor", cursor)
        val result = rpc.request("thread/turns/list", params)
        val data = result.getJSONArray("data")
        if (data.length() > 10) throw IOException("Oversized turn page")
        val turns = (0 until data.length()).map { i ->
            val turn = data.getJSONObject(i)
            val items = turn.getJSONArray("items")
            val status = turn.getString("status")
            var answer: String? = null
            if (status == "completed") {
                for (j in 0 until items.length()) {
                    val item = items.getJSONObject(j)
                    if (item.optString("type") == "agentMessage" &&
                        (item.isNull("phase") || item.optString("phase") == "final_answer")) {
                        answer = item.opt("text") as? String
                    }
                }
            }
            SavedTurn(TurnRef(threadId, turn.id()), status, answer)
        }
        return TurnPage(turns, result.nextCursor(cursor))
    }

    /** A receipt is scoped to the original connection profile by the caller. Never start a replacement turn. */
    suspend fun recover(ref: TurnRef): SavedTurn? {
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(6) {
            val page = history(ref.threadId, cursor)
            val matches = page.turns.filter { it.ref == ref }
            if (matches.size > 1) throw IOException("Ambiguous turn")
            matches.singleOrNull()?.let { return it }
            val next = page.nextCursor ?: return null
            if (!cursors.add(next)) throw IOException("Repeated history cursor")
            cursor = next
        }
        return null
    }

    suspend fun submit(threadId: String, prompt: String): TurnRef {
        val result = rpc.request("turn/start", input(threadId, prompt))
        return TurnRef(threadId, result.getJSONObject("turn").id())
    }

    suspend fun steer(ref: TurnRef, prompt: String) {
        val result = rpc.request("turn/steer", input(ref.threadId, prompt).put("expectedTurnId", ref.turnId))
        if (result.opt("turnId") != ref.turnId) throw IOException("Wrong steered turn")
    }

    suspend fun interrupt(ref: TurnRef) {
        rpc.request("turn/interrupt", thread(ref.threadId).put("turnId", ref.turnId))
    }

    override fun close() = rpc.close()

    private fun thread(id: String) = JSONObject().put("threadId", id.also { require(it.isNotBlank()) })

    private fun input(id: String, text: String): JSONObject {
        require(text.isNotBlank() && text.length <= 16_000)
        return thread(id).put("input", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
    }

    private fun JSONObject.id() = (opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 }
        ?: throw IOException("Missing or invalid server identifier")

    private fun JSONObject.nextCursor(previous: String?): String? {
        if (isNull("nextCursor")) return null
        return (opt("nextCursor") as? String)?.takeIf { it != previous && it.length in 1..8192 }
            ?: throw IOException("Invalid page cursor")
    }
}
