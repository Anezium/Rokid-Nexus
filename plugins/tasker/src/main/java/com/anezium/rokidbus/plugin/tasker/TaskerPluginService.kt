package com.anezium.rokidbus.plugin.tasker

import android.os.CancellationSignal
import com.anezium.rokidbus.client.plugin.NexusCard
import com.anezium.rokidbus.client.plugin.NexusPluginService
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSkillInvocation
import com.anezium.rokidbus.client.plugin.NexusSurfaceSession
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillLimits
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TaskerPluginService : NexusPluginService() {
    private var runtime: TaskerPluginRuntime? = null
    private var surface: NexusSurfaceSession? = null
    private val repository by lazy { TaskerRepository(applicationContext) }

    private val workers = Executors.newFixedThreadPool(SkillLimits.MAX_LIVE_INVOCATIONS)
    private val deadlines = Executors.newSingleThreadScheduledExecutor()
    private val queries = ConcurrentHashMap<String, CancellationSignal>()

    override fun onNexusSkillInvoked(invocation: NexusSkillInvocation) {
        val signal = CancellationSignal()
        queries[invocation.invocationId] = signal
        val timeout = deadlines.schedule(
            { signal.cancel() },
            (invocation.remainingMs - TASKER_REPLY_MARGIN_MS).coerceAtLeast(0),
            TimeUnit.MILLISECONDS,
        )
        workers.execute {
            val result = try {
                TaskerSkills({ repository.skillSnapshot(signal) }, repository::broadcast).run(
                    invocation.operationId, invocation.arguments,
                    remainingMs = { invocation.remainingMs },
                    cancelled = { invocation.isCancelled || workers.isShutdown },
                )
            } catch (_: SecurityException) {
                TaskerSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
            } catch (_: Exception) {
                TaskerSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
            } finally {
                timeout.cancel(false)
                queries.remove(invocation.invocationId)
            }
            val sent = when (result) {
                is TaskerSkillOutcome.Completed -> invocation.complete(result.data)
                is TaskerSkillOutcome.Choice -> invocation.needsInput("ambiguous_task", "Which task?", result.choices)
                is TaskerSkillOutcome.Failed -> invocation.fail(result.code)
                TaskerSkillOutcome.Accepted -> invocation.accepted()
                TaskerSkillOutcome.Unknown -> invocation.unknown()
            }
            if (sent == NexusSdkResult.INVALID_PAYLOAD) {
                if (result == TaskerSkillOutcome.Accepted || result == TaskerSkillOutcome.Unknown) invocation.unknown()
                else invocation.fail(SkillErrorCodes.UNAVAILABLE)
            }
        }
    }

    override fun onNexusSkillCancelled(invocation: NexusSkillInvocation) {
        queries[invocation.invocationId]?.let { deadlines.execute { it.cancel() } }
    }

    private val runtimeHost = object : TaskerRuntimeHost {
        override suspend fun refreshTasker(): TaskerSnapshot = repository.refresh()

        override suspend fun runTask(name: String): TaskerRunResult = repository.runTask(name)

        override fun sendCard(card: NexusCard, show: Boolean) {
            val session = surface ?: return
            if (show) session.showCard(card) else session.updateCard(card)
        }

        override fun hideSurface() {
            surface?.hide()
        }
    }

    override fun onNexusOpen() {
        surface = nexusSurfaceSession(SURFACE_ID)
        ensureRuntime().open()
    }

    override fun onNexusClose() {
        runtime?.close()
        surface = null
    }

    override fun onNexusInput(event: NexusInputEvent) {
        runtime?.input(event)
    }

    override fun onDestroy() {
        workers.shutdownNow()
        queries.values.forEach { it.cancel() }
        deadlines.shutdownNow()
        runtime?.destroy()
        runtime = null
        surface = null
        super.onDestroy()
    }

    private fun ensureRuntime(): TaskerPluginRuntime =
        runtime ?: TaskerPluginRuntime(runtimeHost).also { runtime = it }

    private companion object {
        const val SURFACE_ID = "tasker"
    }
}
