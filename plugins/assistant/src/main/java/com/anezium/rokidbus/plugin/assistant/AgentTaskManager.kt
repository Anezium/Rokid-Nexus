package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusActivityAction
import com.anezium.rokidbus.client.plugin.NexusActivityActivation
import com.anezium.rokidbus.client.plugin.NexusActivityCommand
import com.anezium.rokidbus.client.plugin.NexusActivityCommandResult
import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeAction
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusPageDestination
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.NoticeSurfaceContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal sealed interface AgentTaskStartResult {
    data class Started(val task: AgentTask) : AgentTaskStartResult
    data class Rejected(val code: String, val message: String) : AgentTaskStartResult
}

internal sealed interface AgentTaskCancelResult {
    data class Cancelled(val task: AgentTask) : AgentTaskCancelResult
    data class NotFound(val message: String) : AgentTaskCancelResult
    data class Ambiguous(val running: List<AgentTask>) : AgentTaskCancelResult
}

/**
 * Coordinates background sub-agent tasks independently of the interactive voice session.
 *
 * Closing the Assistant immersion never cancels running sub-agents: [Host.holdOngoingWork] keeps
 * the plugin service alive only while tasks are running or while a completion notice awaits the
 * wearer's Read/Later tap, then releases immediately once idle. A task that finishes while
 * Assistant is open is announced when it closes, so its band never covers the conversation.
 */
internal class AgentTaskManager(
    private val scope: CoroutineScope,
    private val authStore: CodexAuthStore,
    private val taskStore: AgentTaskStore,
    private val backend: SubAgentBackend,
    private val fallbackMainProviderId: () -> String,
    private val host: Host,
    private val clock: () -> Long = System::currentTimeMillis,
    private val noticeHoldFailsafeMs: Long = NOTICE_HOLD_FAILSAFE_MS,
) {
    interface Host {
        val isApproved: Boolean
        val isSessionOpen: Boolean
        val hasActiveBand: Boolean
        val supportsNoticeSurface: Boolean
        val supportsLauncherInteractive: Boolean
        fun holdOngoingWork(): Boolean
        fun releaseOngoingWork()
        fun startActivity(activity: NexusActivity): NexusSdkResult
        fun updateActivity(activity: NexusActivity, significant: Boolean = false): NexusSdkResult
        fun endActivity(): NexusSdkResult
        fun showNotice(notice: NexusNotice): NexusSdkResult
        fun hideNotice(): NexusSdkResult
    }

    private data class RunningEntry(
        val taskId: String,
        val providerId: String,
        val accountScope: String?,
        var job: Job? = null,
    )

    private val running = LinkedHashMap<String, RunningEntry>()
    private var activityActive = false
    private var activeActivityTaskId: String? = null
    private var completionNoticeTaskId: String? = null
    private var readingNoticeActive = false
    private var noticeFailsafeJob: Job? = null

    /** Finished while Assistant was open, oldest first; announced when the wearer closes it. */
    private val awaitingSessionClose = LinkedHashSet<String>()
    private var ongoingHeld = false
    private var lastKnownChatGptAccountId: String? = authStore.chatGptAccountId()
    private val unwatchAuth = authStore.watchChatGptAuthChanges(::onChatGptAuthChanged)

    fun start(
        title: String,
        prompt: String,
        contextSummary: String? = null,
    ): AgentTaskStartResult {
        if (!authStore.subAgentEnabled()) {
            return AgentTaskStartResult.Rejected(
                code = "subagent_disabled",
                message = "Background sub-agent is turned off in Assistant settings.",
            )
        }
        val cleanPrompt = prompt.trim().take(AgentTask.MAX_PROMPT_CHARS)
        if (cleanPrompt.isEmpty()) {
            return AgentTaskStartResult.Rejected(
                code = TOOL_ERROR_INVALID_CALL,
                message = "Task instructions cannot be blank.",
            )
        }
        if (running.size >= MAX_CONCURRENT_TASKS) {
            return AgentTaskStartResult.Rejected(
                code = "subagent_busy",
                message = "Maximum concurrent background tasks ($MAX_CONCURRENT_TASKS) already running.",
            )
        }
        val target = SubAgentTargetResolver.resolve(authStore, fallbackMainProviderId())
        if (!isProviderConfigured(target.providerId)) {
            val label = providerDisplayName(target.providerId)
            return AgentTaskStartResult.Rejected(
                code = "provider_not_configured",
                message = "$label is not configured for background tasks. Check Assistant settings.",
            )
        }
        if (!host.isApproved) {
            return AgentTaskStartResult.Rejected(
                code = "nexus_unavailable",
                message = "Rokid Nexus registration is not active.",
            )
        }
        if (!ensureOngoingWorkHeld()) {
            return AgentTaskStartResult.Rejected(
                code = "background_unavailable",
                message = "Could not start background work right now.",
            )
        }

        val now = clock()
        val task = AgentTask(
            id = UUID.randomUUID().toString(),
            title = AgentTask.normalizeTitle(title, cleanPrompt),
            prompt = cleanPrompt,
            contextSummary = contextSummary?.trim()?.takeIf(String::isNotEmpty)?.take(AgentTask.MAX_CONTEXT_CHARS),
            backendId = backend.id,
            providerId = target.providerId,
            modelId = target.modelId,
            accountScope = target.accountScope,
            status = AgentTaskStatus.RUNNING,
            currentStep = "Starting…",
            steps = listOf(AgentTaskStep("Starting…", now)),
            createdAtMs = now,
            updatedAtMs = now,
        )
        taskStore.upsert(task)

        val entry = RunningEntry(
            taskId = task.id,
            providerId = target.providerId,
            accountScope = target.accountScope,
        )
        running[task.id] = entry
        clearCompletionNoticeTracking()
        publishRunningActivity(task, forceStart = !activityActive)

        entry.job = scope.launch {
            executeTask(task)
        }
        return AgentTaskStartResult.Started(task)
    }

    fun cancel(taskId: String? = null): AgentTaskCancelResult {
        val targetId = when {
            !taskId.isNullOrBlank() -> taskId.trim()
            running.size == 1 -> running.keys.first()
            running.isEmpty() -> return AgentTaskCancelResult.NotFound("No background task is running.")
            else -> {
                val activeTasks = running.keys.mapNotNull(taskStore::task)
                return AgentTaskCancelResult.Ambiguous(activeTasks)
            }
        }
        val entry = running.remove(targetId)
            ?: return AgentTaskCancelResult.NotFound("Task is not currently running.")

        entry.job?.cancel()
        scope.launch { runCatching { backend.cancel(targetId) } }

        val now = clock()
        val updated = taskStore.update(targetId) { current ->
            if (current.status.isTerminal) current
            else current.copy(
                status = AgentTaskStatus.CANCELLED,
                currentStep = null,
                errorMessage = null,
                unread = false,
                updatedAtMs = now,
                completedAtMs = now,
            )
        } ?: AgentTask(
            id = targetId,
            title = "Background task",
            prompt = "",
            status = AgentTaskStatus.CANCELLED,
            createdAtMs = now,
            updatedAtMs = now,
            completedAtMs = now,
        )
        refreshActivityOrEnd()
        releaseOngoingWorkIfIdle()
        return AgentTaskCancelResult.Cancelled(updated)
    }

    fun runningTasks(): List<AgentTask> =
        running.keys.mapNotNull(taskStore::task)

    /**
     * Compact status digest injected into the main Assistant system prompt only when there are
     * active or unread completed tasks, so the wearer can ask follow-up questions naturally.
     */
    fun promptSummary(): String? {
        val all = taskStore.tasks()
        val relevant = all.filter { it.status.isRunning || it.unread }.take(MAX_PROMPT_SUMMARY_TASKS)
        if (relevant.isEmpty()) return null
        return relevant.joinToString("\n") { task ->
            val state = when {
                task.status.isRunning -> "running (${task.currentStep ?: "working"})"
                task.unread -> "${task.status.wireValue}, unread"
                else -> task.status.wireValue
            }
            "- [${task.id}] ${task.title} ($state)"
        }
    }

    fun onSessionOpened() {
        // Opening Assistant hands the notice band to the interactive voice session.
        clearCompletionNoticeTracking()
        releaseOngoingWorkIfIdle()
    }

    /**
     * Announces the latest result that arrived during the session. The hub may still report the
     * session as open here. Results the wearer already read by asking Assistant stay quiet.
     */
    fun onSessionClosed() {
        if (host.hasActiveBand) return
        val finished = awaitingSessionClose.mapNotNull(taskStore::task)
            .filter { it.unread && it.status.isTerminal && canPresent(it) }
        awaitingSessionClose.clear()
        val latest = finished.lastOrNull()
        if (latest == null) releaseOngoingWorkIfIdle()
        else presentCompletionNotice(latest, moreReady = finished.size - 1)
    }

    fun onNoticeAction(actionId: String): Boolean {
        return when {
            actionId.startsWith(ACTION_READ_PREFIX) -> {
                val taskId = actionId.removePrefix(ACTION_READ_PREFIX)
                val task = taskStore.task(taskId)
                if (task == null) {
                    clearCompletionNoticeTracking()
                    host.hideNotice()
                    releaseOngoingWorkIfIdle()
                    return true
                }
                taskStore.markRead(taskId)
                // Replacing the alert with a fresh notice band gives the full reading lifetime
                // derived from the summary length instead of inheriting the alert's short TTL.
                val readingNotice = buildReadingNotice(task)
                val sent = host.showNotice(readingNotice) == NexusSdkResult.SENT
                if (sent) {
                    completionNoticeTaskId = taskId
                    readingNoticeActive = true
                    armNoticeFailsafe(READING_NOTICE_HOLD_FAILSAFE_MS)
                } else {
                    clearCompletionNoticeTracking()
                    releaseOngoingWorkIfIdle()
                }
                true
            }
            actionId.startsWith(ACTION_LATER_PREFIX) -> {
                clearCompletionNoticeTracking()
                host.hideNotice()
                releaseOngoingWorkIfIdle()
                true
            }
            else -> false
        }
    }

    fun onNoticeClosed(reason: NexusNoticeCloseReason) {
        if (completionNoticeTaskId == null) return
        // Every hide of our own already dropped the tracking first, so this echo is about another
        // band, such as the answer that closed with the session just before the alert went up.
        if (reason == NexusNoticeCloseReason.OWNER) return
        // When tapping Read replaces the alert with the reading band, ignore the alert's REPLACED
        // close if we just transitioned into reading mode.
        if (reason == NexusNoticeCloseReason.REPLACED && readingNoticeActive) {
            readingNoticeActive = false
            return
        }
        clearCompletionNoticeTracking()
        releaseOngoingWorkIfIdle()
    }

    fun onActivityCommand(command: NexusActivityCommand): NexusActivityCommandResult? {
        if (!command.actionId.startsWith(ACTION_STOP_PREFIX)) return null
        val taskId = command.actionId.removePrefix(ACTION_STOP_PREFIX)
        return when (cancel(taskId)) {
            is AgentTaskCancelResult.Cancelled -> NexusActivityCommandResult.done("Stopped")
            is AgentTaskCancelResult.NotFound -> NexusActivityCommandResult.stale("Already finished")
            is AgentTaskCancelResult.Ambiguous -> NexusActivityCommandResult.rejected("Multiple running")
        }
    }

    fun onActivityAction(actionId: String): Boolean {
        if (!actionId.startsWith(ACTION_STOP_PREFIX)) return false
        val taskId = actionId.removePrefix(ACTION_STOP_PREFIX)
        cancel(taskId)
        return true
    }

    fun onActivityClosed() {
        activityActive = false
        activeActivityTaskId = null
    }

    fun onRegistrationLost() {
        awaitingSessionClose.clear()
        clearCompletionNoticeTracking()
        activityActive = false
        activeActivityTaskId = null
        // Local tasks can finish or stop cleanly? Without hub registration we cannot hold the
        // activity or deliver completion notices, so cancel running local tasks cleanly.
        val activeIds = running.keys.toList()
        activeIds.forEach { taskId ->
            val entry = running.remove(taskId) ?: return@forEach
            entry.job?.cancel()
            scope.launch { runCatching { backend.cancel(taskId) } }
            val now = clock()
            taskStore.update(taskId) { current ->
                if (current.status.isTerminal) current
                else current.copy(
                    status = AgentTaskStatus.INTERRUPTED,
                    currentStep = null,
                    errorMessage = "Lost connection to Rokid Nexus before finishing.",
                    unread = true,
                    updatedAtMs = now,
                    completedAtMs = now,
                )
            }
        }
        releaseOngoingWorkIfIdle()
    }

    fun dispose() {
        unwatchAuth()
        awaitingSessionClose.clear()
        clearCompletionNoticeTracking()
        val activeIds = running.keys.toList()
        activeIds.forEach { taskId ->
            val entry = running.remove(taskId) ?: return@forEach
            entry.job?.cancel()
        }
        if (activityActive) {
            runCatching { host.endActivity() }
            activityActive = false
            activeActivityTaskId = null
        }
        releaseOngoingWorkIfIdle()
    }

    private suspend fun executeTask(task: AgentTask) {
        var latestStep = task.currentStep
        var completedTask: AgentTask? = null
        try {
            val result = backend.run(task) { rawLabel ->
                val label = AgentTask.normalizeStepLabel(rawLabel)
                if (label.isEmpty() || label == latestStep) return@run
                latestStep = label
                scope.launch {
                    if (task.id !in running) return@launch
                    val now = clock()
                    val updated = taskStore.update(task.id) { current ->
                        if (current.status.isTerminal) current
                        else current.copy(
                            currentStep = label,
                            steps = (current.steps + AgentTaskStep(label, now)).takeLast(AgentTask.MAX_STEPS),
                            updatedAtMs = now,
                        )
                    }
                    if (updated != null && activeActivityTaskId == task.id) {
                        publishRunningActivity(updated, forceStart = false)
                    }
                }
            }
            val now = clock()
            completedTask = withContext(Dispatchers.IO) {
                taskStore.update(task.id) { current ->
                    if (current.status.isTerminal) current
                    else current.copy(
                        providerId = result.providerId,
                        modelId = result.modelId,
                        status = AgentTaskStatus.COMPLETED,
                        currentStep = null,
                        summary = result.summary,
                        report = result.report,
                        errorMessage = null,
                        unread = true,
                        updatedAtMs = now,
                        completedAtMs = now,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val now = clock()
            val message = when (failure) {
                is SubAgentTimeoutException -> "Task timed out before finishing."
                else -> failure.conciseProviderMessage("Background task failed.")
            }.take(AgentTask.MAX_ERROR_CHARS)
            completedTask = withContext(Dispatchers.IO) {
                taskStore.update(task.id) { current ->
                    if (current.status.isTerminal) current
                    else current.copy(
                        status = AgentTaskStatus.FAILED,
                        currentStep = null,
                        errorMessage = message,
                        unread = true,
                        updatedAtMs = now,
                        completedAtMs = now,
                    )
                }
            }
        } finally {
            val removed = running.remove(task.id)
            if (removed != null) {
                refreshActivityOrEnd()
                val finished = completedTask
                when {
                    finished == null || !finished.status.isTerminal || !canPresent(finished) ->
                        releaseOngoingWorkIfIdle()
                    host.isSessionOpen || host.hasActiveBand -> awaitingSessionClose += finished.id
                    else -> presentCompletionNotice(finished)
                }
            }
        }
    }

    private fun canPresent(task: AgentTask): Boolean {
        if (task.providerId == CodexAuthStore.CHATGPT_PROVIDER_ID &&
            task.accountScope != null &&
            authStore.chatGptAccountId() != task.accountScope
        ) {
            return false
        }
        return host.isApproved && host.supportsNoticeSurface
    }

    private fun presentCompletionNotice(task: AgentTask, moreReady: Int = 0) {
        val notice = buildCompletionNotice(task, moreReady)
        val sent = host.showNotice(notice) == NexusSdkResult.SENT
        if (sent) {
            completionNoticeTaskId = task.id
            readingNoticeActive = false
            armNoticeFailsafe(noticeHoldFailsafeMs)
        } else {
            releaseOngoingWorkIfIdle()
        }
    }

    private fun armNoticeFailsafe(delayMs: Long) {
        noticeFailsafeJob?.cancel()
        noticeFailsafeJob = scope.launch {
            delay(delayMs)
            clearCompletionNoticeTracking()
            releaseOngoingWorkIfIdle()
        }
    }

    private fun clearCompletionNoticeTracking() {
        noticeFailsafeJob?.cancel()
        noticeFailsafeJob = null
        completionNoticeTaskId = null
        readingNoticeActive = false
    }

    private fun publishRunningActivity(task: AgentTask, forceStart: Boolean) {
        val activity = buildRunningActivity(task, host.supportsLauncherInteractive)
        val result = if (forceStart || !activityActive) {
            host.startActivity(activity)
        } else {
            host.updateActivity(activity, significant = activeActivityTaskId != task.id)
        }
        if (result == NexusSdkResult.SENT) {
            activityActive = true
            activeActivityTaskId = task.id
        }
    }

    fun restoreActivity() {
        running.keys.firstOrNull()?.let(taskStore::task)?.let { publishRunningActivity(it, forceStart = true) }
    }

    private fun refreshActivityOrEnd() {
        val nextTask = running.keys.firstOrNull()?.let(taskStore::task)
        if (nextTask != null) {
            publishRunningActivity(nextTask, forceStart = !activityActive)
        } else if (activityActive) {
            runCatching { host.endActivity() }
            activityActive = false
            activeActivityTaskId = null
        }
    }

    private fun ensureOngoingWorkHeld(): Boolean {
        if (ongoingHeld) return true
        val held = host.holdOngoingWork()
        ongoingHeld = held
        return held
    }

    private fun releaseOngoingWorkIfIdle() {
        if (running.isNotEmpty() || completionNoticeTaskId != null || awaitingSessionClose.isNotEmpty()) return
        if (!ongoingHeld) return
        ongoingHeld = false
        host.releaseOngoingWork()
    }

    private fun onChatGptAuthChanged() {
        val currentAccount = authStore.chatGptAccountId()
        val previousAccount = lastKnownChatGptAccountId
        if (currentAccount == previousAccount) return
        lastKnownChatGptAccountId = currentAccount

        val toCancel = running.values
            .filter { entry ->
                entry.providerId == CodexAuthStore.CHATGPT_PROVIDER_ID &&
                    (currentAccount == null || entry.accountScope != currentAccount)
            }
            .map(RunningEntry::taskId)
        toCancel.forEach { taskId ->
            val entry = running.remove(taskId) ?: return@forEach
            entry.job?.cancel()
            scope.launch { runCatching { backend.cancel(taskId) } }
        }
        scope.launch(Dispatchers.IO) {
            taskStore.purgeChatGptTasksOutsideAccount(currentAccount)
        }
        if (completionNoticeTaskId != null) {
            val activeNotice = taskStore.task(completionNoticeTaskId!!)
            if (activeNotice == null ||
                (activeNotice.providerId == CodexAuthStore.CHATGPT_PROVIDER_ID &&
                    activeNotice.accountScope != currentAccount)
            ) {
                clearCompletionNoticeTracking()
                host.hideNotice()
            }
        }
        refreshActivityOrEnd()
        releaseOngoingWorkIfIdle()
    }

    private fun isProviderConfigured(providerId: String): Boolean =
        if (providerId == CodexAuthStore.CHATGPT_PROVIDER_ID) {
            authStore.oauthTokens() != null
        } else {
            val preset = ProviderCatalog.preset(providerId) ?: return false
            !authStore.providerApiKey(providerId).isNullOrBlank() &&
                (preset.defaultBaseUrl.isNotBlank() || authStore.providerBaseUrl(providerId).isNotBlank())
        }

    private fun providerDisplayName(providerId: String): String =
        if (providerId == CodexAuthStore.CHATGPT_PROVIDER_ID) "ChatGPT"
        else ProviderCatalog.preset(providerId)?.displayName ?: providerId

    companion object {
        const val MAX_CONCURRENT_TASKS = 2
        const val MAX_PROMPT_SUMMARY_TASKS = 5
        const val ACTION_READ_PREFIX = "agent_read:"
        const val ACTION_LATER_PREFIX = "agent_later:"
        const val ACTION_STOP_PREFIX = "agent_stop:"
        const val COMPLETION_NOTICE_TTL_MS = 20_000L
        const val NOTICE_HOLD_FAILSAFE_MS = 28_000L
        const val READING_NOTICE_HOLD_FAILSAFE_MS = 65_000L
        private const val MAX_NOTICE_EVENT_KEY_CHARS = 128

        internal fun buildRunningActivity(
            task: AgentTask,
            launcherInteractive: Boolean,
        ): NexusActivity {
            val step = (task.currentStep ?: "Working…")
                .replace(Regex("[\\p{Cntrl}]"), " ")
                .trim()
                .ifBlank { "Working…" }
            val headline = task.title
                .replace(Regex("[\\p{Cntrl}]"), " ")
                .trim()
                .truncateAtWordBoundary(ActivitySurfaceContract.MAX_HEADLINE_CHARS)
            val stopId = "$ACTION_STOP_PREFIX${task.id}"
            val stopAction = NexusActivityAction(
                id = stopId,
                glyph = "close",
                label = "Stop",
            )
            return NexusActivity(
                glyph = "assistant",
                primary = "Agent",
                secondary = step.truncateAtWordBoundary(ActivitySurfaceContract.MAX_SECONDARY_CHARS),
                wholeSecondary = step.take(ActivitySurfaceContract.MAX_WHOLE_CHARS),
                headline = headline,
                actions = listOf(stopAction),
                activation = if (launcherInteractive) NexusActivityActivation.COMMANDS else null,
                defaultActionId = if (launcherInteractive) stopId else null,
                eventKey = task.id.take(ActivitySurfaceContract.MAX_EVENT_KEY_CHARS),
            )
        }

        internal fun buildCompletionNotice(task: AgentTask, moreReady: Int = 0): NexusNotice {
            val prefix = if (task.status == AgentTaskStatus.FAILED) "Agent failed · " else "Agent · "
            val maxTitle = (NoticeSurfaceContract.MAX_TITLE_CHARS - prefix.length).coerceAtLeast(8)
            val title = (prefix + task.title.truncateAtWordBoundary(maxTitle))
                .take(NoticeSurfaceContract.MAX_TITLE_CHARS)
            val body = task.hudPreview().ifBlank {
                if (task.status == AgentTaskStatus.FAILED) "Background task failed." else "Background task ready."
            }
            return NexusNotice(
                title = title,
                body = body,
                destination = NexusPageDestination(AssistantPages.TASK + task.id),
                footer = if (moreReady > 0) "+$moreReady more · ask Assistant" else "tap Read or Later",
                actions = listOf(
                    NexusNoticeAction(
                        id = "$ACTION_READ_PREFIX${task.id}",
                        glyph = "assistant",
                        label = "Read",
                    ),
                    NexusNoticeAction(
                        id = "$ACTION_LATER_PREFIX${task.id}",
                        glyph = "close",
                        label = "Later",
                    ),
                ),
                ttlMs = COMPLETION_NOTICE_TTL_MS,
                wakeDisplay = true,
                eventKey = "agent-task-${task.id}".take(MAX_NOTICE_EVENT_KEY_CHARS),
            )
        }

        internal fun buildReadingNotice(task: AgentTask): NexusNotice {
            val title = task.title.truncateAtWordBoundary(NoticeSurfaceContract.MAX_TITLE_CHARS)
                .ifBlank { "Agent" }
            val lines = task.hudNoticeBody()
                .lines()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .take(NoticeSurfaceContract.MAX_LINES)
            return if (lines.size > 1) {
                NexusNotice(
                    title = title,
                    transient = true,
                    lines = lines,
                    footer = "swipe · back to close",
                    eventKey = "agent-read-${task.id}".take(MAX_NOTICE_EVENT_KEY_CHARS),
                )
            } else {
                NexusNotice(
                    title = title,
                    transient = true,
                    body = lines.firstOrNull() ?: task.hudNoticeBody(),
                    footer = "back to close",
                    eventKey = "agent-read-${task.id}".take(MAX_NOTICE_EVENT_KEY_CHARS),
                )
            }
        }
    }
}
