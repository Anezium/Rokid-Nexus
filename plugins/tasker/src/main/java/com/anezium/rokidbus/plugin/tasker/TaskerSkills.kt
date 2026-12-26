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

internal sealed interface TaskerSkillSnapshot {
    data class Ready(val inventory: TaskerInventory) : TaskerSkillSnapshot
    data object SetupRequired : TaskerSkillSnapshot
    data object Unavailable : TaskerSkillSnapshot
    data object Cancelled : TaskerSkillSnapshot
}

internal sealed interface TaskerSkillOutcome {
    data class Completed(val data: JSONObject) : TaskerSkillOutcome
    data class Choice(val choices: List<SkillProviderChoice>) : TaskerSkillOutcome
    data class Failed(val code: String) : TaskerSkillOutcome
    data object Accepted : TaskerSkillOutcome
    data object Unknown : TaskerSkillOutcome
}

internal class TaskerSkills(
    private val read: () -> TaskerSkillSnapshot,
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
        val inventory = readInventory { return stopped() ?: it }
        stopped()?.let { return it }
        val tasks = inventory.tasks
        if (operation == "list_tasks") {
            val query = arguments.optString("query").trim()
            val rows = JSONArray()
            val matches = tasks.asSequence().filter { it.name.contains(query, ignoreCase = true) }.take(11).toList()
            matches.take(10).forEach {
                rows.put(JSONObject().put("task", references.reference(inventory.packageName, it))
                    .put("name", it.name.take(128))
                    .putOpt("project", it.projectName.takeIf(String::isNotBlank)?.take(80)))
            }
            stopped()?.let { return it }
            return TaskerSkillOutcome.Completed(JSONObject().put("tasks", rows).put("truncated", matches.size > 10))
        }

        val byRef = arguments.has("task")
        val name = arguments.optString("name")
        if (byRef == arguments.has("name") || (!byRef && name.isBlank())) {
            return TaskerSkillOutcome.Failed(SkillErrorCodes.INVALID_ARGUMENTS)
        }
        val selected = if (byRef) {
            val target = references.resolve(arguments.optString("task")) ?: return stale
            if (target.first != inventory.packageName || target.second !in tasks) return stale
            target.second
        } else {
            val requested = if (tasks.any { it.name == name }) name else name.trim()
            val matches = tasks.filter { it.name.equals(requested, ignoreCase = true) }
            if (matches.isEmpty()) return TaskerSkillOutcome.Failed("task_not_found")
            // Tasker accepts only an exact name. Never hide an ambiguous target or offer a dead end.
            if (matches.size > SkillLimits.MAX_CHOICES || matches.distinctBy { it.name }.size != matches.size) {
                return TaskerSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
            }
            if (matches.size > 1) {
                return TaskerSkillOutcome.Choice(matches.mapIndexed { index, task ->
                    SkillProviderChoice(
                        "${index + 1}. ${task.name}".take(SkillLimits.MAX_CHOICE_LABEL_CHARS),
                        task.projectName.takeIf(String::isNotBlank)?.take(SkillLimits.MAX_CHOICE_DETAIL_CHARS),
                        SkillProviderReference("tasker_task", references.reference(inventory.packageName, task)),
                    )
                })
            }
            matches.single()
        }

        stopped()?.let { return it }
        val fresh = readInventory { return stopped() ?: it }
        stopped()?.let { return it }
        if (fresh.packageName != inventory.packageName || selected !in fresh.tasks) {
            return if (byRef) stale else TaskerSkillOutcome.Failed("task_not_found")
        }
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

    private inline fun readInventory(
        fail: (TaskerSkillOutcome.Failed) -> Nothing,
    ): TaskerInventory {
        val code = when (val snapshot = read()) {
            is TaskerSkillSnapshot.Ready -> return snapshot.inventory.also(references::prune)
            TaskerSkillSnapshot.SetupRequired -> SkillErrorCodes.SETUP_REQUIRED
            TaskerSkillSnapshot.Unavailable -> SkillErrorCodes.UNAVAILABLE
            TaskerSkillSnapshot.Cancelled -> SkillErrorCodes.DEADLINE_EXCEEDED
        }
        fail(TaskerSkillOutcome.Failed(code))
    }

    private companion object {
        // The service can be destroyed between a listing and the caller's selection.
        val references = TaskerSkillReferences()
    }
}

internal class TaskerSkillReferences(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Entry(val target: Pair<String, TaskerTask>, var touchedAt: Long)
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    @Synchronized
    fun prune(inventory: TaskerInventory) {
        val now = clock()
        entries.values.removeAll {
            now - it.touchedAt > SkillLimits.REFERENCE_IDLE_MS ||
                it.target.first != inventory.packageName || it.target.second !in inventory.tasks
        }
    }

    @Synchronized
    fun reference(packageName: String, task: TaskerTask): String {
        val target = packageName to task
        val now = clock()
        val key = entries.entries.find {
            it.value.target == target && now - it.value.touchedAt <= SkillLimits.REFERENCE_IDLE_MS
        }?.key ?: UUID.randomUUID().toString()
        entries[key] = Entry(target, now)
        if (entries.size > SkillLimits.MAX_REFERENCES_PER_SESSION) entries.remove(entries.keys.first())
        return key
    }

    @Synchronized
    fun resolve(key: String): Pair<String, TaskerTask>? {
        val entry = entries[key] ?: return null
        val now = clock()
        if (now - entry.touchedAt > SkillLimits.REFERENCE_IDLE_MS) {
            entries.remove(key)
            return null
        }
        entry.touchedAt = now
        return entry.target
    }
}
