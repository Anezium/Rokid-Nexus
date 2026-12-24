package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Date

/**
 * The Assistant home on the phone: the last answer, the saved conversations and background
 * tasks, then one row per group of settings. Each row says how that group is set, so the page
 * answers "what is it doing now" before anything is opened.
 */
class AssistantSettingsActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val threadStore by lazy { AssistantThreadStore(applicationContext) }
    private val agentTaskStore by lazy { AgentTaskStore(applicationContext) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val workspaceOwner = Any()
    private var workspaceController: WorkspaceController? = null
    private var visible = false
    private var modelRefreshJob: Job? = null
    private var removeTaskListener: (() -> Unit)? = null

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var topSlot: LinearLayout
    private lateinit var conversationsRow: AssistantPhoneUi.Row
    private lateinit var tasksRow: AssistantPhoneUi.Row
    private lateinit var tasksRunning: View
    private lateinit var providerRow: AssistantPhoneUi.Row
    private lateinit var answersRow: AssistantPhoneUi.Row
    private lateinit var agentRow: AssistantPhoneUi.Row
    private lateinit var memoryRow: AssistantPhoneUi.Row
    private lateinit var notesRow: AssistantPhoneUi.Row

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        scope.launch {
            val controller = WorkspaceRuntime.get(applicationContext)
            workspaceController = controller
            if (visible) controller.attach(workspaceOwner)
            controller.state.collect { renderMemory() }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        workspaceController?.attach(workspaceOwner)
        removeTaskListener = agentTaskStore.addListener { runOnUiThread(::loadHistory) }
        modelRefreshJob = scope.launch {
            while (isActive) {
                ModelCatalogs.refreshConfigured(applicationContext, authStore)
                renderSettings()
                delay(ModelCatalogRepository.REFRESH_INTERVAL_MS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderSettings()
        loadHistory()
    }

    override fun onStop() {
        modelRefreshJob?.cancel()
        removeTaskListener?.invoke()
        removeTaskListener = null
        visible = false
        workspaceController?.detach(workspaceOwner)
        super.onStop()
    }

    override fun onDestroy() {
        workspaceController?.detach(workspaceOwner)
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        statusDot = AssistantPhoneUi.dot(this)
        statusText = NexusUi.cardBody(this, "")
        topSlot = AssistantPhoneUi.slot(this)
        conversationsRow = AssistantPhoneUi.navRow(this, "Conversations") { open<AssistantConversationsActivity>() }
        tasksRow = AssistantPhoneUi.navRow(this, "Background tasks") { open<AssistantAgentTasksActivity>() }
        val tasksHost = AssistantPhoneUi.running(tasksRow)
        tasksRunning = tasksHost.getChildAt(1).apply { visibility = View.GONE }
        providerRow = AssistantPhoneUi.navRow(this, "AI provider") { open<AssistantProviderActivity>() }
        answersRow = AssistantPhoneUi.navRow(this, "Answers & voice") { open<AssistantAnswersActivity>() }
        agentRow = AssistantPhoneUi.navRow(this, "Background agent") { open<AssistantAgentSettingsActivity>() }
        memoryRow = AssistantPhoneUi.navRow(this, "Memory & files") { open<AssistantMemoryActivity>() }
        notesRow = AssistantPhoneUi.navRow(this, "Notes & calendar") { open<AssistantProductivityActivity>() }

        val content = AssistantPhoneUi.column(this).apply {
            addView(topSlot, NexusUi.block())
            addView(AssistantPhoneUi.group(context, conversationsRow, tasksHost), NexusUi.block())
            addView(AssistantPhoneUi.label(context, "Settings"), NexusUi.block())
            addView(
                AssistantPhoneUi.group(context, providerRow, answersRow, agentRow, memoryRow, notesRow),
                NexusUi.block(),
            )
            addView(footer(), NexusUi.block())
        }
        AssistantPhoneUi.setPage(this, header(), content)
    }

    private fun header(): LinearLayout = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val side = NexusUi.dp(context, 20)
        val top = NexusUi.dp(context, 16)
        setPadding(side, top, side, top)
        addView(NexusUi.iconTileImage(context, R.drawable.nexus_glyph_assistant, 46))
        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(AssistantPhoneUi.headline(context, "Assistant"))
                addView(BusTheme.gap(context, 2))
                addView(
                    LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        val size = NexusUi.dp(context, 7)
                        addView(statusDot, LinearLayout.LayoutParams(size, size).apply { marginEnd = size })
                        addView(statusText)
                    },
                )
            },
            AssistantPhoneUi.weighted().apply { marginStart = NexusUi.dp(context, 14) },
        )
    }

    private fun footer(): LinearLayout = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        addView(NexusUi.cardBody(context, "Version ${version.orEmpty()}"), AssistantPhoneUi.weighted())
        addView(
            NexusUi.textButton(context, "Uninstall", danger = true).apply {
                contentDescription = "Uninstall Assistant"
                setOnClickListener { startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))) }
            },
        )
    }

    private inline fun <reified T : Activity> open() = startActivity(Intent(this, T::class.java))

    // ---------------------------------------------------------------- settings

    private fun renderSettings() {
        val provider = AssistantProviders.selected(authStore)
        val ready = AssistantProviders.isReady(authStore, provider)
        val name = AssistantProviders.title(provider)
        NexusUi.setDotColor(statusDot, if (ready) NexusUi.GREEN else NexusUi.AMBER)
        statusText.text = if (ready) "$name connected" else "Not connected"
        providerRow.sub(if (ready) "$name, ${AssistantProviders.modelTitle(authStore, provider)}" else "$name, not connected")
        answersRow.sub(answersSummary(authStore.speakAnswers(), authStore.visualAnswers()))
        agentRow.sub(
            when {
                !authStore.subAgentEnabled() -> "Off"
                authStore.subAgentReadPersonalContext() -> "On, can read your notes and files"
                else -> "On, web only"
            },
        )
        renderMemory()
    }

    private fun renderMemory() {
        val synced = authStore.oauthTokens() != null && authStore.syncAccountContext()
        val workspace = workspaceController?.state?.value?.workspace
        val files = workspace?.takeIf { it.settings.enabled }?.index?.fileCount ?: 0
        memoryRow.sub(memorySummary(synced, authStore.assistantMemory().isNotBlank(), files))
    }

    // ----------------------------------------------------------------- history

    /** Four file reads; none of them belongs on the frame that is drawing the screen. */
    private fun loadHistory() {
        Thread {
            val threads = runCatching { threadStore.threads() }.getOrDefault(emptyList())
            val tasks = runCatching { agentTaskStore.tasks() }.getOrDefault(emptyList())
            val reminders = runCatching { AssistantReminderStore(applicationContext).pending().size }.getOrDefault(0)
            val notes = runCatching { AssistantNoteStore(applicationContext).notes().size }.getOrDefault(0)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                conversationsRow.sub(if (threads.isEmpty()) "Nothing saved yet" else "${threads.size} saved on this phone")
                renderTasks(tasks)
                notesRow.sub(productivitySummary(notes, reminders))
                renderTop(threads.firstOrNull())
            }
        }.start()
    }

    private fun renderTasks(tasks: List<AgentTask>) {
        val running = tasks.count { it.status.isRunning }
        val unread = tasks.count { it.unread && it.status.isTerminal }
        tasksRow.sub(tasksSummary(running, unread, tasks.size))
        tasksRunning.visibility = if (running > 0) View.VISIBLE else View.GONE
        if (unread > 0) tasksRow.leading(AssistantPhoneUi.dot(this), 8) else tasksRow.leading.visibility = View.GONE
    }

    private fun renderTop(thread: AssistantThread?) {
        topSlot.removeAllViews()
        if (!AssistantProviders.isReady(authStore, AssistantProviders.selected(authStore))) {
            topSlot.addView(
                AssistantPhoneUi.hint(this, "Assistant needs an AI provider before it can answer. A ChatGPT plan is enough."),
                NexusUi.block(),
            )
            topSlot.addView(
                NexusUi.pillButton(this, "Connect an AI provider").apply {
                    setOnClickListener { open<AssistantProviderActivity>() }
                },
                NexusUi.block(),
            )
            return
        }
        val answer = thread?.messages?.lastOrNull { it.role != "user" && it.text.isNotBlank() }
        val card = if (thread == null || answer == null) {
            AssistantPhoneUi.hudCard(
                this,
                "Assistant",
                null,
                AssistantPhoneUi.hudText(this, "Hold the assist button on your glasses, then ask out loud."),
            )
        } else {
            val question = thread.messages.lastOrNull { it.role == "user" && it.text.isNotBlank() }
            AssistantPhoneUi.hudCard(
                this,
                "Assistant",
                DateFormat.getTimeFormat(this).format(Date(answer.timestampMs)),
                clipped(question?.text.orEmpty(), 1, NexusUi.GREEN_DIM, 12f),
                clipped(plainReportText(answer.text), 3, NexusUi.GREEN, 13.5f),
                AssistantPhoneUi.hudText(this, "last answer on your glasses", 11f, NexusUi.GREEN_DIM),
            ).apply {
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    startActivity(AssistantConversationActivity.intent(this@AssistantSettingsActivity, thread.id))
                }
            }
        }
        topSlot.addView(card, NexusUi.block())
    }

    private fun clipped(value: String, lines: Int, color: Int, size: Float): TextView =
        AssistantPhoneUi.hudText(this, value.trim(), size, color).apply {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (value.isBlank()) View.GONE else View.VISIBLE
        }
}

internal fun answersSummary(spoken: Boolean, visual: AssistantVisualAnswers): String = buildString {
    append(if (spoken) "Spoken, " else "Silent, ")
    append(
        when (visual) {
            AssistantVisualAnswers.OFF -> "text only"
            AssistantVisualAnswers.TEMPLATES -> "text and drawn pages"
            AssistantVisualAnswers.FREE_PAGES -> "text and free pages"
        },
    )
}

internal fun memorySummary(synced: Boolean, hasNotes: Boolean, files: Int): String = listOfNotNull(
    "ChatGPT memory".takeIf { synced },
    "your notes".takeIf { hasNotes },
    when (files) {
        0 -> null
        1 -> "1 file"
        else -> "$files files"
    },
).joinToString(", ").replaceFirstChar(Char::uppercaseChar).ifEmpty { "Nothing added to your questions" }

internal fun tasksSummary(running: Int, unread: Int, total: Int): String = when {
    total == 0 -> "Nothing delegated yet"
    running == 0 && unread == 0 -> "$total saved"
    else -> listOfNotNull(
        "$running running".takeIf { running > 0 },
        "$unread to read".takeIf { unread > 0 },
    ).joinToString(", ")
}

internal fun productivitySummary(notes: Int, reminders: Int): String {
    if (notes == 0 && reminders == 0) return "Say “remind me” or “take a note”"
    return listOfNotNull(
        when (reminders) {
            0 -> null
            1 -> "1 reminder pending"
            else -> "$reminders reminders pending"
        },
        when (notes) {
            0 -> null
            1 -> "1 note"
            else -> "$notes notes"
        },
    ).joinToString(", ")
}
