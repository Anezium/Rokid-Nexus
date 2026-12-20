package com.anezium.rokidbus.codex

import org.json.JSONObject

/**
 * One turn on one connection. A resumed item/started carries its text so far.
 * Render replacements, never append a replay to the previously displayed text.
 * The saved turn remains authoritative for completion and its final answer.
 */
class TurnPreview(private val ref: TurnRef) {
    private var itemId: String? = null
    private var text = ""
    private var itemComplete = false
    private var finished = false

    /** Returns a changed preview, or null when the screen should stay as it is. */
    fun accept(event: JSONObject): String? {
        val params = event.optJSONObject("params") ?: return null
        if (finished || params.opt("threadId") != ref.threadId) return null
        val method = event.optString("method")
        if (method == "turn/completed" && params.optJSONObject("turn")?.opt("id") == ref.turnId) {
            finished = true
            return null
        }
        if (params.opt("turnId") != ref.turnId) return null
        val replacement = when (method) {
            "item/started", "item/completed" -> {
                val item = params.optJSONObject("item") ?: return null
                if (item.opt("type") != "agentMessage") return null
                val id = item.opt("id") as? String ?: return null
                val snapshot = item.opt("text") as? String ?: return null
                if (itemId == id && itemComplete) return null
                itemId = id
                itemComplete = method == "item/completed"
                snapshot
            }
            "item/agentMessage/delta" -> {
                if (itemComplete || itemId == null || params.opt("itemId") != itemId) return null
                text + (params.opt("delta") as? String ?: return null)
            }
            else -> return null
        }.takeLast(16_000)
        if (replacement == text) return null
        text = replacement
        return text
    }
}
