package com.anezium.rokidbus.plugin.assistant

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Main-thread only. The gate never opens hardware. It stores a generation and
 * a deadline, never text or audio. Every callback must belong to its own turn.
 */
internal class AssistantFollowUp(
    private val scope: CoroutineScope,
    private val expire: (Long) -> Unit,
) {
    private enum class Phase { OFF, PLAYING, READING, READY, STARTING, LISTENING, SPEAKING }
    private var phase = Phase.OFF
    private var generation = -1L
    private var timer: Job? = null

    fun cancel() {
        timer?.cancel()
        timer = null
        phase = Phase.OFF
        generation = -1L
    }

    // Only a successful, normal, noninteractive answer to a voice turn may arm this.
    fun answered(id: Long, spoken: Boolean) {
        cancel()
        generation = id
        phase = if (spoken) Phase.PLAYING else Phase.READING
        // A lost completion event must never cause a later capture.
        watch(120_000L, close = false)
    }

    fun playbackEnded(id: Long, completed: Boolean) {
        if (id != generation || phase != Phase.PLAYING) return
        if (!completed) cancel() else ready()
    }

    fun readingEnded(id: Long) {
        if (id == generation && phase == Phase.READING) ready()
    }

    private fun ready() {
        phase = Phase.READY
        // Allow the final transcript and history work to settle, never start minutes later.
        watch(4_000L, close = false)
    }

    fun takeReady(id: Long, idle: Boolean, allowed: Boolean): Boolean {
        if (id != generation || phase != Phase.READY) return false
        if (!allowed) { cancel(); return false }
        if (!idle) return false
        cancel()
        return true
    }

    fun opening(id: Long) {
        cancel()
        generation = id
        phase = Phase.STARTING
        watch(4_000L)
    }

    fun capturing(id: Long): Boolean = id == generation &&
        (phase == Phase.STARTING || phase == Phase.LISTENING || phase == Phase.SPEAKING)

    fun listening(id: Long) {
        if (id != generation || phase != Phase.STARTING) return
        phase = Phase.LISTENING
        watch(8_000L)
    }

    // Do not cut off a question that began at the very end of the window.
    fun speechDetected(id: Long) {
        if (!capturing(id) || phase == Phase.SPEAKING) return
        phase = Phase.SPEAKING
        watch(45_000L)
    }

    fun finalReceived(id: Long) {
        if (capturing(id)) cancel()
    }

    fun stopWithoutQuestion(id: Long): Boolean {
        if (!capturing(id)) return false
        cancel()
        return true
    }

    private fun watch(duration: Long, close: Boolean = true) {
        timer?.cancel()
        val ownGeneration = generation
        val ownPhase = phase
        timer = scope.launch {
            delay(duration)
            if (ownGeneration == generation && ownPhase == phase) {
                timer = null
                cancel()
                if (close) expire(ownGeneration)
            }
        }
    }
}
