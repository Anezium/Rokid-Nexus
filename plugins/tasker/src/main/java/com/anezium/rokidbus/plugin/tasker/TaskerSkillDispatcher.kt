package com.anezium.rokidbus.plugin.tasker

import android.os.CancellationSignal
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSkillInvocation
import com.anezium.rokidbus.shared.skills.SkillErrorCodes
import com.anezium.rokidbus.shared.skills.SkillLimits
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal class TaskerSkillDispatcher(
    private val workers: ExecutorService = Executors.newFixedThreadPool(SkillLimits.MAX_LIVE_INVOCATIONS),
    private val deadlines: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
) {
    private val queries = ConcurrentHashMap<String, CancellationSignal>()
    val isShutdown get() = workers.isShutdown || deadlines.isShutdown

    fun invoke(invocation: NexusSkillInvocation, repository: TaskerRepository) {
        submit(invocation.invocationId, invocation.remainingMs, onRejected = {
            invocation.fail(SkillErrorCodes.UNAVAILABLE)
        }) { signal ->
            val result = try {
                TaskerSkills({ repository.skillSnapshot(signal) }, repository::broadcast).run(
                    invocation.operationId, invocation.arguments,
                    remainingMs = { invocation.remainingMs },
                    cancelled = { invocation.isCancelled || isShutdown },
                )
            } catch (_: SecurityException) {
                TaskerSkillOutcome.Failed(SkillErrorCodes.SETUP_REQUIRED)
            } catch (_: Exception) {
                TaskerSkillOutcome.Failed(SkillErrorCodes.UNAVAILABLE)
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

    fun submit(id: String, remainingMs: Long, onRejected: () -> Unit, work: (CancellationSignal) -> Unit) {
        if (isShutdown) return onRejected()
        val signal = CancellationSignal()
        queries[id] = signal
        val timeout = try {
            deadlines.schedule({ signal.cancel() }, (remainingMs - TASKER_REPLY_MARGIN_MS).coerceAtLeast(0),
                TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            queries.remove(id, signal)
            return onRejected()
        }
        fun cleanup() {
            timeout.cancel(false)
            queries.remove(id, signal)
        }
        try {
            workers.execute {
                try {
                    work(signal)
                } finally {
                    cleanup()
                }
            }
        } catch (_: RejectedExecutionException) {
            cleanup()
            onRejected()
        }
    }

    fun cancel(id: String) {
        if (isShutdown) return
        val signal = queries[id] ?: return
        try {
            deadlines.execute { signal.cancel() }
        } catch (_: RejectedExecutionException) {
            signal.cancel()
        }
    }

    fun shutdown() {
        workers.shutdownNow()
        queries.values.forEach { it.cancel() }
        queries.clear()
        deadlines.shutdownNow()
    }
}
