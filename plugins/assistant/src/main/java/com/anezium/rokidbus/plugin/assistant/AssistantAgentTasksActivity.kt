package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.format.DateUtils
import android.text.util.Linkify
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi

/**
 * Full history and detailed reports of background sub-agent tasks on this phone.
 *
 * Keeps the glasses HUD focused on concise summaries while letting the wearer open full reports,
 * tap source URLs, inspect read-only tool steps, stop running jobs, or erase finished tasks.
 */
class AssistantAgentTasksActivity : Activity() {
    private val taskStore by lazy { AgentTaskStore(applicationContext) }
    private lateinit var listColumn: LinearLayout
    private var removeStoreListener: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        removeStoreListener = taskStore.addListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) renderTasks()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderTasks()
    }

    override fun onStop() {
        removeStoreListener?.invoke()
        removeStoreListener = null
        super.onStop()
    }

    private fun buildUi() {
        window.statusBarColor = NexusUi.BG
        window.navigationBarColor = NexusUi.BG
        listColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val content = NexusUi.contentColumn(this).apply {
            addView(
                NexusUi.cardBody(
                    this@AssistantAgentTasksActivity,
                    "Saved encrypted on this phone only. Tap a task to read the full report, " +
                        "open source links, inspect the steps it ran, or stop a running job.",
                ),
                NexusUi.block(),
            )
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 18))
            addView(listColumn, NexusUi.block())
        }

        val root = NexusUi.fixedRoot(this).apply {
            addView(
                NexusUi.pluginHeader(
                    this@AssistantAgentTasksActivity,
                    R.drawable.nexus_glyph_assistant,
                    "Background tasks",
                    "Sub-agent history",
                ),
                NexusUi.block(),
            )
            addView(
                NexusUi.screen(this@AssistantAgentTasksActivity, content),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
        setContentView(root)
        renderTasks()
    }

    private fun renderTasks() {
        Thread {
            val tasks = runCatching { taskStore.tasks() }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showTasks(tasks)
            }
        }.start()
    }

    private fun showTasks(tasks: List<AgentTask>) {
        listColumn.removeAllViews()
        if (tasks.isEmpty()) {
            listColumn.addView(
                NexusUi.card(this).apply {
                    addView(NexusUi.rowSub(this@AssistantAgentTasksActivity, EMPTY_HINT))
                },
                NexusUi.block(),
            )
            return
        }

        tasks.forEachIndexed { index, task ->
            if (index > 0) listColumn.addView(BusTheme.gap(this, 10))
            val titlePrefix = if (task.unread && task.status.isTerminal) "● " else ""
            listColumn.addView(
                NexusUi.navCard(
                    this,
                    "$titlePrefix${task.title}",
                    taskSubtitle(task),
                ) { openTask(task.id) },
                NexusUi.block(),
            )
        }

        val finishedCount = tasks.count { it.status.isTerminal }
        if (finishedCount > 0) {
            listColumn.addView(BusTheme.gap(this, 22))
            listColumn.addView(
                NexusUi.outlinePillButton(this, "Clear finished tasks").apply {
                    NexusUi.stylePillAsDanger(this@AssistantAgentTasksActivity, this)
                    setOnClickListener { confirmClearFinished(finishedCount) }
                },
                NexusUi.block(),
            )
        }
    }

    private fun taskSubtitle(task: AgentTask): String {
        val statusLabel = when {
            task.status.isRunning -> "Running · ${task.currentStep ?: "Working…"}"
            task.status == AgentTaskStatus.COMPLETED && task.unread -> "Ready · unread"
            else -> task.status.label
        }
        val modelLabel = task.modelId.takeIf(String::isNotBlank)
        return listOfNotNull(statusLabel, modelLabel, relativeTime(task.updatedAtMs))
            .joinToString(" · ")
    }

    private fun relativeTime(timestampMs: Long): String =
        DateUtils.getRelativeTimeSpanString(
            timestampMs,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_RELATIVE,
        ).toString()

    private fun openTask(taskId: String) {
        Thread {
            val task = runCatching { taskStore.task(taskId) }.getOrNull()
            if (task != null && task.unread && task.status.isTerminal) {
                runCatching { taskStore.markRead(taskId) }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (task == null) renderTasks() else showTaskDialog(task)
            }
        }.start()
    }

    private fun showTaskDialog(task: AgentTask) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val bodyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val reportText = task.report ?: task.summary
            if (!reportText.isNullOrBlank()) {
                addView(
                    NexusUi.metaLabel(this@AssistantAgentTasksActivity, "RESULT", NexusUi.GREEN),
                    NexusUi.block(),
                )
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 6))
                val reportView = NexusUi.cardBody(this@AssistantAgentTasksActivity, plainReportText(reportText)).apply {
                    setTextIsSelectable(true)
                    Linkify.addLinks(this, Linkify.WEB_URLS)
                    setLinkTextColor(NexusUi.GREEN)
                }
                addView(reportView, NexusUi.block())
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
            }

            task.errorMessage?.takeIf(String::isNotBlank)?.let { err ->
                addView(
                    NexusUi.metaLabel(this@AssistantAgentTasksActivity, "ERROR", NexusUi.DANGER),
                    NexusUi.block(),
                )
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 6))
                addView(NexusUi.cardBody(this@AssistantAgentTasksActivity, err), NexusUi.block())
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
            }

            addView(
                NexusUi.metaLabel(this@AssistantAgentTasksActivity, "DELEGATED REQUEST", NexusUi.INK3),
                NexusUi.block(),
            )
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 6))
            addView(NexusUi.cardBody(this@AssistantAgentTasksActivity, task.prompt), NexusUi.block())

            if (task.steps.isNotEmpty()) {
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
                addView(
                    NexusUi.metaLabel(
                        this@AssistantAgentTasksActivity,
                        "STEPS (${task.steps.size})",
                        NexusUi.INK3,
                    ),
                    NexusUi.block(),
                )
                addView(BusTheme.gap(this@AssistantAgentTasksActivity, 6))
                // rowSub is a single ellipsized line, so every step needs its own view.
                task.steps.forEach { step ->
                    addView(
                        NexusUi.rowSub(this@AssistantAgentTasksActivity, "• ${step.label}"),
                        NexusUi.block(),
                    )
                }
            }
        }

        val actionsRow = LinearLayout(this).apply {
            gravity = Gravity.END
            if (task.status.isRunning) {
                addView(
                    NexusUi.textButton(this@AssistantAgentTasksActivity, "Stop", danger = true).apply {
                        setOnClickListener {
                            dialog.dismiss()
                            if (!AssistantPluginService.cancelRunningAgentTask(task.id)) {
                                Thread {
                                    taskStore.recoverOrphanedLocalTasks()
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed) renderTasks()
                                    }
                                }.start()
                            }
                        }
                    },
                )
            } else {
                val copyable = task.report ?: task.summary
                if (!copyable.isNullOrBlank()) {
                    addView(
                        NexusUi.textButton(this@AssistantAgentTasksActivity, "Copy").apply {
                            setOnClickListener {
                                val clipboard = getSystemService(ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(ClipData.newPlainText(task.title, copyable))
                                Toast.makeText(
                                    this@AssistantAgentTasksActivity,
                                    "Copied to clipboard",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
                addView(
                    NexusUi.textButton(this@AssistantAgentTasksActivity, "Delete", danger = true).apply {
                        setOnClickListener {
                            dialog.dismiss()
                            confirmDeleteTask(task)
                        }
                    },
                )
            }
            addView(
                NexusUi.textButton(this@AssistantAgentTasksActivity, "Close").apply {
                    setOnClickListener { dialog.dismiss() }
                },
            )
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = NexusUi.bordered(
                this@AssistantAgentTasksActivity,
                NexusUi.PANEL,
                NexusUi.LINE2,
                16,
            )
            setPadding(
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 14),
            )
            addView(NexusUi.cardTitle(this@AssistantAgentTasksActivity, task.title))
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 2))
            addView(
                NexusUi.rowSub(this@AssistantAgentTasksActivity, taskSubtitle(task)),
                NexusUi.block(),
            )
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
            addView(
                ScrollView(this@AssistantAgentTasksActivity).apply {
                    isVerticalScrollBarEnabled = false
                    addView(bodyColumn)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
            addView(actionsRow, NexusUi.block())
        }

        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            (resources.displayMetrics.heightPixels * 0.78f).toInt(),
        )
    }

    private fun confirmDeleteTask(task: AgentTask) {
        confirm(
            title = "Delete this task",
            body = "\"${task.title}\" is removed from this phone. This cannot be undone.",
            confirmLabel = "Delete",
        ) {
            Thread {
                runCatching { taskStore.delete(task.id) }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) renderTasks()
                }
            }.start()
        }
    }

    private fun confirmClearFinished(count: Int) {
        val label = if (count == 1) "1 finished task" else "$count finished tasks"
        confirm(
            title = "Clear finished tasks",
            body = "Remove $label from this phone? Any running task stays active.",
            confirmLabel = "Clear",
        ) {
            Thread {
                runCatching { taskStore.clearFinished() }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) renderTasks()
                }
            }.start()
        }
    }

    private fun confirm(
        title: String,
        body: String,
        confirmLabel: String,
        onConfirm: () -> Unit,
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = NexusUi.bordered(
                this@AssistantAgentTasksActivity,
                NexusUi.PANEL,
                NexusUi.LINE2,
                16,
            )
            setPadding(
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 18),
                NexusUi.dp(this@AssistantAgentTasksActivity, 14),
            )
            addView(NexusUi.cardTitle(this@AssistantAgentTasksActivity, title))
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 8))
            addView(NexusUi.cardBody(this@AssistantAgentTasksActivity, body), NexusUi.block())
            addView(BusTheme.gap(this@AssistantAgentTasksActivity, 14))
            addView(
                LinearLayout(this@AssistantAgentTasksActivity).apply {
                    gravity = Gravity.END
                    addView(
                        NexusUi.textButton(this@AssistantAgentTasksActivity, "Cancel").apply {
                            setOnClickListener { dialog.dismiss() }
                        },
                    )
                    addView(
                        NexusUi.textButton(
                            this@AssistantAgentTasksActivity,
                            confirmLabel,
                            danger = true,
                        ).apply {
                            setOnClickListener {
                                dialog.dismiss()
                                onConfirm()
                            }
                        },
                    )
                },
                NexusUi.block(),
            )
        }
        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.88f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private companion object {
        const val EMPTY_HINT =
            "No background tasks yet. Ask Assistant for a deep comparison, research, or multi-step " +
                "plan — it delegates to the sub-agent automatically and notifies you when done."
    }
}

private val REPORT_HEADING = Regex("(?m)^[ \\t]{0,3}#{1,6}[ \\t]+")
private val REPORT_BOLD = Regex("\\*\\*(?!\\s)([^\\n]+?)(?<!\\s)\\*\\*")
private val REPORT_CODE = Regex("`([^`\\n]+)`")

/** The report is shown as plain text. Underscores are left alone: they occur in source URLs. */
internal fun plainReportText(report: String): String = report
    .replace(REPORT_HEADING, "")
    .replace(REPORT_BOLD, "$1")
    .replace(REPORT_CODE, "$1")
