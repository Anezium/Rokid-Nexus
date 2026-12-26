package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusNoticeUpdate
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusVisionStopReason
import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.PinSurfaceContract
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.NoticeSurfaceContract
import com.anezium.rokidbus.shared.skills.SkillLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class LiveSetup(
    val config: LiveConfig,
    val tools: LiveToolAdapter,
    val valid: () -> Boolean = { true },
    val record: (String, String, Boolean) -> Unit,
)

internal interface LiveHost {
    fun interactive(): Boolean = true
    fun supportsTools(): Boolean = true
    fun microphoneCue(active: Boolean) = Unit
    fun microphone(): Boolean
    fun activity(model: NexusActivity, significant: Boolean): Boolean
    fun pin(model: NexusPin?): Boolean
    fun notice(model: NexusNotice): NexusSdkResult
    fun updateNotice(update: NexusNoticeUpdate): NexusSdkResult
    fun hideNotice(): NexusSdkResult
    fun statusChanged(status: LiveStatus) = Unit
    fun publish(status: LiveStatus)
    fun ended(error: String?)
    fun cameraAllowed(): Boolean
    fun supportsStream(): Boolean = false
    fun openStream(frame: (ByteArray) -> Unit, state: (NexusVisionStopReason?) -> Unit): LiveStream? = null
    suspend fun capture(): ByteArray?
    suspend fun prepare(vision: LiveVisionController, fullDuplex: Boolean): LiveSetup
}

internal fun liveLinked(bits: Int): Boolean =
    bits and LinkStateBits.CXR_CONTROL_UP != 0 && bits and LinkStateBits.SPP_DATA_UP != 0

/** A single-use session. The host, SDK callbacks and state changes run on main. */
internal class AssistantLiveController(
    parent: CoroutineScope,
    private val host: LiveHost,
    private val transport: LiveSessionTransport,
    private val output: LiveOutput,
    private val now: () -> Long,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val hud = LiveHud()
    private var setup: LiveSetup? = null
    private var connected = false
    private var acquired = false
    val awaitingMicrophone get() = !acquired && state == LiveState.CONNECTING
    private var lastSpeech = now()
    private var nextKeepAlive = 0L
    private var receivingAudio = false
    // Playback outlives the provider response, including responses that end in a tool call.
    private var playingItem: String? = null
    private var duplex: Boolean? = null
    // Only enforce the unworn cutoff after the hub has actually reported the glasses as worn;
    // Hi Rokid omits wear events when wear detection is disabled or before the first state edge.
    private var seenWorn = false
    private var unworn: Long? = null
    private var user = ""
    private var typedInput = false
    private var typedResponseStarted = false
    private var mutedTurnPending = false
    private var turnInFlight = false
    private var inputItem: String? = null
    // The item [user] holds only a partial transcription of.
    private var partialItem: String? = null
    private var toolRounds = 0
    private var toolsStarted = 0L
    private var resetTools = false
    private var completedTurn = false
    private var goodbyeAudioPlayed = false
    private var endAfterReply: Job? = null
    private var speechGeneration = 0L
    // Realtime input transcription is asynchronous and may trail response.done.
    private val pendingAnswers = linkedMapOf<String, Pair<String, Boolean>>()
    private var answer = ""
    private var hadImage = false
    private var pendingChoice: String? = null
    private val activeCalls = mutableMapOf<String, Job>()
    private val dispatchedActions = mutableSetOf<String>()
    private val awaitingResults = mutableSetOf<String>()
    private val toolLock = Mutex()
    private var flareJob: Job? = null
    private var showingFlare: String? = null
    var state = LiveState.IDLE
        private set
    private val running get() = state in setOf(LiveState.CONNECTING, LiveState.LISTENING, LiveState.SPEAKING, LiveState.MUTED)
    val status: LiveStatus get() = LiveStatus(if (output.transientLoss) LiveState.MUTED else state,
        output.route, vision.capturing, host.cameraAllowed(), vision.supportsStream, vision.remainingSeconds)
    private val listening get() = acquired && running && status.state != LiveState.MUTED && unworn == null
    private val band = LiveNoticeBand(scope, now, host::notice, host::updateNotice, host::hideNotice,
        cue = { listOfNotNull("MIC".takeIf { listening }, "CAM".takeIf { status.capturingPhoto }).joinToString(" · ") },
        speaking = { running && (output.draining || state == LiveState.SPEAKING) },
    )
    private val vision = LiveVisionController(
        { running && acquired && connected && unworn == null && host.cameraAllowed() }, host::pin, host::capture,
        { hadImage = true; transport.image(it) },
        {
            band.refreshCue()
            if (running) render()
        },
        host::supportsStream, host::openStream, now,
        failed = { if (running) render("Vision unavailable") },
        sendFrame = { if (transport.streamFrame(it)) hadImage = true },
    )

    fun start(bits: Int) {
        check(state == LiveState.IDLE)
        state = LiveState.CONNECTING
        link(bits)
        if (!running) return
        render()
        if (!running) return
        if (!output.resumeAudio()) return stop("Audio focus unavailable")
        if (!host.microphone()) return stop("Glasses microphone unavailable")
        scope.launch {
            val started = now()
            while (running) {
                delay(1000)
                vision.tick()
                if (vision.streaming) render(publishPage = false)
                updateCue()
                if ((state == LiveState.MUTED || output.transientLoss) && now() >= nextKeepAlive) {
                    transport.mutedKeepAlive()
                    nextKeepAlive = now() + 45_000
                }
                when {
                    state == LiveState.CONNECTING && now() - started >= 20_000 -> stop("Live connection timed out")
                    unworn?.let { now() - it >= 10_000 } == true || now() - lastSpeech >= 300_000 -> stop()
                    setup?.valid?.invoke() == false -> stop("Workspace access changed")
                }
            }
        }
        scope.launch {
            try {
                val prepared = host.prepare(vision, output.route == LiveRoute.EARBUDS_FULL_DUPLEX)
                ensureActive()
                setup = prepared
                transport.connect(prepared.config) { event -> scope.launch { receive(event) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                stop("Unable to start Live")
            }
        }
    }

    private fun updateCue() {
        host.microphoneCue(listening)
        band.refreshCue()
    }

    fun hubError(code: String) {
        when (code) {
            ActivitySurfaceContract.ERROR_ACTIVITY_DISABLED -> stop("Live activities disabled")
            PinSurfaceContract.ERROR_PIN_RATE_LIMITED, PinSurfaceContract.ERROR_INVALID_PIN -> if (vision.capturing) {
                val message = if (vision.streaming) "Vision unavailable" else PHOTO_UNAVAILABLE
                vision.stop()
                render(message)
            }
            NoticeSurfaceContract.ERROR_NOTICE_RATE_LIMITED -> band.rejected()
        }
    }

    fun reopened() {
        if (running) render()
    }

    fun microphoneStarted() {
        acquired = true
        updateCue()
        ready()
    }

    private fun ready() {
        if (connected && acquired && state == LiveState.CONNECTING) {
            updateDuplex()
            change(LiveState.LISTENING)
        }
    }

    fun microphoneFrame(pcm: ByteArray) {
        if (state != LiveState.LISTENING && state != LiveState.SPEAKING) return
        if (unworn == null && pcm.size % 2 == 0 && output.microphoneAllowed()) {
            LiveAudioDebugTap.onInput(pcm)
            transport.audio(pcm)
        }
    }

    fun link(bits: Int) {
        if (!running) return
        if (!liveLinked(bits)) return stop("Glasses disconnected")
        if (bits and LinkStateBits.GLASSES_WORN != 0) {
            seenWorn = true
            unworn = null
        } else if (seenWorn && unworn == null) {
            unworn = now()
            vision.stop()
            output.flush()
            playbackEnded()
        }
        updateCue()
    }

    private fun updateDuplex() {
        val full = output.route == LiveRoute.EARBUDS_FULL_DUPLEX
        if (full != duplex) {
            duplex = full
            transport.duplex(full)
        }
    }

    private fun cancelGoodbye() {
        speechGeneration++
        endAfterReply?.cancel()
        endAfterReply = null
        goodbyeAudioPlayed = false
    }

    private fun armGoodbye(timeoutMs: Long = 6_000) {
        endAfterReply?.cancel()
        endAfterReply = scope.launch {
            delay(timeoutMs)
            stop()
        }
    }

    private fun playbackEnded() {
        if (endAfterReply != null && completedTurn && !output.draining) return stop()
        playingItem = null
        if (state == LiveState.SPEAKING) change(LiveState.LISTENING)
    }

    fun routeChanged() {
        if (running) {
            if (output.focusLost && endAfterReply != null) return stop()
            if (output.focusLost && state != LiveState.MUTED) {
                if (state == LiveState.CONNECTING) stop("Audio focus lost") else command("live-mute")
                return
            }
            updateCue()
            if (connected) updateDuplex()
            if (state == LiveState.SPEAKING && (output.route == LiveRoute.NO_PRIVATE_OUTPUT ||
                    !receivingAudio && !output.draining)) {
                playbackEnded()
                return
            }
            render()
        }
    }

    fun command(id: String): Boolean {
        if (!running) return false
        when (id) {
            "live-end" -> stop()
            "live-mute" -> if (state == LiveState.LISTENING || state == LiveState.SPEAKING) {
                val mutedTurn = state == LiveState.SPEAKING || turnInFlight || receivingAudio ||
                    answer.isNotEmpty() || activeCalls.isNotEmpty()
                if (state == LiveState.LISTENING) transport.pauseInput()
                if (receivingAudio) transport.interrupt()
                nextKeepAlive = now() + 45_000
                output.pauseAudio()
                band.hide()
                change(LiveState.MUTED)
                pendingChoice = null
                interrupt()
                mutedTurnPending = mutedTurn
            } else return false
            "live-unmute" -> {
                if (state != LiveState.MUTED || !output.resumeAudio()) return false
                mutedTurnPending = false
                transport.resumeInput()
                change(LiveState.LISTENING)
            }
            "live-see" -> return takePhoto()
            "live-vision" -> {
                if (!vision.startStream()) {
                    render("Vision unavailable")
                    return false
                }
            }
            "live-vision-off" -> vision.stopStream()
            "live-blind" -> {
                vision.stop()
                render()
            }
            else -> return false
        }
        return true
    }

    /** A second tap during a capture is already being served: it neither fails nor takes another. */
    private fun takePhoto(): Boolean {
        if (vision.capturing) return true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (vision.shoot() == false) render(PHOTO_UNAVAILABLE)
        }
        return vision.capturing
    }

    fun ask(text: String): Boolean {
        val question = text.trim()
        if (question.isEmpty() || question.length > 1000 || !connected || !acquired ||
            state !in setOf(LiveState.LISTENING, LiveState.MUTED) || unworn != null || endAfterReply != null ||
            turnInFlight || activeCalls.isNotEmpty() ||
            awaitingResults.isNotEmpty() || pendingChoice != null || setup?.valid?.invoke() != true
        ) return false
        beginInput()
        turnInFlight = true
        user = question
        typedInput = true
        typedResponseStarted = false
        hud.add(true, question)
        transport.choice(question)
        render()
        return true
    }

    fun choose(id: String) {
        if (!running || !id.startsWith(LIVE_CHOICE)) return
        val parts = id.removePrefix(LIVE_CHOICE).split(':')
        if (parts.size != 2 || parts.first() != pendingChoice) return
        val selected = setup?.tools?.select(parts.first(), parts.last().toIntOrNull() ?: return) ?: return
        pendingChoice = null
        lastSpeech = now()
        beginInput()
        turnInFlight = true
        user = selected.first
        partialItem = null
        band.choiceMade()
        band.question(user)
        transport.choice(selected.second)
    }

    fun noticeClosed(reason: NexusNoticeCloseReason) {
        pendingChoice = null
        band.closed(reason)
    }

    fun noticeTapped() = band.tapped()

    private fun receive(event: LiveEvent) {
        if (!running) return
        if (setup?.valid?.invoke() == false) return stop("Workspace access changed")
        when (event) {
            LiveEvent.Ready -> {
                connected = true
                ready()
            }
            LiveEvent.Failed -> stop("Live connection failed. Check key and model.")
            is LiveEvent.Fatal -> stop(event.message)
            LiveEvent.SessionEnding -> stop("Live session limit reached. Start Live again to continue.")
            is LiveEvent.ReplyFailed -> {
                interrupt()
                if (!band.message(event.message)) render(event.message)
            }
            LiveEvent.SpeechStarted -> if (state != LiveState.MUTED) {
                turnInFlight = true
                cancelGoodbye()
                beginInput()
                if (output.draining) {
                    playingItem?.let { transport.truncate(it, output.playedMs) }
                    output.flush()
                    band.interrupted()
                    playbackEnded()
                }
            }
            LiveEvent.AudioBoundary -> {
                // A function call can end an OpenAI audio item without ending the user turn.
                receivingAudio = false
                output.finishResponse(null)
                if (!output.draining) playbackEnded()
            }
            is LiveEvent.Truncate -> transport.truncate(event.item, output.playedMs)
            LiveEvent.Interrupted -> {
                // While muted, a trailing interruption belongs to the previous turn, not a newly typed question.
                if (state == LiveState.MUTED && typedInput && mutedTurnPending) {
                    mutedTurnPending = false
                    typedResponseStarted = false
                    answer = ""
                    return
                }
                mutedTurnPending = false
                lastSpeech = now()
                interrupt()
            }
            is LiveEvent.Audio -> if (state != LiveState.MUTED && unworn == null) {
                if (endAfterReply != null) armGoodbye(30_000)
                turnInFlight = true
                receivingAudio = true
                if (output.play(event.pcm)) {
                    if (endAfterReply != null) goodbyeAudioPlayed = true
                    playingItem = event.item
                    change(LiveState.SPEAKING)
                }
            }
            is LiveEvent.InputItem -> if (state != LiveState.MUTED) {
                turnInFlight = true
                beginInput()
                inputItem = event.id
            }
            is LiveEvent.Transcript -> {
                if (event.user) {
                    // A partial is no use to a turn that is already over; its completion follows.
                    if (!event.replace && event.itemId in pendingAnswers) return
                    val late = event.itemId?.let(pendingAnswers::remove)
                    if (late != null) {
                        if (event.text.isNotBlank()) {
                            hud.completeInput(event.itemId, event.text)
                            band.lateQuestion(event.text, late.first)
                            setup?.record?.invoke(event.text, late.first, late.second)
                            render()
                        }
                        return
                    }
                    // Realtime can finish transcribing an interrupted item. Gemini instead
                    // starts the next voice input with an untagged transcription.
                    if (state == LiveState.MUTED || event.itemId != null && event.itemId != inputItem) return
                    if (event.text.isNotBlank()) {
                        turnInFlight = true
                        beginInput()
                        if (typedInput) {
                            typedInput = false
                            typedResponseStarted = false
                            user = ""
                        }
                    }
                    val heard = if (event.replace || event.itemId != null && event.itemId != partialItem) "" else user
                    partialItem = event.itemId.takeUnless { event.replace }
                    user = (heard + event.text).take(8192)
                    if (state != LiveState.MUTED) band.question(user)
                    if (event.replace && user.isNotBlank()) render(publishPage = false)
                } else {
                    if (state == LiveState.MUTED && !typedInput) return
                    turnInFlight = true
                    if (typedInput) typedResponseStarted = true
                    answer = (if (event.replace) event.text else answer + event.text).take(NoticeSurfaceContract.MAX_BODY_CHARS)
                    if (state != LiveState.MUTED) band.answer(answer, complete = false)
                }
            }
            is LiveEvent.Calls -> execute(event.calls)
            is LiveEvent.Cancel -> {
                awaitingResults.removeAll(event.ids)
                cancelReads(event.ids)
            }
            LiveEvent.Done -> {
                if (state == LiveState.MUTED && typedInput && !typedResponseStarted && mutedTurnPending) {
                    mutedTurnPending = false
                    return
                }
                mutedTurnPending = false
                finishTurn()
            }
        }
    }

    private fun beginInput() {
        lastSpeech = now()
        if (completedTurn && activeCalls.isEmpty()) {
            setup?.tools?.nextTurn()
            completedTurn = false
            resetTools = false
        }
    }

    private fun execute(calls: List<AssistantToolCall>) {
        val prepared = setup ?: return
        if (calls.map { it.callId }.distinct().size != calls.size || activeCalls.isNotEmpty() ||
            !running || unworn != null || state == LiveState.MUTED && !typedInput) {
            transport.results(calls.map { it to liveJson("ok" to false, "code" to "unavailable") })
            return
        }
        turnInFlight = true
        if (typedInput) typedResponseStarted = true
        if (resetTools) {
            // Completed turns clear the action guard even if a tool call arrives before
            // inputTranscription; interrupted turns keep dispatched writes protected.
            prepared.tools.nextTurn(preserveActions = !completedTurn)
            resetTools = false
            completedTurn = false
        }
        if (toolRounds++ == 0) toolsStarted = now()
        if (toolRounds > SkillLimits.ASSISTANT_MAX_TOOL_ROUNDS ||
            now() - toolsStarted >= SkillLimits.ASSISTANT_TURN_DEADLINE_MS
        ) return stop("Live tool limit reached")
        // The hub permits one skill invocation per session. Give every call its own job so
        // cancellation can remove a queued sibling without aborting an already dispatched write.
        val generation = speechGeneration
        val outputs = mutableListOf<Pair<AssistantToolCall, JSONObject>>()
        val jobs = calls.map { call ->
            awaitingResults += call.callId
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    toolLock.withLock {
                        val result = prepared.tools.execute(call, dispatched = { dispatchedActions += call.callId }) { event ->
                            if (event.choices != null) {
                                pendingChoice = event.choices.token
                                band.choice(hud.choices(event.choices))
                            } else if (call.name != TAKE_PHOTO_TOOL_NAME) render(event.summary)
                        }
                        ensureActive()
                        outputs += call to result
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    stop("Live tool unavailable")
                } finally {
                    if (activeCalls[call.callId] === coroutineContext[Job]) {
                        dispatchedActions.remove(call.callId)
                        activeCalls.remove(call.callId)
                    }
                }
            }
            activeCalls[call.callId] = job
            job
        }
        jobs.forEach { it.start() }
        scope.launch {
            jobs.joinAll()
            val deliver = outputs.filter { it.first.callId in awaitingResults }
            calls.forEach { awaitingResults.remove(it.callId) }
            if (!prepared.valid()) stop("Workspace access changed")
            else if (deliver.isNotEmpty()) {
                val ending = deliver.any { (call, result) -> call.name == END_LIVE && result.optBoolean("ending") }
                if (ending && generation == speechGeneration) armGoodbye()
                transport.results(deliver)
            }
        }
    }

    private fun cancelReads(ids: Set<String>) {
        (ids - dispatchedActions).forEach { activeCalls.remove(it)?.cancel() }
    }

    private fun interrupt() {
        turnInFlight = false
        cancelGoodbye()
        cancelReads(activeCalls.keys.toSet())
        toolRounds = 0
        resetTools = true
        completedTurn = false
        inputItem = null
        partialItem = null
        band.interrupted()
        output.flush()
        playingItem = null
        receivingAudio = false
        answer = ""
        user = ""
        typedInput = false
        typedResponseStarted = false
        mutedTurnPending = false
        hadImage = false
        if (state == LiveState.SPEAKING) change(LiveState.LISTENING)
    }

    private fun finishTurn() {
        turnInFlight = false
        val text = answer.trim()
        if (text.isNotEmpty()) {
            val id = inputItem
            if (id != null && (user.isBlank() || partialItem == id)) {
                if (pendingAnswers.size == 6) pendingAnswers.remove(pendingAnswers.keys.first())
                pendingAnswers[id] = text to hadImage
                hud.reserveInput(id)
            } else {
                val spoken = user.trim()
                if (!typedInput && spoken.isNotBlank()) hud.add(true, spoken)
                setup?.record?.invoke(spoken.ifBlank { "(Live voice)" }, text, hadImage)
            }
            hud.add(false, text)
        }
        val shown = text.isNotEmpty() && state != LiveState.MUTED
        if (shown) band.answer(text, complete = true)
        // Speech lost before it was heard: the written reply gets its reading time again.
        output.finishResponse(if (!shown) null else ({
            if (running && state != LiveState.MUTED) band.repeat(text)
        }))
        receivingAudio = false
        answer = ""
        if (text.isNotEmpty() || activeCalls.isEmpty()) {
            user = ""
            typedInput = false
            typedResponseStarted = false
            hadImage = false
        }
        mutedTurnPending = false
        toolRounds = 0
        inputItem = null
        partialItem = null
        resetTools = true
        completedTurn = true
        if (endAfterReply != null) {
            when {
                output.draining -> armGoodbye(30_000)
                !goodbyeAudioPlayed && text.isNotEmpty() -> {
                    armGoodbye(3_500)
                    if (state == LiveState.SPEAKING) change(LiveState.LISTENING)
                    return
                }
                else -> return stop()
            }
        }
        if (state == LiveState.SPEAKING && !output.draining) playbackEnded() else render()
    }

    private fun change(next: LiveState) {
        if (state == next) return
        state = next
        updateCue()
        render()
    }

    private fun render(event: String? = null, publishPage: Boolean = true) {
        // A band on screen says it in its footer; the island under it has no reason to flare too.
        val flare = event?.takeUnless(band::status)
        if (flare != null) {
            flareJob?.cancel()
            showingFlare = AssistantPages.line(flare, 40).takeIf(String::isNotBlank)
            flareJob = scope.launch {
                delay(3500)
                showingFlare = null
                render()
            }
        }
        val model = hud.activity(status, flare, user)
        val current = if (flare == null && showingFlare != null) model.copy(headline = showingFlare) else model
        if (!host.activity(current, flare != null)) return stop("Live controls unavailable")
        host.statusChanged(status)
        if (publishPage) host.publish(status)
    }

    fun page(floor: Long = 0, pageId: String = LIVE_PAGE, goLive: Boolean = false): NexusPage.Content =
        hud.page(status.takeIf { running }, floor, pageId == LIVE_PAGE && !goLive && host.interactive(), host.supportsTools())

    fun stop(error: String? = null) {
        if (!running) return
        band.hide()
        state = LiveState.ENDING
        updateCue()
        vision.stop()
        scope.cancel()
        transport.close()
        output.close()
        state = if (error == null) LiveState.IDLE else LiveState.ERROR
        host.ended(error)
    }

    private companion object {
        const val PHOTO_UNAVAILABLE = "Photo unavailable"
    }
}
