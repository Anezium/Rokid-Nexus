package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import com.anezium.rokidbus.client.ui.NexusUi

/** Background tasks: the ones at work, the reports nobody has opened, then the rest. */
class AssistantAgentTasksActivity : Activity() {
    private val taskStore by lazy { AgentTaskStore(applicationContext) }
    private lateinit var listSlot: LinearLayout
    private var removeStoreListener: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        listSlot = AssistantPhoneUi.slot(this)
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Background tasks"),
            AssistantPhoneUi.column(this).apply { addView(listSlot, NexusUi.block()) },
        )
    }

    override fun onStart() {
        super.onStart()
        removeStoreListener = taskStore.addListener { runOnUiThread(::load) }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onStop() {
        removeStoreListener?.invoke()
        removeStoreListener = null
        super.onStop()
    }

    private fun load() {
        Thread {
            val tasks = runCatching { taskStore.tasks() }.getOrDefault(emptyList())
            runOnUiThread {
                if (!isFinishing && !isDestroyed) show(tasks)
            }
        }.start()
    }

    private fun show(tasks: List<AgentTask>) {
        listSlot.removeAllViews()
        if (tasks.isEmpty()) {
            listSlot.addView(
                AssistantPhoneUi.group(
                    this,
                    AssistantPhoneUi.row(
                        this,
                        "Nothing delegated yet",
                        "Ask Assistant for a comparison, some research or a plan. It works on it in the " +
                            "background and tells you when it is ready",
                    ),
                ),
                NexusUi.block(),
            )
            return
        }
        val (running, finished) = tasks.partition { it.status.isRunning }
        val (unread, earlier) = finished.partition { it.unread }
        section(null, running.map(::runningRow))
        section("To read", unread.map { taskRow(it, unread = true) })
        section("Earlier", earlier.map { taskRow(it, unread = false) })
        if (finished.isNotEmpty()) {
            listSlot.addView(
                LinearLayout(this).apply {
                    addView(
                        AssistantPhoneUi.errorButton(context, "Clear finished tasks") { confirmClear(finished.size) },
                    )
                },
                NexusUi.block(),
            )
        }
    }

    private fun section(title: String?, rows: List<View>) {
        if (rows.isEmpty()) return
        if (title != null) listSlot.addView(AssistantPhoneUi.label(this, title), NexusUi.block())
        listSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray()), NexusUi.block())
    }

    private fun runningRow(task: AgentTask): View = AssistantPhoneUi.running(
        AssistantPhoneUi.row(this, task.title, task.currentStep ?: "Working…")
            .trailing(
                NexusUi.textButton(this, "Stop").apply {
                    contentDescription = "Stop ${task.title}"
                    setOnClickListener { stopAgentTask(taskStore, task.id) }
                },
            )
            .onTap { open(task) },
    )

    private fun taskRow(task: AgentTask, unread: Boolean): View {
        val age = relativeAge(task.completedAtMs ?: task.updatedAtMs)
        val sub = if (task.status == AgentTaskStatus.COMPLETED) {
            age.replaceFirstChar(Char::uppercaseChar)
        } else {
            "${task.status.label}, $age"
        }
        return AssistantPhoneUi.navRow(this, task.title, sub) { open(task) }.apply {
            leading(if (unread) AssistantPhoneUi.dot(context) else View(context), 8)
            if (unread) contentDescription = "Unread. ${task.title}. $sub"
        }
    }

    private fun open(task: AgentTask) = startActivity(AssistantTaskReportActivity.intent(this, task.id))

    private fun confirmClear(count: Int) {
        val what = if (count == 1) "1 finished task" else "$count finished tasks"
        AssistantPhoneUi.confirm(
            this,
            title = "Clear finished tasks",
            body = "Remove $what and their reports from this phone? Running tasks carry on.",
            action = "Clear",
        ) {
            Thread {
                runCatching { taskStore.clearFinished() }
                runOnUiThread(::load)
            }.start()
        }
    }
}

/** Stops a running task; one whose runner died with the process is closed in the store. */
internal fun stopAgentTask(store: AgentTaskStore, taskId: String) {
    if (AssistantPluginService.cancelRunningAgentTask(taskId)) return
    Thread { runCatching { store.recoverOrphanedLocalTasks() } }.start()
}
