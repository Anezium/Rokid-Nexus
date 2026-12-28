package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The Assistant home on the phone: Live when it is set up, the last exchange, the saved
 * conversations and background tasks, then one row per group of settings. Each row says how that
 * group is set, so the page answers "what is it doing now" before anything is opened.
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
    private val liveCard by lazy {
        AssistantPhoneUi.LiveCard(this) { action ->
            if (!AssistantPluginService.liveCommand(action) && action == "live-vision") {
                Toast.makeText(this, "Vision unavailable", Toast.LENGTH_SHORT).show()
            }
        }
    }
    private lateinit var liveRow: AssistantPhoneUi.Row
    private var lastThread: AssistantThread? = null
    private var liveWatch: Job? = null
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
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
        liveWatch = scope.launch {
            var hadLive = AssistantPluginService.liveStatus.value != null
            combine(AssistantPluginService.liveConnected, AssistantPluginService.liveStatus) { connected, status ->
                connected to status
            }.distinctUntilChanged().collect { (_, status) ->
                val ended = hadLive && status == null
                hadLive = status != null
                renderTop(lastThread)
                if (ended) loadHistory()
            }
        }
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
        if (!bound && !authStore.liveKey().isNullOrBlank()) {
            bound = bindService(Intent(this, AssistantPluginService::class.java), connection, BIND_AUTO_CREATE)
        }
        renderSettings()
        loadHistory()
    }

    override fun onStop() {
        liveWatch?.cancel()
        if (bound) unbindService(connection)
        bound = false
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
        liveRow = AssistantPhoneUi.navRow(this, "Live voice") { open<AssistantLiveSettingsActivity>() }
        agentRow = AssistantPhoneUi.navRow(this, "Background agent") { open<AssistantAgentSettingsActivity>() }
        memoryRow = AssistantPhoneUi.navRow(this, "Memory & files") { open<AssistantMemoryActivity>() }
        notesRow = AssistantPhoneUi.navRow(this, "Notes & calendar") { open<AssistantProductivityActivity>() }

        val content = AssistantPhoneUi.column(this).apply {
            addView(topSlot, NexusUi.block())
            addView(AssistantPhoneUi.group(context, conversationsRow, tasksHost), NexusUi.block())
            addView(AssistantPhoneUi.label(context, "Settings"), NexusUi.block())
            addView(
                AssistantPhoneUi.group(context, providerRow, answersRow, liveRow, agentRow, memoryRow, notesRow),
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
        val liveReady = !authStore.liveKey().isNullOrBlank()
        NexusUi.setDotColor(statusDot, if (ready || liveReady) NexusUi.GREEN else NexusUi.AMBER)
        statusText.text = when {
            ready -> "$name connected"
            liveReady -> "${authStore.liveEngine.title} ready"
            else -> "Not connected"
        }
        providerRow.sub(if (ready) "$name, ${AssistantProviders.modelTitle(authStore, provider)}" else if (liveReady) "Set up Tap" else "$name, not connected")
        answersRow.sub(answersSummary(authStore.speakAnswers(), authStore.visualAnswers()))
        liveRow.sub((if (authStore.voiceMode == VoiceMode.LIVE) "Live" else "Tap") + " · " + authStore.liveEngine.title)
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
        lastThread = thread
        val status = AssistantPluginService.liveStatus.value
        if (status != null) {
            if (topSlot.indexOfChild(liveCard.view) < 0) {
                topSlot.removeAllViews()
                topSlot.addView(liveCard.view, NexusUi.block())
            }
            liveCard.render(status)
            return
        }
        topSlot.removeAllViews()
        val liveReady = !authStore.liveKey().isNullOrBlank()
        val connected = AssistantPluginService.liveConnected.value
        if (liveReady) {
            topSlot.addView(
                AssistantPhoneUi.group(this, AssistantPhoneUi.launchRow(
                    this, "Live conversation", liveLaunchDetail(authStore.liveEngine.title, connected),
                    "Start Live".takeIf { connected }, ::startLive,
                )),
                NexusUi.block(),
            )
        } else if (!AssistantProviders.isReady(authStore, AssistantProviders.selected(authStore))) {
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
        topSlot.addView(lastExchange(thread), NexusUi.block())
    }

    private fun startLive() {
        if (!AssistantPluginService.liveCommand("live-start")) {
            Toast.makeText(this, "Live unavailable. Check Nexus and your glasses.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun lastExchange(thread: AssistantThread?): View {
        val answer = thread?.messages?.lastOrNull { it.role != "user" && it.text.isNotBlank() }
        if (thread == null || answer == null) {
            return AssistantPhoneUi.hudCard(
                this,
                "No conversation yet",
                null,
                AssistantPhoneUi.hudText(this, "Hold the assist button on your glasses, then ask out loud.", color = NexusUi.INK2),
            )
        }
        val question = thread.messages.lastOrNull { it.role == "user" && it.text.isNotBlank() }
        return AssistantPhoneUi.hudCard(
            this,
            "Last exchange",
            relativeAge(answer.timestampMs),
            clipped(question?.text.orEmpty(), 1, NexusUi.INK2, 13f),
            clipped(plainReportText(answer.text), 3, NexusUi.GREEN, 14f),
            AssistantPhoneUi.hudText(this, "Open conversation ›", 12f, NexusUi.GREEN_DIM),
        ).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                startActivity(AssistantConversationActivity.intent(this@AssistantSettingsActivity, thread.id))
            }
        }
    }

    private fun clipped(value: String, lines: Int, color: Int, size: Float): TextView =
        AssistantPhoneUi.hudText(this, value.trim(), size, color).apply {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (value.isBlank()) View.GONE else View.VISIBLE
        }
}

internal fun liveLaunchDetail(engine: String, connected: Boolean): String =
    if (connected) "$engine, ready" else "$engine, connect your glasses to start"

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
