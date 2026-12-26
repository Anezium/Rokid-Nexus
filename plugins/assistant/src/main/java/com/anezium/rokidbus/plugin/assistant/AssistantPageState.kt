package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.shared.PageSurfaceContract
import java.util.UUID

/** Main-thread page leases. Each frame keeps its identity while another page covers it. */
internal class AssistantPageState<T>(private val now: () -> Long) {
    data class Key(val generation: Long, val index: Int, val page: String)

    class Frame<T>(val key: Key, var request: T, val threadId: String?) {
        var visible = false
        var visibleUntil: Long? = null
        var dirty = false
        var linkLost = false
        var local: AssistantThread? = null
        var ended: NexusPage.Content? = null
        var handlingAction = false
        private var published: NexusPage.Content? = null

        fun isVisible(now: Long) = visible && visibleUntil?.let { it > now } != false

        fun published(content: NexusPage.Content) {
            published = content.copy(revision = 0)
            dirty = false
        }

        fun publishIfChanged(content: NexusPage.Content, send: () -> Boolean) {
            if (published == content.copy(revision = 0)) dirty = false
            else if (send()) published(content)
        }

        fun isLiveRelated() = key.page == LIVE_PAGE || key.page == ASSISTANT_MAIN_PAGE
    }

    data class Turn(val threadId: String, val question: String, val at: Long) {
        var answered = false
    }

    var turn: Turn? = null
        private set
    private val results = object : LinkedHashMap<String, NexusPageResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NexusPageResult>) = size > 64
    }
    private val frames = linkedMapOf<Key, Frame<T>>()
    private var reserved = UUID.randomUUID().toString()
    private var revision = 0L
    data class Snapshot(
        val threads: List<AssistantThread>,
        val tasks: List<AgentTask>,
        val configured: Boolean,
        val mode: VoiceMode,
    )

    var snapshot: Snapshot? = null
        private set
    val threads get() = snapshot?.threads
    val tasks get() = snapshot?.tasks
    val configured get() = snapshot?.configured == true

    fun loaded(next: Snapshot, publish: (Frame<T>) -> Unit) {
        val previous = snapshot
        snapshot = next
        val threadsChanged = previous?.threads != next.threads
        val tasksChanged = previous?.tasks != next.tasks
        val configChanged = previous?.configured != next.configured || previous.mode != next.mode
        update({ frame ->
            val id = frame.threadId
            when {
                frame.key.page == LIVE_PAGE -> false
                frame.key.page == ASSISTANT_MAIN_PAGE -> threadsChanged || tasksChanged || configChanged
                frame.key.page == AssistantPages.THREADS -> threadsChanged
                id != null -> {
                    val changed = previous?.threads?.find { it.id == id } != thread(id)
                    if (changed) {
                        frame.local = null
                        restoreQuestion(frame)
                    }
                    changed || previous == null || configChanged
                }
                else -> tasksChanged
            }
        }, publish)
    }

    fun next(floor: Long = 0): Long {
        revision = maxOf(revision, floor) + 1
        return revision
    }

    fun open(key: Key, request: T, refresh: Boolean): Frame<T> {
        frames.keys.removeAll { it.generation != key.generation || (it.index == key.index && it != key) }
        val existing = frames[key]
        if ((refresh || existing?.linkLost == true) && existing != null) {
            existing.request = request
            existing.dirty = false
            existing.linkLost = false
            return existing
        }
        val threadId = when {
            key.page == AssistantPages.NEW -> reserved
            key.page.startsWith(AssistantPages.THREAD) -> key.page.removePrefix(AssistantPages.THREAD)
            else -> null
        }
        val frame = Frame(key, request, threadId)
        frames[key] = frame
        restoreQuestion(frame)
        while (frames.size > PageSurfaceContract.MAX_FRAMES) frames.remove(frames.keys.first())
        return frame
    }

    fun consume(id: String) {
        if (reserved == id) reserved = UUID.randomUUID().toString()
    }

    fun thread(id: String) = threads?.firstOrNull { it.id == id }

    fun frame(key: Key) = frames[key]

    fun visible(key: Key) = frame(key)?.takeIf { it.isVisible(now()) }

    fun readingFrame(id: String?) = frames.values.firstOrNull { id != null && it.threadId == id && it.isVisible(now()) }

    fun reading(id: String?) = readingFrame(id) != null

    fun visibility(key: Key, visible: Boolean, duration: Long?): Frame<T>? {
        val frame = frame(key) ?: return null
        if (visible) expireVisibility()
        frame.visible = visible
        frame.visibleUntil = if (visible) duration?.let { now() + it } else null
        return visible(key)
    }

    fun expireVisibility() {
        frames.values.forEach {
            it.visible = false
            it.visibleUntil = null
            it.linkLost = true
        }
    }

    fun expireFrame(key: Key) {
        frames[key]?.let {
            it.visible = false
            it.visibleUntil = null
            it.linkLost = true
        }
    }

    // The phone broker checked the lease before dispatch. A local timer can expire in transit.
    fun action(key: Key, invocationId: String, run: (Frame<T>) -> NexusPageResult): NexusPageResult {
        val frame = frame(key) ?: return NexusPageResult.stale()
        return results.getOrPut(invocationId) {
            // A synchronous Live transition will already be in this action's replacement.
            frame.handlingAction = true
            try {
                run(frame).also { result -> result.replacement?.let(frame::published) }
            } finally {
                frame.handlingAction = false
            }
        }
    }

    var speechPage: Key? = null

    fun close(key: Key, bandActive: Boolean = false, stopSpeech: () -> Unit = {}) {
        frames.remove(key)
        if (speechPage == key) {
            speechPage = null
            if (!bandActive) stopSpeech()
        }
    }

    fun clear() {
        frames.clear()
        results.clear()
        speechPage = null
        turn = null
    }

    fun update(change: (Frame<T>) -> Boolean, publish: (Frame<T>) -> Unit) {
        frames.values.toList().forEach { frame ->
            if (change(frame)) {
                frame.dirty = true
                if (!frame.handlingAction && frame.isVisible(now())) publish(frame)
            }
        }
    }

    fun beginTurn(id: String, question: String, at: Long) {
        consume(id)
        turn = Turn(id, question, at)
        frames.values.forEach(::restoreQuestion)
    }

    fun finishTurn() { turn = null }

    // The launcher page owns its pipeline independently of a Tap immersion.
    fun closeTapSession(close: () -> Unit) {
        if (turn == null) close()
    }

    fun blocksLiveOpen(mode: VoiceMode) = turn != null && mode == VoiceMode.LIVE

    private fun restoreQuestion(frame: Frame<T>) {
        val pending = turn?.takeIf { it.threadId == frame.threadId && !it.answered } ?: return
        val stored = thread(pending.threadId)?.messages.orEmpty()
        if (stored.takeLast(2).any { it.role == "user" && it.timestampMs >= pending.at && it.text == pending.question }) return
        append(frame, pending, "user", pending.question, pending.at)
    }

    fun answer(text: String, at: Long, publish: (Frame<T>) -> Unit) {
        val pending = turn?.takeUnless { it.answered } ?: return
        pending.answered = true
        update({ frame ->
            if (frame.threadId != pending.threadId) return@update false
            // A stored turn may have arrived before a failed Live escalation falls back to text.
            if (frame.local != null) append(frame, pending, "assistant", text, at)
            true
        }, publish)
    }

    private fun append(frame: Frame<T>, pending: Turn, role: String, text: String, at: Long) {
        val previous = frame.local ?: thread(pending.threadId)
        val message = AssistantThreadMessage(role, text, false, null, at)
        frame.local = AssistantThread(pending.threadId, previous?.title ?: pending.question, previous?.createdAtMs ?: at, at,
            (previous?.messages.orEmpty() + message).takeLast(40))
    }
}
