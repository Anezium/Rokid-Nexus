package com.anezium.rokidbus.plugin.tasker

import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillLimits
import com.anezium.rokidbus.shared.skills.SkillProviderChoice
import com.anezium.rokidbus.shared.skills.SkillProviderReference
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val TASKER_REPLY_MARGIN_MS = 250L

internal data class TaskerInventory(val packageName: String, val tasks: List<TaskerTask>)

internal sealed interface TaskerSkillOutcome {
    data class Completed(val data: JSONObject) : TaskerSkillOutcome
    data class Choice(val choices: List<SkillProviderChoice>) : TaskerSkillOutcome
    data class Failed(val code: String) : TaskerSkillOutcome
    data object Accepted : TaskerSkillOutcome
    data object Unknown : TaskerSkillOutcome
}

internal class TaskerSkills(
    private val read: () -> TaskerInventory?,
    private val broadcast: (String, String) -> Unit,
) {
    fun run(
        operation: String,
        arguments: JSONObject,
        remainingMs: () -> Long,
        cancelled: () -> Boolean,
    ): TaskerSkillOutcome {
        fun stopped() = when {
            cancelled() -> TaskerSkillOutcome.Failed(SkillErrorCodes.CANCELLED)
            remainingMs() <= TASKER_REPLY_MARGIN_MS -> TaskerSkillOutcome.Failed(SkillErrorCodes.DEADLINE_EXCEEDED)
            else -> null
        }
        stopped()?.let { return it }
        if (operation != "list_tasks" && operation != "run_task") {
            return TaskerSkillOutcome.Failed(SkillErrorCodes.UNSUPPORTED_OPERATION)
        }
        val setup = TaskerSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
        val stale = TaskerSkillOutcome.Failed(SkillErrorCodes.STALE_REFERENCE)
        val inventory = read() ?: return stopped() ?: setup
        stopped()?.let { return it }
        val tasks = inventory.tasks
        if (operation == "list_tasks") {
            val query = arguments.optString("query").trim()
            val rows = JSONArray()
            tasks.asSequence().filter { it.name.contains(query, ignoreCase = true) }.take(10).forEach {
                rows.put(JSONObject().put("task", reference(inventory.packageName, it))
                    .put("name", it.name.take(128))
                    .putOpt("project", it.projectName.takeIf(String::isNotBlank)?.take(80)))
            }
            stopped()?.let { return it }
            return TaskerSkillOutcome.Completed(JSONObject().put("tasks", rows))
        }

        val byRef = arguments.has("task")
        val name = arguments.optString("name")
        if (byRef == arguments.has("name") || (!byRef && name.isBlank())) {
            return TaskerSkillOutcome.Failed(SkillErrorCodes.INVALID_ARGUMENTS)
        }
        val selected = if (byRef) {
            val target = synchronized(references) { references[arguments.optString("task")] } ?: return stale
            if (target.first != inventory.packageName || target.second !in tasks) return stale
            target.second
        } else {
            val matches = tasks.filter { it.name.equals(name, ignoreCase = true) }
            if (matches.isEmpty()) return TaskerSkillOutcome.Failed("task_not_found")
            if (matches.size > 1) {
                return TaskerSkillOutcome.Choice(matches.take(SkillLimits.MAX_CHOICES).mapIndexed { index, task ->
                    SkillProviderChoice(
                        "${index + 1}. ${task.name}".take(SkillLimits.MAX_CHOICE_LABEL_CHARS),
                        task.projectName.takeIf(String::isNotBlank)?.take(SkillLimits.MAX_CHOICE_DETAIL_CHARS),
                        SkillProviderReference("tasker_task", reference(inventory.packageName, task)),
                    )
                })
            }
            matches.single()
        }

        stopped()?.let { return it }
        val fresh = read() ?: return stopped() ?: setup
        if (fresh.packageName != inventory.packageName || selected !in fresh.tasks) return stale
        // The broadcast carries only the exact name. A project cannot disambiguate identical names.
        if (fresh.tasks.count { it.name.equals(selected.name, ignoreCase = !byRef) } != 1) {
            return TaskerSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
        }
        stopped()?.let { return it }
        return try {
            broadcast(fresh.packageName, selected.name)
            TaskerSkillOutcome.Accepted
        } catch (_: SecurityException) {
            setup
        } catch (_: Exception) {
            TaskerSkillOutcome.Unknown
        }
    }

    private companion object {
        // The service can be destroyed between a listing and the caller's selection.
        val references = LinkedHashMap<String, Pair<String, TaskerTask>>(16, 0.75f, true)

        fun reference(packageName: String, task: TaskerTask): String = synchronized(references) {
            val target = packageName to task
            val key = references.entries.find { it.value == target }?.key ?: UUID.randomUUID().toString()
            references[key] = target
            if (references.size > SkillLimits.MAX_REFERENCES_PER_SESSION) references.remove(references.keys.first())
            key
        }
    }
}
