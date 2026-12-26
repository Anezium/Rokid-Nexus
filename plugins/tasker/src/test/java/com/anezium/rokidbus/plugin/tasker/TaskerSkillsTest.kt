package com.anezium.rokidbus.plugin.tasker

import com.anezium.rokidbus.shared.skills.SkillCatalogParseResult
import com.anezium.rokidbus.shared.skills.SkillCatalogParser
import com.anezium.rokidbus.shared.skills.SkillEffect
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillLimits
import com.anezium.rokidbus.shared.skills.SkillSchemaValidator
import com.anezium.rokidbus.shared.skills.SkillValidation
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TaskerSkillsTest {
    private val morning = TaskerTask("Morning", "Home")
    private var inventory: TaskerInventory? = TaskerInventory("tasker", listOf(morning, TaskerTask("Other")))
    private var reads = 0
    private var afterRead: () -> Unit = {}
    private val sent = mutableListOf<String>()
    private var remaining = 5000L
    private var cancelled = false
    private val catalog = (SkillCatalogParser.parse(File("src/main/res/raw/nexus_skills.json").readBytes())
        as SkillCatalogParseResult.Valid).catalog

    // Each call gets a fresh handler, as it would after a headless service rebind.
    private fun call(operation: String, args: JSONObject = JSONObject()): TaskerSkillOutcome {
        assertEquals(SkillValidation.Valid, SkillSchemaValidator.validate(args, catalog.operation(operation)!!.input))
        return TaskerSkills(
            read = { reads++; (inventory?.let { TaskerSkillSnapshot.Ready(it) } ?: TaskerSkillSnapshot.SetupRequired).also { afterRead() } },
            broadcast = { pkg, name -> sent += "$pkg/$name" },
        ).run(operation, args, { remaining }, { cancelled })
    }

    private fun listTasks(query: String = "") = (call("list_tasks", JSONObject().put("query", query))
        as TaskerSkillOutcome.Completed).data.also {
        assertEquals(SkillValidation.Valid, SkillSchemaValidator.validate(it, catalog.operation("list_tasks")!!.output))
        assertTrue(it.toString().toByteArray().size <= SkillLimits.MAX_RESULT_BYTES)
    }.getJSONArray("tasks")

    private fun runBy(key: String, value: String) = call("run_task", JSONObject().put(key, value))
    private fun failure(code: String) = TaskerSkillOutcome.Failed(code)

    @Test fun `catalog and filtered reads expose only bounded names projects and opaque refs`() {
        assertEquals(SkillEffect.READ, catalog.operation("list_tasks")!!.effect)
        assertTrue(catalog.operation("list_tasks")!!.deduplicates)
        assertEquals(SkillEffect.ACTION, catalog.operation("run_task")!!.effect)
        assertFalse(catalog.operation("run_task")!!.deduplicates)
        assertTrue(catalog.operations.all { it.requires.isEmpty() })
        val rows = listTasks("ORN")
        assertEquals(1, rows.length())
        val row = rows.getJSONObject(0)
        assertEquals("Home", row.getString("project"))
        assertEquals("Morning", row.getString("name"))
        assertFalse(row.getString("task").contains("Morning"))
        assertFalse(listTasks("Other").getJSONObject(0).has("project"))
        assertEquals(0, listTasks("missing").length())
        inventory = TaskerInventory("tasker", List(20) { TaskerTask("x".repeat(200) + it, "y".repeat(200)) })
        assertEquals(10, listTasks().length())
        assertTrue(sent.isEmpty())
    }

    @Test fun `references survive rebinds and names use exact case insensitive matches`() {
        val ref = listTasks().getJSONObject(0).getString("task")
        assertEquals(TaskerSkillOutcome.Accepted, runBy("task", ref))
        assertEquals(TaskerSkillOutcome.Accepted, runBy("name", "mOrNiNg"))
        assertEquals(failure("task_not_found"), runBy("name", "Morn"))
        assertEquals(failure(SkillErrorCodes.INVALID_ARGUMENTS), call("run_task"))
        assertEquals(failure(SkillErrorCodes.INVALID_ARGUMENTS),
            call("run_task", JSONObject().put("task", ref).put("name", "Other")))
        assertEquals(listOf("tasker/Morning", "tasker/Morning"), sent)
    }

    @Test fun `ambiguity offers bounded typed choices and never guesses a project`() {
        inventory = TaskerInventory("tasker", listOf(morning, TaskerTask("MORNING", "Work")))
        val choices = (runBy("name", "morning") as TaskerSkillOutcome.Choice).choices
        assertTrue(sent.isEmpty())
        assertEquals("tasker_task", choices.last().reference.type)
        assertEquals(TaskerSkillOutcome.Accepted, runBy("task", choices.last().reference.value))
        assertEquals(listOf("tasker/MORNING"), sent)
        inventory = TaskerInventory("tasker", List(12) { TaskerTask("Morning", "Project $it") })
        assertEquals(failure(SkillErrorCodes.UNAVAILABLE), runBy("name", "Morning"))
        assertEquals(failure(SkillErrorCodes.UNAVAILABLE), runBy("task", listTasks().getJSONObject(0).getString("task")))
        val variants = List(SkillLimits.MAX_CHOICES + 1) { n ->
            TaskerTask("morning".mapIndexed { i, c -> if ((n shr i) and 1 == 1) c.uppercaseChar() else c }.joinToString(""))
        }
        inventory = TaskerInventory("tasker", variants)
        assertEquals(failure(SkillErrorCodes.UNAVAILABLE), runBy("name", "morning"))
        assertEquals(1, sent.size)
    }

    @Test fun `stale refs and changes during dispatch never redirect`() {
        val ref = listTasks().getJSONObject(0).getString("task")
        inventory = TaskerInventory("tasker", listOf(morning.copy(projectName = "Work")))
        assertEquals(failure(SkillErrorCodes.STALE_REFERENCE), runBy("task", ref))
        afterRead = { inventory = TaskerInventory("tasker", emptyList()) }
        assertEquals(failure("task_not_found"), runBy("name", "Morning"))
        assertTrue(sent.isEmpty())
    }

    @Test fun `setup unavailable or permission revoked on final read stops dispatch`() {
        afterRead = { inventory = null }
        assertEquals(failure(SkillErrorCodes.SETUP_REQUIRED), runBy("name", "Morning"))
        assertEquals(2, reads)
        assertEquals(failure(SkillErrorCodes.SETUP_REQUIRED), call("list_tasks"))
        assertEquals(failure(SkillErrorCodes.SETUP_REQUIRED), runBy("name", "Morning"))
        assertTrue(sent.isEmpty())
    }

    @Test fun `cancellation and deadline gate reads and final broadcast`() {
        remaining = 0
        assertEquals(failure(SkillErrorCodes.DEADLINE_EXCEEDED), call("list_tasks"))
        assertEquals(0, reads)
        remaining = 5000
        afterRead = { if (reads == 2) cancelled = true }
        assertEquals(failure(SkillErrorCodes.CANCELLED), runBy("name", "Morning"))
        cancelled = false
        afterRead = { if (reads == 4) remaining = 1 }
        assertEquals(failure(SkillErrorCodes.DEADLINE_EXCEEDED), runBy("name", "Morning"))
        assertTrue(sent.isEmpty())
    }

    @Test fun `permission denial and uncertain broadcast delivery never claim success`() {
        fun attempt(error: Exception) = TaskerSkills({ TaskerSkillSnapshot.Ready(inventory!!) }, { _, _ -> throw error })
            .run("run_task", JSONObject().put("name", "Morning"), { remaining }, { false })
        assertEquals(failure(SkillErrorCodes.SETUP_REQUIRED), attempt(SecurityException()))
        assertEquals(TaskerSkillOutcome.Unknown, attempt(IllegalStateException()))
    }

    @Test fun `truncation applies after filtering and padded names preserve exact matches`() {
        inventory = TaskerInventory("tasker", List(10) { TaskerTask("Other $it") } + morning)
        fun truncated(query: String) = (call("list_tasks", JSONObject().put("query", query))
            as TaskerSkillOutcome.Completed).data.getBoolean("truncated")
        assertTrue(truncated(""))
        assertFalse(truncated("Other"))
        assertEquals(TaskerSkillOutcome.Accepted, runBy("name", " Morning "))
        inventory = TaskerInventory("tasker", listOf(morning, TaskerTask(" Morning ")))
        assertEquals(TaskerSkillOutcome.Accepted, runBy("name", " Morning "))
        assertEquals(listOf("tasker/Morning", "tasker/ Morning "), sent)
    }

    @Test fun `idle and deleted references cannot revive`() {
        var now = 0L
        val refs = TaskerSkillReferences { now }
        val key = refs.reference("tasker", morning)
        now += SkillLimits.REFERENCE_IDLE_MS
        assertNotNull(refs.resolve(key))
        now += SkillLimits.REFERENCE_IDLE_MS + 1
        assertNull(refs.resolve(key))
        val old = listTasks().getJSONObject(0).getString("task")
        inventory = TaskerInventory("tasker", emptyList())
        listTasks()
        inventory = TaskerInventory("tasker", listOf(morning))
        assertNotEquals(old, listTasks().getJSONObject(0).getString("task"))
        assertEquals(failure(SkillErrorCodes.STALE_REFERENCE), runBy("task", old))
    }

    @Test fun `query cancellation distinguishes client cancellation from deadline and outage`() {
        fun attempt(snapshot: TaskerSkillSnapshot, cancel: Boolean) = TaskerSkills(
            { cancelled = cancel; snapshot }, { _, _ -> fail() },
        ).run("list_tasks", JSONObject(), { remaining }, { cancelled })
        assertEquals(failure(SkillErrorCodes.UNAVAILABLE), attempt(TaskerSkillSnapshot.Unavailable, false))
        assertEquals(failure(SkillErrorCodes.DEADLINE_EXCEEDED), attempt(TaskerSkillSnapshot.Cancelled, false))
        assertEquals(failure(SkillErrorCodes.CANCELLED), attempt(TaskerSkillSnapshot.Cancelled, true))
    }

    @Test fun `headless handlers cannot reach HUD or other traffic`() {
        val root = File("src/main/java/com/anezium/rokidbus/plugin/tasker")
        val sources = root.walkTopDown().filter { it.name.startsWith("TaskerSkill") || it.name == "TaskerRepository.kt" }
        val forbidden = listOf("surface", "page", "activity", "ink", "tts", "stt", "TaskerPluginRuntime",
            "nexusClient", "onNexusOpen", "NexusCard", "notice", "camera", "audio", "sendPin")
        for (file in sources) {
            val code = file.readText().replace(Regex("""(?s)/\*.*?\*/|(?m)//[^\n]*"""), "")
            for (name in forbidden) {
                val pattern = if (name == "ink") Regex("""(?i)\bink|NexusInk""") else Regex(name, RegexOption.IGNORE_CASE)
                assertFalse("${file.name} reaches $name", pattern.containsMatchIn(code))
            }
        }
        val service = root.resolve("TaskerPluginService.kt").readLines().filter { it.contains("override fun onNexusSkill") }
        assertEquals(listOf(
            "override fun onNexusSkillInvoked(invocation: NexusSkillInvocation) = dispatcher.invoke(invocation, repository)",
            "override fun onNexusSkillCancelled(invocation: NexusSkillInvocation) = dispatcher.cancel(invocation.invocationId)",
        ), service.map(String::trim))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("plugin.SKILLS"))
        assertFalse(manifest.contains("skills_provider"))
    }
}
