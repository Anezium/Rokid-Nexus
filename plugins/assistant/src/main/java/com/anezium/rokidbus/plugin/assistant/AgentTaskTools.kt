package com.anezium.rokidbus.plugin.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val DELEGATE_TASK_TOOL_NAME = "delegate_task"
internal const val LIST_AGENT_TASKS_TOOL_NAME = "list_agent_tasks"
internal const val GET_AGENT_TASK_TOOL_NAME = "get_agent_task"
internal const val CANCEL_AGENT_TASK_TOOL_NAME = "cancel_agent_task"

internal val AGENT_TASK_TOOL_NAMES = setOf(
    DELEGATE_TASK_TOOL_NAME,
    LIST_AGENT_TASKS_TOOL_NAME,
    GET_AGENT_TASK_TOOL_NAME,
    CANCEL_AGENT_TASK_TOOL_NAME,
)

internal fun assistantAgentTaskTools(
    managerProvider: () -> AgentTaskManager,
    store: AgentTaskStore,
    enabled: () -> Boolean,
    webAccess: () -> SubAgentWebAccess,
    zoneId: () -> ZoneId = { ZoneId.systemDefault() },
): List<AssistantToolDefinition> = listOf(
    DelegateTaskTool(managerProvider, enabled, webAccess),
    ListAgentTasksTool(store, enabled, zoneId),
    GetAgentTaskTool(store, enabled),
    CancelAgentTaskTool(managerProvider, enabled),
)

internal class DelegateTaskTool(
    private val managerProvider: () -> AgentTaskManager,
    private val enabled: () -> Boolean,
    private val webAccess: () -> SubAgentWebAccess,
) : TextAssistantTool() {
    override val name = DELEGATE_TASK_TOOL_NAME

    // Read for each request: the wearer can change the background agent's provider at any time.
    override val description: String
        get() {
            val web = webAccess() != SubAgentWebAccess.NONE
            return "Delegate a complex, long, or multi-step task to a background sub-agent that works " +
                "independently and notifies the wearer when finished. Use this for " +
                (if (web) "thorough web research, " else "") +
                "multi-item comparisons, trip or project planning, synthesis across notes, " +
                "calendar, " + (if (web) "workspace, and web, " else "and workspace, ") +
                "or whenever the wearer asks to run a task in the " +
                "background. Do not use for quick questions or simple single-step actions. The " +
                "sub-agent has read-only tools only" + (if (web) "." else " and no web access.")
        }
    override val parametersSchema = AssistantToolJsonSchema(
        """{"type":"object","properties":{"title":{"type":"string","minLength":1,"maxLength":60,"description":"Short human-readable task title shown in the activity and completion notice"},"task":{"type":"string","minLength":1,"maxLength":2000,"description":"Complete, self-contained instructions for the sub-agent in the wearer's language"},"context":{"type":["string","null"],"maxLength":1500,"description":"Optional relevant facts from the current conversation"}},"required":["title","task","context"],"additionalProperties":false}""",
    )
    override val sideEffecting = true
    override val progressLabel = "Starting background agent…"
    override val executionFailureCode = "delegate_task_failed"

    override fun isAvailable(context: AssistantToolAvailabilityContext): Boolean =
        super.isAvailable(context) && enabled()

    override fun validate(argumentsJson: String): AssistantToolValidation {
        if (argumentsJson.length > 4_096) return AssistantToolValidation.Invalid()
        val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            ?: return AssistantToolValidation.Invalid()
        val allowed = setOf("title", "task", "context")
        if (!obj.keys().asSequence().all { it in allowed }) return AssistantToolValidation.Invalid()
        val title = (obj.opt("title") as? String)?.trim().orEmpty()
        val task = (obj.opt("task") as? String)?.trim().orEmpty()
        val rawContext = obj.opt("context")
        val context = when (rawContext) {
            null, JSONObject.NULL -> null
            is String -> rawContext.trim().takeIf(String::isNotEmpty)
            else -> return AssistantToolValidation.Invalid()
        }
        if (title.isEmpty() || title.length > AgentTask.MAX_TITLE_CHARS ||
            task.isEmpty() || task.length > AgentTask.MAX_PROMPT_CHARS ||
            (context != null && context.length > AgentTask.MAX_CONTEXT_CHARS)
        ) {
            return AssistantToolValidation.Invalid()
        }
        return AssistantToolValidation.Valid(
            JSONObject()
                .put("title", title)
                .put("task", task)
                .put("context", context ?: JSONObject.NULL),
        )
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
        val title = arguments.getString("title")
        val task = arguments.getString("task")
        val context = arguments.opt("context").takeUnless { it == JSONObject.NULL } as? String
        return when (val result = managerProvider().start(title, task, context)) {
            is AgentTaskStartResult.Started -> AssistantToolResult.Json(
                JSONObject()
                    .put("ok", true)
                    .put("task_id", result.task.id)
                    .put("title", result.task.title)
                    .put("status", result.task.status.wireValue)
                    .put(
                        "note",
                        "Background sub-agent is running. Confirm briefly in one short sentence; " +
                            "the wearer can close Assistant and will be notified when ready.",
                    )
                    .toString(),
            )
            is AgentTaskStartResult.Rejected -> AssistantToolResult.Error(
                code = result.code,
                detailsJson = JSONObject().put("message", result.message).toString(),
            )
        }
    }
}

internal class ListAgentTasksTool(
    private val store: AgentTaskStore,
    private val enabled: () -> Boolean,
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
) : TextAssistantTool() {
    override val name = LIST_AGENT_TASKS_TOOL_NAME
    override val description =
        "List recent and currently running background sub-agent tasks with their ids, titles, " +
            "statuses, and short previews."
    override val parametersSchema = AssistantToolJsonSchema(
        """{"type":"object","properties":{"limit":{"type":["integer","null"],"minimum":1,"maximum":15}},"required":["limit"],"additionalProperties":false}""",
    )
    override val sideEffecting = false
    override val progressLabel = "Checking background tasks…"
    override val executionFailureCode = "list_agent_tasks_failed"

    override fun isAvailable(context: AssistantToolAvailabilityContext): Boolean =
        super.isAvailable(context) && enabled()

    override fun validate(argumentsJson: String): AssistantToolValidation {
        if (argumentsJson.length > 512) return AssistantToolValidation.Invalid()
        val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            ?: return AssistantToolValidation.Invalid()
        if (!obj.keys().asSequence().all { it == "limit" }) return AssistantToolValidation.Invalid()
        val raw = obj.opt("limit")
        val limit = when (raw) {
            null, JSONObject.NULL -> DEFAULT_LIMIT
            is Int -> raw.takeIf { it in 1..MAX_LIMIT } ?: return AssistantToolValidation.Invalid()
            else -> return AssistantToolValidation.Invalid()
        }
        return AssistantToolValidation.Valid(JSONObject().put("limit", limit))
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
        val limit = arguments.optInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val zone = zoneId()
        val tasks = store.tasks().take(limit)
        val items = JSONArray().apply {
            tasks.forEach { task ->
                put(
                    JSONObject()
                        .put("id", task.id)
                        .put("title", task.title)
                        .put("status", task.status.wireValue)
                        .put("unread", task.unread)
                        .put("preview", task.hudPreview())
                        .put(
                            "updated_at",
                            DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                                Instant.ofEpochMilli(task.updatedAtMs).atZone(zone),
                            ),
                        )
                        .apply {
                            task.currentStep?.let { put("current_step", it) }
                        },
                )
            }
        }
        return AssistantToolResult.Json(
            JSONObject()
                .put("ok", true)
                .put("count", tasks.size)
                .put("tasks", items)
                .toString(),
        )
    }

    private companion object {
        const val DEFAULT_LIMIT = 8
        const val MAX_LIMIT = 15
    }
}

internal class GetAgentTaskTool(
    private val store: AgentTaskStore,
    private val enabled: () -> Boolean,
) : TextAssistantTool() {
    override val name = GET_AGENT_TASK_TOOL_NAME
    override val description =
        "Read the full result and details of a background sub-agent task by its task_id. " +
            "Call this when the wearer asks what a background task found or wants follow-up " +
            "work based on a task result."
    override val parametersSchema = AssistantToolJsonSchema(
        """{"type":"object","properties":{"task_id":{"type":"string","minLength":1,"maxLength":128}},"required":["task_id"],"additionalProperties":false}""",
    )
    override val sideEffecting = false
    override val progressLabel = "Reading task result…"
    override val executionFailureCode = "get_agent_task_failed"

    override fun isAvailable(context: AssistantToolAvailabilityContext): Boolean =
        super.isAvailable(context) && enabled()

    override fun validate(argumentsJson: String): AssistantToolValidation {
        if (argumentsJson.length > 512) return AssistantToolValidation.Invalid()
        val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            ?: return AssistantToolValidation.Invalid()
        if (!obj.keys().asSequence().all { it == "task_id" }) return AssistantToolValidation.Invalid()
        val taskId = (obj.opt("task_id") as? String)?.trim().orEmpty()
        if (taskId.isEmpty() || taskId.length > 128) return AssistantToolValidation.Invalid()
        return AssistantToolValidation.Valid(JSONObject().put("task_id", taskId))
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
        val taskId = arguments.getString("task_id")
        val task = store.task(taskId)
            ?: return AssistantToolResult.Error("task_not_found")
        if (task.unread && task.status.isTerminal) {
            store.markRead(taskId)
        }
        return AssistantToolResult.Json(
            JSONObject()
                .put("ok", true)
                .put("id", task.id)
                .put("title", task.title)
                .put("status", task.status.wireValue)
                .apply {
                    task.currentStep?.let { put("current_step", it) }
                    task.summary?.let { put("summary", it) }
                    task.report?.let { put("report", it.take(MAX_REPORT_RETURN_CHARS)) }
                    task.errorMessage?.let { put("error", it) }
                }
                .toString(),
        )
    }

    private companion object {
        const val MAX_REPORT_RETURN_CHARS = 8_000
    }
}

internal class CancelAgentTaskTool(
    private val managerProvider: () -> AgentTaskManager,
    private val enabled: () -> Boolean,
) : TextAssistantTool() {
    override val name = CANCEL_AGENT_TASK_TOOL_NAME
    override val description =
        "Stop a currently running background sub-agent task. Pass task_id if known, or null " +
            "when only one background task is running."
    override val parametersSchema = AssistantToolJsonSchema(
        """{"type":"object","properties":{"task_id":{"type":["string","null"],"maxLength":128}},"required":["task_id"],"additionalProperties":false}""",
    )
    override val sideEffecting = true
    override val progressLabel = "Stopping background task…"
    override val executionFailureCode = "cancel_agent_task_failed"

    override fun isAvailable(context: AssistantToolAvailabilityContext): Boolean =
        super.isAvailable(context) && enabled()

    override fun validate(argumentsJson: String): AssistantToolValidation {
        if (argumentsJson.length > 512) return AssistantToolValidation.Invalid()
        val obj = runCatching { JSONObject(argumentsJson) }.getOrNull()
            ?: return AssistantToolValidation.Invalid()
        if (!obj.keys().asSequence().all { it == "task_id" }) return AssistantToolValidation.Invalid()
        val raw = obj.opt("task_id")
        val taskId = when (raw) {
            null, JSONObject.NULL -> null
            is String -> raw.trim().takeIf(String::isNotEmpty)?.takeIf { it.length <= 128 }
                ?: return AssistantToolValidation.Invalid()
            else -> return AssistantToolValidation.Invalid()
        }
        return AssistantToolValidation.Valid(JSONObject().put("task_id", taskId ?: JSONObject.NULL))
    }

    override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
        val taskId = arguments.opt("task_id").takeUnless { it == JSONObject.NULL } as? String
        return when (val result = managerProvider().cancel(taskId)) {
            is AgentTaskCancelResult.Cancelled -> AssistantToolResult.Json(
                JSONObject()
                    .put("ok", true)
                    .put("task_id", result.task.id)
                    .put("title", result.task.title)
                    .put("status", result.task.status.wireValue)
                    .toString(),
            )
            is AgentTaskCancelResult.NotFound -> AssistantToolResult.Error(
                code = "task_not_running",
                detailsJson = JSONObject().put("message", result.message).toString(),
            )
            is AgentTaskCancelResult.Ambiguous -> AssistantToolResult.Error(
                code = "ambiguous_task",
                detailsJson = JSONObject()
                    .put("message", "Multiple background tasks are running; specify task_id.")
                    .put(
                        "running",
                        JSONArray().apply {
                            result.running.forEach { task ->
                                put(JSONObject().put("id", task.id).put("title", task.title))
                            }
                        },
                    )
                    .toString(),
            )
        }
    }
}
