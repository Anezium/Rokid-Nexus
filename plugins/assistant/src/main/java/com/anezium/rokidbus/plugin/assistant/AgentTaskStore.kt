package com.anezium.rokidbus.plugin.assistant

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Thread-safe, AES-GCM encrypted, atomic JSON store for background sub-agent tasks.
 *
 * Stored on this phone only, bounded to [maxTasks] newest tasks, and notified across service
 * and phone settings screens via an in-process change hub.
 */
class AgentTaskStore internal constructor(
    filesDir: File,
    private val encryptSecret: (String) -> String = CodexKeystoreAesGcm::encrypt,
    private val decryptSecret: (String) -> String = CodexKeystoreAesGcm::decrypt,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTasks: Int = MAX_TASKS,
    private val fileOperations: AssistantAtomicFileOperations = NioAssistantAtomicFileOperations,
    private val logger: (String) -> Unit = {},
) {
    private val storeFile: File = File(filesDir, STORE_FILE_NAME)
    private val storePath: String = storeFile.absoluteFile.normalize().path

    constructor(
        context: Context,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        filesDir = context.applicationContext.filesDir,
        clock = clock,
        logger = { message -> Log.w(TAG, message) },
    )

    init {
        require(maxTasks > 0)
    }

    fun tasks(): List<AgentTask> = synchronized(fileLock) {
        readTasks().sortedByDescending(AgentTask::updatedAtMs)
    }

    fun task(id: String): AgentTask? = synchronized(fileLock) {
        readTasks().firstOrNull { it.id == id }
    }

    fun unreadCount(): Int = synchronized(fileLock) {
        readTasks().count { it.unread && it.status.isTerminal }
    }

    fun runningCount(): Int = synchronized(fileLock) {
        readTasks().count { it.status.isRunning }
    }

    fun upsert(task: AgentTask) {
        synchronized(fileLock) {
            val current = readTasks().filterNot { it.id == task.id }
            val updated = (current + task)
                .sortedWith(
                    compareByDescending<AgentTask> { it.status.isRunning }
                        .thenByDescending(AgentTask::updatedAtMs),
                )
                .take(maxTasks)
            persist(updated)
        }
        notifyChanged()
    }

    fun update(id: String, transform: (AgentTask) -> AgentTask): AgentTask? {
        val result = synchronized(fileLock) {
            val tasks = readTasks()
            val existing = tasks.firstOrNull { it.id == id } ?: return@synchronized null
            val next = transform(existing)
            val updated = (tasks.filterNot { it.id == id } + next)
                .sortedWith(
                    compareByDescending<AgentTask> { it.status.isRunning }
                        .thenByDescending(AgentTask::updatedAtMs),
                )
                .take(maxTasks)
            persist(updated)
            next
        }
        if (result != null) notifyChanged()
        return result
    }

    fun markRead(id: String): Boolean {
        val changed = synchronized(fileLock) {
            val tasks = readTasks()
            val target = tasks.firstOrNull { it.id == id } ?: return@synchronized false
            if (!target.unread) return@synchronized false
            val updated = tasks.map { if (it.id == id) it.copy(unread = false) else it }
            persist(updated)
            true
        }
        if (changed) notifyChanged()
        return changed
    }

    fun delete(id: String): Boolean {
        val removed = synchronized(fileLock) {
            val tasks = readTasks()
            if (tasks.none { it.id == id }) return@synchronized false
            persist(tasks.filterNot { it.id == id })
            true
        }
        if (removed) notifyChanged()
        return removed
    }

    fun clearFinished(): Int {
        val removed = synchronized(fileLock) {
            val tasks = readTasks()
            val kept = tasks.filter { it.status.isRunning }
            val count = tasks.size - kept.size
            if (count == 0) return@synchronized 0
            persist(kept)
            count
        }
        if (removed > 0) notifyChanged()
        return removed
    }

    fun clearAll() {
        val hadAny = synchronized(fileLock) {
            val existed = storeFile.isFile
            if (existed) storeFile.delete()
            existed
        }
        if (hadAny) notifyChanged()
    }

    /**
     * Marks any persisted local tasks still flagged [AgentTaskStatus.RUNNING] as
     * [AgentTaskStatus.INTERRUPTED]. Called once when a fresh service process starts, since
     * in-process coroutines do not survive process death; remote backends reconcile separately.
     */
    fun recoverOrphanedLocalTasks(activeTaskIds: Set<String> = emptySet()): Int {
        val recovered = synchronized(fileLock) {
            val now = clock()
            val tasks = readTasks()
            var count = 0
            val updated = tasks.map { task ->
                if (
                    task.backendId == AgentTask.LOCAL_BACKEND_ID &&
                    task.status.isRunning &&
                    task.id !in activeTaskIds
                ) {
                    count += 1
                    task.copy(
                        status = AgentTaskStatus.INTERRUPTED,
                        currentStep = null,
                        errorMessage = "Assistant restarted before this task finished.",
                        unread = true,
                        updatedAtMs = now,
                        completedAtMs = now,
                    )
                } else {
                    task
                }
            }
            if (count > 0) persist(updated)
            count
        }
        if (recovered > 0) notifyChanged()
        return recovered
    }

    /**
     * Removes ChatGPT-scoped tasks when the user signs out of ChatGPT or switches to a different
     * ChatGPT account. Tasks created with other providers are untouched.
     */
    fun purgeChatGptTasksOutsideAccount(currentAccountId: String?): Int {
        val removed = synchronized(fileLock) {
            val tasks = readTasks()
            val kept = tasks.filterNot { task ->
                task.providerId == CodexAuthStore.CHATGPT_PROVIDER_ID &&
                    (currentAccountId == null || task.accountScope != currentAccountId)
            }
            val count = tasks.size - kept.size
            if (count > 0) persist(kept)
            count
        }
        if (removed > 0) notifyChanged()
        return removed
    }

    /**
     * The same purge against whatever login is stored now, for sign-outs and account switches made
     * while no [AgentTaskManager] was watching. A login that is stored but cannot be read says
     * nothing about the account, so it removes nothing.
     */
    fun purgeStaleChatGptTasks(authStore: CodexAuthStore): Int {
        val accountId = authStore.chatGptAccountId()
        if (accountId == null && authStore.hasStoredChatGptLogin()) return 0
        return purgeChatGptTasksOutsideAccount(accountId)
    }

    fun addListener(listener: () -> Unit): () -> Unit {
        val set = LISTENERS.computeIfAbsent(storePath) { CopyOnWriteArraySet() }
        set.add(listener)
        return { set.remove(listener) }
    }

    private fun notifyChanged() {
        LISTENERS[storePath]?.forEach { listener -> runCatching(listener) }
    }

    private val fileLock: Any
        get() = FILE_LOCKS.computeIfAbsent(storePath) { Any() }

    private fun readTasks(): List<AgentTask> {
        if (!storeFile.isFile) return emptyList()
        return runCatching {
            val raw = storeFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return@runCatching emptyList()
            val decrypted = decryptSecret(raw)
            val root = JSONObject(decrypted)
            val array = root.optJSONArray(JSON_TASKS) ?: return@runCatching emptyList()
            buildList {
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.let(::agentTaskFromJson)?.let(::add)
                }
            }
        }.onFailure { failure ->
            logger("Agent task store could not be read: ${failure.javaClass.simpleName}")
        }.getOrDefault(emptyList())
    }

    private fun persist(tasks: List<AgentTask>) {
        val payload = JSONObject()
            .put(JSON_VERSION, STORE_VERSION)
            .put(
                JSON_TASKS,
                JSONArray().apply {
                    tasks.forEach { task -> put(task.toJson()) }
                },
            )
            .toString()
        writeAssistantJsonAtomically(storeFile, encryptSecret(payload), fileOperations)
    }

    companion object {
        private const val TAG = "AgentTaskStore"
        private const val STORE_FILE_NAME = "agent_tasks_v1.enc"
        private const val STORE_VERSION = 1
        private const val JSON_VERSION = "version"
        private const val JSON_TASKS = "tasks"
        const val MAX_TASKS = 25

        private val FILE_LOCKS = ConcurrentHashMap<String, Any>()
        private val LISTENERS = ConcurrentHashMap<String, CopyOnWriteArraySet<() -> Unit>>()
    }
}
