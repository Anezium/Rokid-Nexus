package com.anezium.rokidbus.plugin.assistant

import org.json.JSONArray
import org.json.JSONObject

enum class AgentTaskStatus(val wireValue: String, val label: String) {
    RUNNING("running", "Running"),
    COMPLETED("completed", "Ready"),
    FAILED("failed", "Failed"),
    CANCELLED("cancelled", "Stopped"),
    INTERRUPTED("interrupted", "Interrupted"),
    ;

    val isRunning: Boolean
        get() = this == RUNNING

    val isTerminal: Boolean
        get() = !isRunning

    companion object {
        fun fromWireValue(value: String?): AgentTaskStatus? =
            entries.firstOrNull { it.wireValue == value }
    }
}

data class AgentTaskStep(
    val label: String,
    val atMs: Long,
)

/**
 * One background task delegated by Assistant to a local or remote sub-agent.
 *
 * [summary] is the plain, glasses-ready digest shown inside a Nexus notice band (max 900 chars).
 * [report] keeps the full synthesis, caveats, and source URLs for the phone screen and follow-up
 * turns with the main Assistant.
 */
data class AgentTask(
    val id: String,
    val title: String,
    val prompt: String,
    val contextSummary: String? = null,
    val backendId: String = LOCAL_BACKEND_ID,
    val providerId: String = "",
    val modelId: String = "",
    val accountScope: String? = null,
    val status: AgentTaskStatus = AgentTaskStatus.RUNNING,
    val currentStep: String? = null,
    val steps: List<AgentTaskStep> = emptyList(),
    val summary: String? = null,
    val report: String? = null,
    val errorMessage: String? = null,
    val unread: Boolean = false,
    val createdAtMs: Long,
    val updatedAtMs: Long = createdAtMs,
    val completedAtMs: Long? = null,
) {
    fun hudPreview(): String {
        val raw = when (status) {
            AgentTaskStatus.COMPLETED -> summary ?: report ?: "Done"
            AgentTaskStatus.FAILED -> errorMessage ?: "Task failed"
            AgentTaskStatus.CANCELLED -> "Stopped"
            AgentTaskStatus.INTERRUPTED -> "Interrupted before finishing"
            AgentTaskStatus.RUNNING -> currentStep ?: "Working…"
        }
        return raw.lineSequence()
            .map(String::trim)
            .firstOrNull(String::isNotEmpty)
            .orEmpty()
            .truncateAtWordBoundary(MAX_PREVIEW_CHARS)
    }

    fun hudNoticeBody(): String {
        val text = when (status) {
            AgentTaskStatus.COMPLETED -> summary?.takeIf(String::isNotBlank)
                ?: report?.let(::formatHudSummary)
                ?: "Done."
            AgentTaskStatus.FAILED -> errorMessage?.takeIf(String::isNotBlank)
                ?: "The background task could not be completed."
            AgentTaskStatus.CANCELLED -> "This background task was stopped."
            AgentTaskStatus.INTERRUPTED -> "This task was interrupted when Assistant restarted."
            AgentTaskStatus.RUNNING -> currentStep ?: "Working…"
        }
        return text.trim().truncateAtWordBoundary(MAX_HUD_NOTICE_BODY_CHARS)
    }

    companion object {
        const val LOCAL_BACKEND_ID = "local"
        const val MAX_TITLE_CHARS = 60
        const val MAX_PROMPT_CHARS = 2_000
        const val MAX_CONTEXT_CHARS = 1_500
        const val MAX_STEP_LABEL_CHARS = 80
        const val MAX_STEPS = 24
        const val MAX_SUMMARY_CHARS = 900
        const val MAX_REPORT_CHARS = 16_000
        const val MAX_ERROR_CHARS = 240
        const val MAX_PREVIEW_CHARS = 120
        const val MAX_HUD_NOTICE_BODY_CHARS = 960

        fun normalizeTitle(raw: String, fallbackPrompt: String): String {
            val source = raw.trim().ifBlank { fallbackPrompt.trim() }
            val singleLine = source.replace(Regex("\\s+"), " ").trim()
            return singleLine.truncateAtWordBoundary(MAX_TITLE_CHARS).ifBlank { "Background task" }
        }

        fun normalizeStepLabel(raw: String): String =
            raw.replace(Regex("\\s+"), " ").trim().truncateAtWordBoundary(MAX_STEP_LABEL_CHARS)
    }
}

internal data class ParsedSubAgentAnswer(
    val summary: String,
    val report: String,
)

/**
 * Splits a sub-agent reply into a concise HUD summary and a detailed phone report.
 *
 * The prompt asks for explicit `SUMMARY:` and `DETAILS:` sections, but any provider may still
 * answer in plain prose; in that case the full text becomes the report and a bounded plain-text
 * digest becomes the HUD summary.
 */
internal fun parseSubAgentAnswer(rawText: String): ParsedSubAgentAnswer {
    val cleaned = stripCitationMarkup(rawText).trim()
    if (cleaned.isEmpty()) return ParsedSubAgentAnswer(summary = "", report = "")

    val summaryMarker = Regex("(?im)^\\s*(?:#{1,3}\\s*)?(?:\\*\\*)?SUMMARY\\s*:(?:\\*\\*)?\\s*$")
    val detailsMarker = Regex("(?im)^\\s*(?:#{1,3}\\s*)?(?:\\*\\*)?DETAILS\\s*:(?:\\*\\*)?\\s*$")
    val inlineSummary = Regex("(?im)^\\s*(?:#{1,3}\\s*)?(?:\\*\\*)?SUMMARY\\s*:(?:\\*\\*)?\\s*(.+)$")
    val inlineDetails = Regex("(?im)^\\s*(?:#{1,3}\\s*)?(?:\\*\\*)?DETAILS\\s*:(?:\\*\\*)?\\s*(.+)$")

    val summaryHeader = summaryMarker.find(cleaned) ?: inlineSummary.find(cleaned)
    val detailsHeader = detailsMarker.find(cleaned) ?: inlineDetails.find(cleaned)

    val rawSummary: String
    val rawDetails: String
    if (summaryHeader != null && detailsHeader != null && summaryHeader.range.first < detailsHeader.range.first) {
        val summaryStart = if (summaryHeader.groups.size > 1 && summaryHeader.groups[1] != null) {
            summaryHeader.groups[1]!!.range.first
        } else {
            summaryHeader.range.last + 1
        }
        val detailsStart = if (detailsHeader.groups.size > 1 && detailsHeader.groups[1] != null) {
            detailsHeader.groups[1]!!.range.first
        } else {
            detailsHeader.range.last + 1
        }
        rawSummary = cleaned.substring(summaryStart, detailsHeader.range.first).trim()
        rawDetails = cleaned.substring(detailsStart).trim()
    } else if (summaryHeader != null && detailsHeader == null) {
        val summaryStart = if (summaryHeader.groups.size > 1 && summaryHeader.groups[1] != null) {
            summaryHeader.groups[1]!!.range.first
        } else {
            summaryHeader.range.last + 1
        }
        rawSummary = cleaned.substring(summaryStart).trim()
        rawDetails = rawSummary
    } else {
        rawSummary = cleaned
        rawDetails = cleaned
    }

    val summary = formatHudSummary(rawSummary.ifBlank { rawDetails })
    val report = rawDetails.ifBlank { rawSummary }.take(AgentTask.MAX_REPORT_CHARS).trim()
    return ParsedSubAgentAnswer(
        summary = summary.ifBlank { formatHudSummary(report) },
        report = report.ifBlank { summary },
    )
}

internal fun formatHudSummary(raw: String): String =
    stripHudMarkdown(stripCitationMarkup(raw))
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
        .truncateAtWordBoundary(AgentTask.MAX_SUMMARY_CHARS)

internal fun AgentTask.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("title", title)
    .put("prompt", prompt)
    .put("backendId", backendId)
    .put("providerId", providerId)
    .put("modelId", modelId)
    .put("status", status.wireValue)
    .put("unread", unread)
    .put("createdAtMs", createdAtMs)
    .put("updatedAtMs", updatedAtMs)
    .apply {
        contextSummary?.let { put("contextSummary", it) }
        accountScope?.let { put("accountScope", it) }
        currentStep?.let { put("currentStep", it) }
        summary?.let { put("summary", it) }
        report?.let { put("report", it) }
        errorMessage?.let { put("errorMessage", it) }
        completedAtMs?.let { put("completedAtMs", it) }
        put(
            "steps",
            JSONArray().apply {
                steps.takeLast(AgentTask.MAX_STEPS).forEach { step ->
                    put(JSONObject().put("label", step.label).put("atMs", step.atMs))
                }
            },
        )
    }

internal fun agentTaskFromJson(value: JSONObject): AgentTask? {
    val id = value.optString("id").trim().takeIf(String::isNotEmpty) ?: return null
    val prompt = value.optString("prompt").trim().takeIf(String::isNotEmpty) ?: return null
    val status = AgentTaskStatus.fromWireValue(value.optString("status")) ?: return null
    val createdAtMs = value.optLong("createdAtMs", 0L).takeIf { it > 0L } ?: return null
    val updatedAtMs = value.optLong("updatedAtMs", createdAtMs).coerceAtLeast(createdAtMs)
    val stepsJson = value.optJSONArray("steps")
    val steps = buildList {
        if (stepsJson != null) {
            for (index in 0 until stepsJson.length()) {
                val item = stepsJson.optJSONObject(index) ?: continue
                val label = item.optString("label").trim()
                if (label.isNotEmpty()) {
                    add(AgentTaskStep(label.take(AgentTask.MAX_STEP_LABEL_CHARS), item.optLong("atMs", createdAtMs)))
                }
            }
        }
    }.takeLast(AgentTask.MAX_STEPS)
    val completedAtMs = if (value.has("completedAtMs") && !value.isNull("completedAtMs")) {
        value.optLong("completedAtMs", 0L).takeIf { it > 0L }
    } else {
        null
    }
    return AgentTask(
        id = id,
        title = AgentTask.normalizeTitle(value.optString("title"), prompt),
        prompt = prompt.take(AgentTask.MAX_PROMPT_CHARS),
        contextSummary = value.opt("contextSummary")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_CONTEXT_CHARS),
        backendId = value.optString("backendId").trim().ifBlank { AgentTask.LOCAL_BACKEND_ID },
        providerId = value.optString("providerId").trim(),
        modelId = value.optString("modelId").trim(),
        accountScope = value.opt("accountScope")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty),
        status = status,
        currentStep = value.opt("currentStep")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_STEP_LABEL_CHARS),
        steps = steps,
        summary = value.opt("summary")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_SUMMARY_CHARS),
        report = value.opt("report")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_REPORT_CHARS),
        errorMessage = value.opt("errorMessage")?.takeIf { it != JSONObject.NULL }?.toString()
            ?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_ERROR_CHARS),
        unread = value.optBoolean("unread", false),
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        completedAtMs = completedAtMs,
    )
}
