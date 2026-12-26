package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageActionSpec
import com.anezium.rokidbus.shared.ComposerSlot
import com.anezium.rokidbus.shared.ComposerTool
import com.anezium.rokidbus.shared.ConversationComposer
import com.anezium.rokidbus.shared.ConversationMessage
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageRow
import com.anezium.rokidbus.shared.PageSegment
import com.anezium.rokidbus.shared.PageSegmentKind
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.PageTemplateContract
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object AssistantPages {
    const val NEW = "assistant:new"
    const val THREADS = "assistant:threads"
    const val THREAD = "assistant:thread:"
    const val TASKS = "assistant:tasks"
    const val TASK = "assistant:task:"
    const val STOP = "task-stop:"
    private const val MESSAGE_BUDGET_BYTES = 60_000
    private val clock = DateTimeFormatter.ofPattern("HH:mm")
    private val spaces = Regex("[\\s\\p{Cc}]+")
    private val LiveStatus.pageCameraDetail get() = when {
        cameraSeconds != null -> "Vision on"
        capturingPhoto -> "Photo…"
        else -> null
    }
    private val goLive = NexusPageActionSpec("go-live", "Go Live")

    fun clip(text: String, limit: Int): String =
        text.take(limit).dropLastWhile(Char::isHighSurrogate)

    fun line(text: String, limit: Int) = clip(text.replace(spaces, " ").trim(), limit)

    private fun threadRows(threads: List<AssistantThread>, count: Int) =
        threads.sortedByDescending { it.updatedAtMs }.take(count).map { thread ->
            val time = clock.format(Instant.ofEpochMilli(thread.updatedAtMs).atZone(ZoneId.systemDefault()))
            val snippet = line(thread.messages.lastOrNull()?.text.orEmpty(), 100)
            PageRow(thread.id, line(thread.title, 120).ifBlank { "Conversation" },
                if (snippet.isBlank()) time else "$time · $snippet", target = PageTarget.Page(THREAD + thread.id))
        }

    private val loading = PageRow("loading", "Loading…", enabled = false)

    fun main(revision: Long, threads: List<AssistantThread>?, tasks: List<AgentTask>, live: LiveStatus?, configured: Boolean): NexusPage.Content {
        val rows = buildList {
            add(if (live == null) PageRow("live", "Go Live", if (configured) "talk hands-free" else "Add a key on the phone",
                enabled = configured, target = PageTarget.Action(goLive.id))
            else PageRow("live", "Live · ${live.state.title}", listOfNotNull(live.pageCameraDetail, live.route.title).joinToString(" · "),
                target = PageTarget.Page(LIVE_PAGE)))
            add(PageRow("new", "New question", "dictate or type", target = PageTarget.Page(NEW)))
            if (threads == null) add(loading)
            else if (threads.isNotEmpty()) {
                threadRows(threads, 2).forEachIndexed { index, row -> add(row.copy(section = "RECENT".takeIf { index == 0 })) }
                add(PageRow("all-threads", "All conversations", threads.size.toString(), target = PageTarget.Page(THREADS)))
            }
            if (tasks.isNotEmpty()) {
                val counts = listOfNotNull(
                    tasks.count { it.status.isRunning }.takeIf { it > 0 }?.let { "$it running" },
                    tasks.count { it.status == AgentTaskStatus.COMPLETED }.takeIf { it > 0 }?.let { "$it ready" },
                )
                add(PageRow("tasks", "Background tasks", counts.joinToString(" · ").ifBlank { tasks.size.toString() },
                    section = "BACKGROUND", target = PageTarget.Page(TASKS)))
            }
        }
        return NexusPage.Content(revision, "Assistant", PageBody.SelectableList(rows), if (live == null) listOf(goLive) else emptyList(), live = true)
    }

    fun threads(revision: Long, entries: List<AssistantThread>?) = NexusPage.Content(
        revision, "Conversations", PageBody.SelectableList(entries?.let { threadRows(it, 20) } ?: listOf(loading), "No conversations yet"), live = true,
    )

    fun thread(
        revision: Long, id: String, thread: AssistantThread?, canGoLive: Boolean, interactive: Boolean,
        liveActive: Boolean = false, keepConversation: Boolean = true,
    ): NexusPage.Content {
        val title = line(thread?.title.orEmpty(), 48).ifBlank { "New question" }
        // The hub reconciles its pending bubble against surviving ids when old turns roll off.
        val occurrences = mutableMapOf<String, Int>()
        val messages = thread?.messages.orEmpty().mapNotNull { message ->
            val text = message.text.ifBlank { if (message.hadPhoto) "Photo" else return@mapNotNull null }
            val role = if (message.role == "user") ConversationRole.OURS else ConversationRole.RECEIVED
            val key = "${role.wire}-${message.timestampMs}"
            val ordinal = occurrences.getOrDefault(key, 0)
            occurrences[key] = ordinal + 1
            ConversationMessage("$key-$ordinal", role, clip(text, PageTemplateContract.MAX_MESSAGE_TEXT_CHARS))
        }
        val tools = if (canGoLive) listOf(ComposerTool("live", "Go Live", goLive.id, "play")) else emptyList()
        val caption = when {
            liveActive -> "Live is active · open Live from Assistant"
            !keepConversation -> "Not saved · Keep conversation is off"
            else -> null
        }
        if (!interactive) return document(revision, title, caption ?: "Conversation", messages, emptyList())
        val composer = if (liveActive) null else ConversationComposer(
            "Assistant", "send", PageSurfaceContract.MAX_COMPOSE_TEXT_CHARS, true, tools = tools,
        )
        return conversation(revision, title, id, messages, composer, caption)
    }

    fun live(revision: Long, session: String, status: LiveStatus?, messages: List<ConversationMessage>,
             interactive: Boolean, supportsTools: Boolean): NexusPage.Content {
        val caption = status?.let { listOfNotNull(it.state.title, it.pageCameraDetail, it.route.title).joinToString(" · ") } ?: "Live ended"
        val controls = status?.actions().orEmpty()
        if (!interactive) return document(revision, "Assistant Live", caption, messages,
            controls.map { NexusPageActionSpec(it.id, it.label, confirm = false) })
        // Pre-v5 launchers ignore layout and would offer Dictate while Live holds the microphone.
        val composer = if (status == null || !supportsTools) null else {
            // Focus follows the tool id across revisions. Only the action changes on toggle.
            val tools = controls.map {
                val slot = when (it.id) {
                    "live-mute", "live-unmute" -> "audio"
                    "live-end" -> "end"
                    else -> "camera"
                }
                ComposerTool(slot, it.label, it.id, it.glyph)
            }
            val layout = tools.map { ComposerSlot.Tool(it.id) }.toMutableList<ComposerSlot>()
            layout.add(1, ComposerSlot.Type)
            ConversationComposer("Assistant Live", "live-send", PageSurfaceContract.MAX_COMPOSE_TEXT_CHARS, true,
                tools = tools, layout = layout)
        }
        return conversation(revision, "Assistant Live", session, messages, composer, caption)
    }

    private fun conversation(revision: Long, title: String, id: String, messages: List<ConversationMessage>,
                             composer: ConversationComposer?, caption: String? = null): NexusPage.Content {
        val actions = buildList {
            if (composer != null) {
                add(NexusPageActionSpec(composer.sendActionId, "Send", typed = NexusActionType.ComposeSend))
                composer.tools.forEach { add(NexusPageActionSpec(it.actionId, it.label)) }
            }
        }
        return NexusPage.Content(revision, title, PageBody.Conversation(id, newest(messages), caption, composer), actions, live = true)
    }

    private fun document(revision: Long, title: String, caption: String, messages: List<ConversationMessage>,
                         actions: List<NexusPageActionSpec>): NexusPage.Content {
        val segments = listOf(PageSegment("status", PageSegmentKind.HEADER, caption)) + newest(messages).map {
            val speaker = if (it.role == ConversationRole.OURS) "You" else "Assistant"
            PageSegment(it.id, PageSegmentKind.PROSE, "$speaker · ${it.text}")
        }
        val rows = actions.map { PageRow(it.id, it.label, target = PageTarget.Action(it.id)) }
        return NexusPage.Content(revision, title, PageBody.Document(segments, rows), actions, live = true)
    }

    // Reserve room for the action envelope and identity stamps, as Relay does.
    private fun newest(messages: List<ConversationMessage>): List<ConversationMessage> {
        val kept = ArrayDeque<ConversationMessage>()
        var budget = MESSAGE_BUDGET_BYTES
        for (message in messages.asReversed()) {
            budget -= 48 + message.id.length + message.role.wire.length + jsonBytes(message.text)
            if (budget < 0 || kept.size == PageTemplateContract.MAX_MESSAGES) break
            kept.addFirst(message)
        }
        return kept.toList()
    }

    private fun jsonBytes(text: String): Int {
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val c = text[index++]
            bytes += when {
                c == '"' || c == '\\' || c == '/' -> 2
                c.code < 32 -> 6
                c.code < 128 -> 1
                c.code < 2048 -> 2
                c.isHighSurrogate() && text.getOrNull(index)?.isLowSurrogate() == true -> {
                    index++
                    4
                }
                c.isSurrogate() -> 6
                else -> 3
            }
        }
        return bytes
    }

    fun tasks(revision: Long, tasks: List<AgentTask>?) = NexusPage.Content(
        revision, "Background tasks", PageBody.SelectableList(tasks?.map {
            val state = if (it.unread) "${it.status.label} · Unread" else it.status.label
            PageRow(it.id, line(it.title, 120).ifBlank { "Task" }, "$state · ${line(it.hudPreview(), 120)}", target = PageTarget.Page(TASK + it.id))
        } ?: listOf(loading), "No background tasks"), live = true,
    )

    fun task(revision: Long, task: AgentTask): NexusPage.Content {
        val segments = buildList {
            add(PageSegment("status", PageSegmentKind.HEADER, task.status.label))
            add(PageSegment("summary", PageSegmentKind.ASIDE, task.hudNoticeBody()))
            var report = task.report.orEmpty().filterNot { it.isISOControl() && it != '\n' && it != '\t' }
            while (report.isNotEmpty()) {
                val part = clip(report, PageTemplateContract.MAX_TEXT_CHARS)
                if (part.isEmpty()) break
                if (part.isNotBlank()) add(PageSegment("report-$size", PageSegmentKind.PROSE, part))
                report = report.drop(part.length)
            }
        }
        val stop = NexusPageActionSpec(STOP + task.id, "Stop")
        val actions = listOf(stop).filter { task.status.isRunning }
        val rows = actions.map { PageRow(it.id, it.label, target = PageTarget.Action(it.id)) }
        return NexusPage.Content(revision, line(task.title, 48).ifBlank { "Task" }, PageBody.Document(segments, rows), actions, live = true)
    }

    fun placeholder(revision: Long, loading: Boolean) = NexusPage.Content(
        revision, "Assistant", PageBody.Document(listOf(PageSegment("status", PageSegmentKind.ASIDE,
            if (loading) "Loading…" else "No longer available"))), live = true,
    )
}
