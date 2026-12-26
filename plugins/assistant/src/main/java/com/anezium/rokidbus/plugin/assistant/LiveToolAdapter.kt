package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.shared.skills.CanonicalJson
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class LiveToolEvent(val summary: String, val choices: AssistantSkillMemory.PendingChoices? = null)

/** Live declares tools once. Resolve the current validated index at search time so an
 * initial background check or an edit to an unused folder need not restart the session. */
internal class LiveWorkspace(
    initial: WorkspaceTurnAccess?,
    private val renew: (WorkspaceTurnAccess?) -> WorkspaceTurnAccess?,
    private val search: SearchWorkspaceTool = SearchWorkspaceTool(),
) : AssistantToolDefinition by search {
    var turn = initial
        private set

    override fun bindToTurn(workspaceVersion: Pair<Long, Long>?, workspaceTurn: WorkspaceTurnAccess?) = this

    override fun isAvailable(context: AssistantToolAvailabilityContext) =
        context.session.active && context.provider.supportsTools && context.provider.supportsWorkspaceSearch

    fun nextTurn() {
        if (turn?.finalEffectsAllowed() != false) turn = renew(turn)
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
        if (turn?.isUsable() != true) nextTurn()
        val current = turn?.takeIf { it.isUsable() && it.hasSearchableText() }
            ?: return AssistantToolResult.Error(executionFailureCode)
        return search.bindToTurn(current.version, current).execute(call, arguments)
    }
}

internal class LiveToolAdapter(
    private val registry: AssistantToolRegistry,
    private val memory: AssistantSkillMemory,
    private val workspace: LiveWorkspace? = null,
    private val advance: () -> Unit = {},
) {
    private val features = AssistantProviderFeatures(true, true)
    private var turn = registry.newExecutionPhase(features)
    private val actions = mutableSetOf<Pair<String, String>>()
    private val seen = mutableSetOf<String>()
    val names get() = turn.availableDefinitions.map { it.name }

    fun valid(): Boolean = workspace?.turn?.finalEffectsAllowed() != false

    fun nextTurn(preserveActions: Boolean = false) {
        if (!preserveActions) {
            seen.clear()
            actions.clear()
        }
        advance()
        workspace?.nextTurn()
        memory.endTurn()
        turn = registry.newExecutionPhase(features)
    }

    fun declarations(engine: LiveEngine) = JSONArray().apply {
        turn.availableDefinitions.forEach { tool ->
            val schema = tool.parametersSchema.toJsonObject()
            if (engine == LiveEngine.GEMINI_LIVE) sanitizeGemini(schema)
            val omit = engine == LiveEngine.GEMINI_LIVE && (schema.optJSONObject("properties")?.length() ?: 0) == 0
            put(liveJson(
                "type" to "function".takeIf { engine == LiveEngine.OPENAI_REALTIME },
                "name" to tool.name, "description" to tool.description, "parameters" to schema.takeUnless { omit },
            ))
        }
    }

    suspend fun execute(
        call: AssistantToolCall,
        dispatched: () -> Unit = {},
        event: (LiveToolEvent) -> Unit,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        workspace?.turn?.beforeSend(false)
        if (call.callId.length !in 1..128 || call.argumentsJson.length > 65536 ||
            seen.size >= 1024 || !seen.add(call.callId)
        ) return liveJson("ok" to false, "code" to TOOL_ERROR_INVALID_CALL)
        // Plugin operations may normally run more than once. A retried Live action, even with
        // a different call id, must not dispatch another write after a barge-in.
        var action: Pair<String, String>? = null
        val result = withTimeoutOrNull(20_000) {
            turn.execute(call) claim@{ arguments ->
                val key = call.name to CanonicalJson.write(arguments)
                if (!actions.add(key)) return@claim false
                action = key
                dispatched()
                true
            }
        } ?: return if (action != null) {
            liveJson("ok" to false, "status" to "outcome_unknown")
        } else liveJson("ok" to false, "code" to "timeout")
        currentCoroutineContext().ensureActive()
        val output = when (result) {
            is AssistantToolResult.Json -> JSONObject(result.text)
            is AssistantToolResult.Error -> (result.detailsJson?.let(::JSONObject) ?: JSONObject())
                .put("ok", false).put("code", result.code)
            is AssistantToolResult.Image -> liveJson("ok" to false, "code" to "unsupported_image")
        }
        val status = output.optString("status")
        // A timeout or unknown dispatch may already have changed the world. Only an
        // explicit no-effect outcome allows a retry of the same validated arguments.
        if (action != null && (status == "needs_input" || output.optString("dispatch") == "none" ||
                result is AssistantToolResult.Error && result.code in setOf("plugin_operation_unavailable", "camera_unavailable"))) {
            action?.let(actions::remove)
            turn.releaseUnexecutedAction(call.name)
        }
        val provider = output.optString("provider")
        val label = output.optString("operation").ifBlank { call.name.replace('_', ' ') }
        val summary = when {
            status == "needs_input" -> "Choose an option"
            status == "accepted" -> "Request sent"
            status == "failed" || !output.optBoolean("ok", true) -> "Request failed"
            status == "completed" -> output.optJSONObject("data")?.optString("summary").orEmpty().ifBlank { label }
            status.isNotEmpty() -> status.replace('_', ' ')
            else -> label
        }
        event(LiveToolEvent(listOf(provider, summary).filter(String::isNotBlank).joinToString(" · "),
            if (status == "needs_input") memory.hudChoices() else null))
        return output
    }

    fun select(token: String, index: Int): Pair<String, String>? {
        val pending = memory.hudChoices() ?: return null
        val label = memory.select(token, index) ?: return null
        return label to liveJson("selected" to label, "ref" to pending.references[index]).toString()
    }

    companion object {
        internal fun sanitizeGemini(schema: JSONObject) {
            schema.keys().asSequence().toList().filterNot {
                it in setOf("type", "description", "properties", "required", "items", "enum", "nullable",
                    "minimum", "maximum", "minItems", "maxItems", "minLength", "maxLength", "format")
            }.forEach { schema.remove(it) }
            schema.optJSONArray("type")?.let { types ->
                val values = List(types.length(), types::getString)
                schema.put("type", values.firstOrNull { it != "null" } ?: "string")
                if ("null" in values) schema.put("nullable", true)
            }
            if (schema.has("type")) schema.put("type", schema.getString("type").uppercase())
            schema.optJSONArray("enum")?.let { values ->
                val strings = List(values.length()) { values.opt(it) }.filterIsInstance<String>()
                if (strings.isEmpty()) schema.remove("enum") else schema.put("enum", JSONArray(strings))
            }
            schema.optJSONObject("items")?.let(::sanitizeGemini)
            schema.optJSONObject("properties")?.let { props ->
                props.keys().forEach { key -> props.optJSONObject(key)?.let(::sanitizeGemini) }
                schema.optJSONArray("required")?.let { fields ->
                    val required = List(fields.length(), fields::getString).filterNot {
                        props.optJSONObject(it)?.optBoolean("nullable") == true
                    }
                    if (required.isEmpty()) schema.remove("required") else schema.put("required", JSONArray(required))
                }
            }
        }
    }
}

internal const val END_LIVE = "end_live"
internal const val START_LIVE = "start_live"

internal val endLiveTool = VoiceSessionTool(
    END_LIVE,
    "Only when explicitly asked to end the Live voice session (stop live, end live, arrête le live, " +
        "that's all, hang up). Say a brief goodbye afterwards.",
) { AssistantToolResult.Json("""{"ok":true,"ending":true}""") }

internal data class TapTurnResult(
    val escalate: Boolean = false,
    val finalAnswer: String? = null,
    val pageEvent: AnswerEvent? = null,
) {
    fun finish(start: () -> Boolean, answer: (String) -> Unit, error: (String) -> Unit) {
        if (!escalate || start()) return
        if (finalAnswer.isNullOrBlank() || finalAnswer == SWITCHING_TO_LIVE) error("Live unavailable")
        else answer(finalAnswer)
    }
}

private const val SWITCHING_TO_LIVE = "Switching to Live."

internal class TapEscalation(
    workspaceEvidence: Boolean = false,
    untrustedProvider: Boolean = false,
) {
    @Volatile private var needsConsent = workspaceEvidence || untrustedProvider

    fun observeTool(name: String) {
        if (name != START_LIVE) needsConsent = true
    }

    /** Hosted provider tools (such as web search) surface only as Progress events. */
    fun observeProviderProgress() {
        needsConsent = true
    }

    @Volatile private var requested = false

    fun canStart(hasConfirmation: Boolean, hasChoices: Boolean) = requested && !needsConsent && !hasConfirmation && !hasChoices

    // A tool-only reply still needs a nonempty answer for conversation history.
    fun answer(text: String, hasChoices: Boolean, canGoLive: () -> Boolean): String =
        when {
            text.isNotBlank() || !requested || hasChoices -> text
            needsConsent -> "Tap Go Live to start continuous voice."
            canGoLive() -> SWITCHING_TO_LIVE
            else -> "Live unavailable"
        }

    fun request(): AssistantToolResult {
        requested = true
        if (needsConsent) return AssistantToolResult.Error("wearer_confirmation_required")
        return AssistantToolResult.Json("""{"ok":true}""")
    }
}

internal fun startLiveTool(enabled: () -> Boolean, current: () -> TapEscalation?) = VoiceSessionTool(
    START_LIVE,
    "Only when the wearer explicitly asks to switch to continuous Live voice mode. " +
        "Never for a casual mention of live. Acknowledge briefly.",
    enabled,
    current,
) { AssistantToolResult.Error("unavailable") }

internal class VoiceSessionTool(
    override val name: String,
    override val description: String,
    private val enabled: () -> Boolean = { true },
    private val current: (() -> TapEscalation?)? = null,
    private val run: () -> AssistantToolResult,
) : AssistantToolDefinition {
    override val parametersSchema = TAKE_PHOTO_PARAMETERS_SCHEMA
    override val sideEffecting = name != END_LIVE
    override val progressLabel: String? = null
    override fun isAvailable(context: AssistantToolAvailabilityContext) = context.session.active && enabled()

    override fun bindToTurn(workspaceVersion: Pair<Long, Long>?, workspaceTurn: WorkspaceTurnAccess?): AssistantToolDefinition {
        val turn = current?.invoke() ?: return this
        return VoiceSessionTool(name, description, enabled) {
            if (enabled() && current.invoke() === turn) turn.request() else AssistantToolResult.Error("unavailable")
        }
    }

    override fun validate(argumentsJson: String): AssistantToolValidation {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
        return if (args?.length() == 0) AssistantToolValidation.Valid(args) else AssistantToolValidation.Invalid()
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject) = run()
}

internal fun liveCameraTools(vision: LiveVisionController): List<AssistantToolDefinition> = buildList {
    add(LiveCameraTool(TAKE_PHOTO_TOOL_NAME, TAKE_PHOTO_TOOL_DESCRIPTION) {
        when {
            vision.streaming -> "already_watching"
            vision.photo() -> null
            else -> "camera_unavailable"
        }
    })
    if (vision.supportsStream) {
        add(LiveCameraTool("start_vision", "Watch continuously for one minute only on explicit request.") {
            vision.startStreamAndAwaitError()
        })
        add(LiveCameraTool("stop_vision", "Stop watching immediately on request.") {
            vision.stopStream()
            null
        })
    }
}

private class LiveCameraTool(
    override val name: String,
    override val description: String,
    private val error: suspend () -> String?,
) : AssistantToolDefinition {
    override val parametersSchema = TAKE_PHOTO_PARAMETERS_SCHEMA
    override val sideEffecting = true
    override val progressLabel: String? = null
    override fun isAvailable(context: AssistantToolAvailabilityContext) = context.session.active
    override fun validate(argumentsJson: String): AssistantToolValidation {
        val args = JSONObject(argumentsJson.ifBlank { "{}" })
        return if (args.length() == 0) AssistantToolValidation.Valid(args) else AssistantToolValidation.Invalid()
    }
    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult =
        error()?.let { AssistantToolResult.Error(it, """{"dispatch":"none"}""") }
            ?: AssistantToolResult.Json("""{"ok":true}""")
}
