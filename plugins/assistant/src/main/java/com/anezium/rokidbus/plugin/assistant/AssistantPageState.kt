package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.shared.PageSurfaceContract
import java.util.UUID

/** Main-thread page leases. Each frame keeps its identity while another page covers it. */
internal class AssistantPageState<T>(private val now: () -> Long) {
    data class Key(val generation: Long, val index: Int, val page: String)

    class Frame<T>(val key: Key, var request: T, val threadId: String?) {
        var visibleUntil = 0L
        var dirty = false
        var local: AssistantThread? = null
        var ended: NexusPage.Content? = null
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
                    if (changed) frame.local = null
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
        if (refresh && existing != null) {
            existing.request = request
            existing.dirty = false
            return existing
        }
        val threadId = when {
            key.page == AssistantPages.NEW -> reserved
            key.page.startsWith(AssistantPages.THREAD) -> key.page.removePrefix(AssistantPages.THREAD)
            else -> null
        }
        val frame = Frame(key, request, threadId)
        frames[key] = frame
        while (frames.size > PageSurfaceContract.MAX_FRAMES) frames.remove(frames.keys.first())
        return frame
    }

    fun consume(id: String) {
        if (reserved == id) reserved = UUID.randomUUID().toString()
    }

    fun thread(id: String) = threads?.firstOrNull { it.id == id }

    fun visible(key: Key) = frames[key]?.takeIf { it.visibleUntil > now() }

    fun reading(id: String?) = id != null && frames.values.any { it.threadId == id && it.visibleUntil > now() }

    fun visibility(key: Key, duration: Long?): Frame<T>? {
        val frame = frames[key] ?: return null
        if (duration != null) frames.values.forEach { it.visibleUntil = 0 }
        frame.visibleUntil = duration?.let { now() + it } ?: 0
        return visible(key)
    }

    fun close(key: Key) { frames.remove(key) }
    fun clear() { frames.clear() }

    fun update(change: (Frame<T>) -> Boolean, publish: (Frame<T>) -> Unit) {
        frames.values.toList().forEach { frame ->
            if (change(frame)) {
                frame.dirty = true
                if (frame.visibleUntil > now()) publish(frame)
            }
        }
    }

    fun append(id: String, question: String, answer: String? = null, at: Long) {
        consume(id)
        frames.values.filter { it.threadId == id }.forEach { frame ->
            val previous = frame.local ?: thread(id)
            val message = AssistantThreadMessage(if (answer == null) "user" else "assistant", answer ?: question, false, null, at)
            frame.local = AssistantThread(id, previous?.title ?: question, previous?.createdAtMs ?: at, at,
                (previous?.messages.orEmpty() + message).takeLast(40))
        }
    }
}
