package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusNoticeUpdate
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusVisionStopReason
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.skills.SkillChoice
import com.anezium.rokidbus.shared.skills.SkillInputRequest
import com.anezium.rokidbus.shared.skills.SkillStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantLiveControllerTest {
    private fun Session.endByVoice() = emit(LiveEvent.Calls(listOf(AssistantToolCall("end", END_LIVE, "{}"))))

    @Test fun bargeInAllowsAnotherEndAndFocusLossStopsIt() = runTest {
        val s = start()
        s.endByVoice()
        runCurrent()
        s.emit(LiveEvent.Interrupted)
        runCurrent()
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("again", END_LIVE, "{}"))))
        runCurrent()
        assertTrue(s.results.last().second.getBoolean("ending"))
        assertEquals(2, s.results.size)
        s.focusLost = true
        s.live.routeChanged()
        assertEquals(1, s.ended)
    }

    @Test fun goodbyeExtendsAudioAlreadyInProgress() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.emit(LiveEvent.Audio(ByteArray(40)))
        runCurrent()
        s.endByVoice()
        runCurrent()
        s.emit(LiveEvent.Audio(ByteArray(40)))
        advanceTimeBy(6_001)
        assertEquals(0, s.ended)
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals(1, s.ended)
    }

    @Test fun goodbyeStopsOnlyAfterPlaybackDrains() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.endByVoice()
        runCurrent()
        val result = s.results.single().second
        assertTrue(result.getBoolean("ok") && result.getBoolean("ending"))
        s.draining = true
        s.emit(LiveEvent.Audio(ByteArray(40)))
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals(0, s.ended)
        s.draining = false
        s.live.routeChanged()
        assertEquals(1, s.ended)
        assertNull(s.lastError)
    }

    @Test fun goodbyeStopsOnTextOnlyCompletionOrStalledPlayback() = runTest {
        for (draining in listOf(false, true)) {
            val s = start()
            s.endByVoice()
            runCurrent()
            s.draining = draining
            s.emit(LiveEvent.Transcript(false, "Goodbye"))
            s.emit(LiveEvent.Done)
            runCurrent()
            val timeout = if (draining) 30_000L else 3_500L
            advanceTimeBy(timeout - 1)
            assertEquals(0, s.ended)
            assertEquals("Goodbye", s.band?.body)
            advanceTimeBy(2)
            assertEquals(1, s.ended)
            assertNull(s.lastError)
        }
    }

    @Test fun goodbyeTimesOutWithoutReplyAndBargeInCancelsIt() = runTest {
        for (event in listOf(null, LiveEvent.SpeechStarted, LiveEvent.Interrupted)) {
            val s = start()
            s.endByVoice()
            runCurrent()
            if (event != null) {
                s.emit(event)
                s.emit(LiveEvent.Done)
            }
            advanceTimeBy(6_001)
            assertEquals(if (event == null) 1 else 0, s.ended)
            s.live.stop()
        }
    }

    @get:Rule val folder = TemporaryFolder()
    private val linked = LinkStateBits.CXR_CONTROL_UP or LinkStateBits.SPP_DATA_UP
    private val worn = linked or LinkStateBits.GLASSES_WORN

    private inner class Session(scope: TestScope, transport: LiveSessionTransport? = null, output: LiveOutput? = null) : LiveHost, LiveSessionTransport, LiveOutput {
        val history = AssistantThreadStore(folder.newFolder())
        val skills = FakeSkillTransport()
        val workspaceTurn = FakeWorkspaceTurn()
        val cards = mutableListOf<Pair<NexusActivity, Boolean>>()
        val notices = mutableListOf<NexusNotice>()
        val noticeUpdates = mutableListOf<NexusNoticeUpdate>()
        var hides = 0
        /** The band as the glasses hold it: the last show with its patches applied. */
        var band: NexusNotice? = null
        var cue: NexusPin? = null
        var sent = 0
        var images = 0
        var flushes = 0
        var closes = 0
        var ended = 0
        var lastError: String? = null
        var choice = ""
        val results = mutableListOf<Pair<AssistantToolCall, JSONObject>>()
        var pauses = 0
        var interrupts = 0
        override var focusLost = false
        var keepAlives = 0
        override fun pauseInput() { pauses++ }
        override fun mutedKeepAlive() { keepAlives++ }
        lateinit var emit: (LiveEvent) -> Unit
        val live = AssistantLiveController(scope, this, transport ?: this, output ?: this) { scope.testScheduler.currentTime }
        override var route = LiveRoute.NO_PRIVATE_OUTPUT
        override var draining = false
        override var playedMs = 0L
        var truncated = 0L
        var onLost: (() -> Unit)? = null
        override fun truncate(item: String, playedMs: Long) { truncated = playedMs }
        override fun finishResponse(onLost: (() -> Unit)?) { this.onLost = onLost }
        override fun microphone() = true
        override fun play(bytes: ByteArray) = route != LiveRoute.NO_PRIVATE_OUTPUT
        override fun microphoneAllowed() = true
        override fun flush() { flushes++ }
        override fun activity(model: NexusActivity, significant: Boolean) = cards.add(model to significant)
        override fun pin(model: NexusPin?): Boolean { cue = model; return true }
        override fun notice(model: NexusNotice): NexusSdkResult {
            notices += model
            band = model
            return NexusSdkResult.SENT
        }
        override fun updateNotice(update: NexusNoticeUpdate): NexusSdkResult {
            noticeUpdates += update
            band = band?.let { AssistantNoticePacer.applyUpdate(it, update) }
            return NexusSdkResult.SENT
        }
        override fun hideNotice(): NexusSdkResult {
            hides++
            band = null
            return NexusSdkResult.SENT
        }
        var publishes = 0
        override fun publish(status: LiveStatus) { publishes++ }
        override fun ended(error: String?) {
            ended++
            lastError = error
        }
        override fun cameraAllowed() = true
        var capable = false
        var streamStops = 0
        var incoming: ((ByteArray) -> Unit)? = null
        var terminal: ((NexusVisionStopReason?) -> Unit)? = null
        override fun supportsStream() = capable
        override fun openStream(frame: (ByteArray) -> Unit, state: (NexusVisionStopReason?) -> Unit): LiveStream {
            incoming = frame
            terminal = state
            state(null)
            return LiveStream { streamStops++ }
        }
        var captures = 0
        var shot: suspend () -> ByteArray? = { byteArrayOf(1) }
        override suspend fun capture(): ByteArray? {
            captures++
            return shot()
        }
        override suspend fun prepare(vision: LiveVisionController, fullDuplex: Boolean): LiveSetup {
            val memory = AssistantSkillMemory()
            val gateway = AssistantSkillGateway(skills).also { skills.gateway = it }
            val tool = PluginSkillTool(skillEntry("stops"), gateway, { "test-session" }, { "test-turn" }, memory)
            val write = PluginSkillTool(skillEntry("save", effect = com.anezium.rokidbus.shared.skills.SkillEffect.ACTION),
                gateway, { "test-session" }, { "test-turn" }, memory)
            val workspace = LiveWorkspace(workspaceTurn, { workspaceTurn })
            val registry = AssistantToolRegistry(liveCameraTools(vision) + workspace + endLiveTool, dynamicDefinitions = { listOf(tool, write) })
            val tools = LiveToolAdapter(registry, memory, workspace)
            val id = history.newThreadId()
            return LiveSetup(LiveConfig("", "", "", false, liveArray()), tools, tools::valid) { u, a, im ->
                history.appendTurn(id, u, a, im)
            }
        }
        override fun connect(config: LiveConfig, listener: (LiveEvent) -> Unit) { emit = listener }
        override fun audio(pcm: ByteArray) { sent++ }
        override fun image(jpeg: ByteArray) { images++ }
        override fun streamFrame(jpeg: ByteArray): Boolean {
            images++
            return true
        }
        override fun choice(text: String) { choice += text }
        override fun results(outputs: List<Pair<AssistantToolCall, JSONObject>>) { results.addAll(outputs) }
        override fun interrupt() { interrupts++ }
        override fun close() { closes++ }
    }

    private fun TestScope.start(): Session = Session(this).also {
        it.live.start(worn)
        runCurrent()
        it.emit(LiveEvent.Ready)
        runCurrent()
        assertEquals(LiveState.CONNECTING, it.live.state)
        it.live.microphoneStarted()
        assertEquals(LiveState.LISTENING, it.live.state)
    }

    @Test fun realtimeDrainingSpeechTruncatesOnlyPlaybackAndKeepsControlsAndTools() = runTest {
        lateinit var s: Session
        val playback = LiveAudioBridgeTest.Playback { s.live.routeChanged() }
        playback.verified = true
        val socket = FakeLiveSocket()
        s = Session(this, OpenAiRealtimeTransport(socket), playback.bridge)
        s.live.start(worn)
        playback.bridge.pump()
        runCurrent()
        s.live.microphoneStarted()
        socket.listener.opened()
        fun frame(json: String) {
            socket.listener.received(json)
            runCurrent()
        }
        frame("""{"type":"session.updated"}""")
        val updates = socket.sent.size
        fun reply(id: String) {
            frame("""{"type":"response.created"}""")
            frame("""{"type":"response.output_audio.delta","item_id":"$id","delta":"${ByteArray(960).base64Live()}"}""")
            playback.bridge.pump()
            frame("""{"type":"response.done"}""")
            assertEquals(LiveState.SPEAKING, s.live.state)
        }
        reply("first")
        playback.head = 480
        playback.bridge.pump()
        assertEquals(LiveState.LISTENING, s.live.state)
        reply("second")
        playback.head += 240
        assertTrue(s.live.command("live-see"))
        s.skills.handler = { null }
        frame("""{"type":"response.created"}""")
        frame("""{"type":"response.function_call_arguments.done","name":"sk_transit__stops","call_id":"c","arguments":"{}"}""")
        frame("""{"type":"response.done"}""")
        assertEquals(LiveState.SPEAKING, s.live.state)
        frame("""{"type":"input_audio_buffer.speech_started"}""")
        val cut = socket.sent.last()
        assertEquals("conversation.item.truncate", cut.getString("type"))
        assertEquals("second", cut.getString("item_id"))
        assertEquals(10L, cut.getLong("audio_end_ms"))
        assertEquals(1, playback.flushes)
        assertEquals(LiveState.LISTENING, s.live.state)
        assertEquals(0, playback.released)
        assertEquals(updates, socket.sent.count { it.optString("type") == "session.update" })
        assertTrue(s.skills.cancels.isEmpty())
        assertEquals(1, s.skills.invocations.size)
        frame("""{"type":"response.done","response":{"status":"failed","status_details":{"error":{"code":"insufficient_quota"}}}}""")
        assertFalse(s.notices.last().transient)
        assertTrue(s.notices.last().body.orEmpty().contains("quota"))
        s.live.stop()
    }

    @Test fun liveActivityCameraFallbackAndConversation() = runTest {
        val s = start()
        val first = s.cards.last().first
        assertEquals(LIVE_PAGE, first.destination?.pageId)
        assertFalse(s.cards.last().second)
        assertEquals("Listening", first.secondary)
        assertNull(s.cue)
        s.shot = { delay(2_000); byteArrayOf(1) }
        assertTrue(s.live.command("live-see"))
        assertEquals("CAM", s.cue?.title)
        assertEquals("Listening · Photo…", s.cards.last().first.secondary)
        assertTrue("a second tap is ignored", s.live.command("live-see"))
        advanceTimeBy(2_000)
        runCurrent()
        assertNull(s.cue)
        assertEquals("Listening", s.cards.last().first.secondary)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, s.captures)
        assertEquals(1, s.images)
        assertFalse("the island does not flare", s.cards.any { it.second })
        assertEquals(first.eventKey, s.cards.last().first.eventKey)
        s.emit(LiveEvent.Transcript(true, "question"))
        s.emit(LiveEvent.Audio(ByteArray(2)))
        s.emit(LiveEvent.Transcript(false, "answer"))
        s.emit(LiveEvent.Done)
        runCurrent()
        advanceTimeBy(300)
        assertEquals("answer", s.band?.body)
        val page = s.live.page(10)
        assertTrue(page.revision > 10)
        for (controls in listOf(s.live.page(pageId = ASSISTANT_MAIN_PAGE), s.live.page(goLive = true))) {
            assertEquals(listOf("Mute", "Photo", "End"), controls.actions.map { it.label })
            assertTrue((controls.body as PageBody.Document).segments.last().text.contains("answer"))
        }
        assertEquals(listOf("question", "answer"), (page.body as PageBody.Conversation).messages.map { it.text })
        assertEquals(listOf("Mute", "Photo", "End"), s.cards.last().first.actions.map { it.label })
        val thread = s.history.threads().single()
        assertTrue(thread.messages.first().hadPhoto)
        assertTrue(liveInstructions("prompt", thread.messages).contains("answer"))
        assertTrue(s.live.command("live-end"))
        assertNull(s.cue)
        assertEquals(2, s.closes)
        assertTrue(s.live.page().live)
        s.emit(LiveEvent.Ready)
        runCurrent()
        assertEquals(LiveState.IDLE, s.live.state)
    }

    @Test fun onlyInvalidatingSuppliedWorkspaceEvidenceEndsLive() = runTest {
        val unused = start()
        unused.workspaceTurn.revision++
        advanceTimeBy(1100)
        assertEquals(LiveState.LISTENING, unused.live.state)
        unused.live.stop()
        val used = start()
        used.workspaceTurn.result = WorkspaceSearchResult("matches", 1)
        used.emit(LiveEvent.Calls(listOf(AssistantToolCall("search", SEARCH_WORKSPACE_TOOL_NAME, """{"query":"term"}"""))))
        runCurrent()
        assertTrue(used.workspaceTurn.evidence)
        used.workspaceTurn.revision++
        advanceTimeBy(1100)
        assertEquals(LiveState.ERROR, used.live.state)
        assertEquals(1, used.ended)
    }

    @Test fun finalVoiceInputPreviewsOnTheCardBeforeTheCompletedTurnIsPublished() = runTest {
        val s = start()
        s.emit(LiveEvent.Transcript(true, "First   question", replace = true))
        runCurrent()
        assertEquals("First question", s.cards.last().first.wholeSecondary)
        assertTrue((s.live.page().body as PageBody.Conversation).messages.isEmpty())
        s.emit(LiveEvent.Transcript(false, "First answer"))
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals("First answer", s.cards.last().first.wholeSecondary)
        s.live.stop()
    }

    @Test fun typedLiveQuestionAppearsImmediatelyAndIsRecordedOnce() = runTest {
        val s = start()
        assertFalse(s.live.ask("  "))
        assertTrue(s.live.ask("  When?  "))
        assertEquals("When?", s.choice)
        assertEquals("When?", s.cards.last().first.wholeSecondary)
        assertFalse(s.live.ask("Another?"))
        s.emit(LiveEvent.Transcript(false, "Tomorrow."))
        runCurrent()
        assertEquals("When?", s.cards.last().first.wholeSecondary)
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals("Tomorrow.", s.cards.last().first.wholeSecondary)
        assertEquals(listOf("When?", "Tomorrow."), (s.live.page().body as PageBody.Conversation).messages.map { it.text })
        assertEquals(listOf("When?", "Tomorrow."), s.history.threads().single().messages.map { it.text })
        s.live.stop()
        assertFalse(s.live.ask("After end"))
    }

    @Test fun mutedTypedTurnIgnoresLateSpeechAndCanUseTools() = runTest {
        val s = start()
        s.emit(LiveEvent.SpeechStarted)
        s.emit(LiveEvent.InputItem("old"))
        runCurrent()
        assertFalse(s.live.ask("busy"))
        s.emit(LiveEvent.Interrupted)
        s.emit(LiveEvent.Transcript(true, "old", replace = true, itemId = "old"))
        runCurrent()
        assertTrue(s.live.ask("before mute"))
        assertTrue(s.live.command("live-mute"))
        s.emit(LiveEvent.InputItem("late"))
        s.emit(LiveEvent.Transcript(true, "late"))
        s.emit(LiveEvent.Transcript(false, "stale"))
        runCurrent()
        assertTrue(s.live.ask("where?"))
        s.emit(LiveEvent.Transcript(true, "late again"))
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("read", "sk_transit__stops", "{}"))))
        runCurrent()
        assertEquals(1, s.skills.invocations.size)
        assertFalse(s.live.ask("busy"))
        s.emit(LiveEvent.Transcript(false, "here"))
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals(listOf("where?", "here"), s.history.threads().single().messages.map { it.text })
        assertTrue(s.live.ask("next"))
        s.emit(LiveEvent.ReplyFailed("Failed"))
        runCurrent()
        assertTrue(s.live.ask("retry"))
        s.live.stop()
    }

    @Test fun geminiVoiceStartsAFreshMessageAfterTypedInput() = runTest {
        val s = start()
        assertTrue(s.live.ask("typed"))
        s.emit(LiveEvent.Transcript(true, "spoken"))
        assertFalse(s.live.ask("cannot overwrite speech"))
        s.emit(LiveEvent.Transcript(false, "reply"))
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals(listOf("typed", "spoken", "reply"), (s.live.page().body as PageBody.Conversation).messages.map { it.text })
        assertEquals(listOf("spoken", "reply"), s.history.threads().single().messages.map { it.text })
        s.live.stop()
    }

    @Test fun mutedTypedTurnSurvivesLateInterruptedAndTurnCompleteFromPreviousGeminiTurn() = runTest {
        for (lateEvent in listOf(LiveEvent.Interrupted, LiveEvent.Done)) {
            val s = start()
            s.emit(LiveEvent.Audio(ByteArray(2)))
            s.emit(LiveEvent.Transcript(false, "old reply"))
            runCurrent()
            assertTrue(s.live.command("live-mute"))
            assertTrue(s.live.ask("new typed question"))
            s.emit(lateEvent)
            s.emit(LiveEvent.Calls(listOf(AssistantToolCall("read", "sk_transit__stops", "{}"))))
            runCurrent()
            assertEquals(1, s.skills.invocations.size)
            s.emit(LiveEvent.Transcript(false, "new typed answer"))
            s.emit(LiveEvent.Done)
            runCurrent()
            assertEquals(
                listOf("new typed question", "new typed answer"),
                s.history.threads().single().messages.map { it.text },
            )
            s.live.stop()
        }
    }

    @Test fun delayedTranscriptionIsMatchedByItemId() = runTest {
        val s = start()
        s.emit(LiveEvent.InputItem("first"))
        s.emit(LiveEvent.Transcript(false, "first answer"))
        s.emit(LiveEvent.Done)
        s.emit(LiveEvent.InputItem("next"))
        s.emit(LiveEvent.Transcript(true, "first question", replace = true, itemId = "first"))
        runCurrent()
        assertEquals(listOf("first question", "first answer"), s.history.threads().single().messages.map { it.text })
        val page = s.live.page().body as PageBody.Conversation
        assertEquals("first question", page.messages.first().text)
        s.live.stop()
    }

    @Test fun applicationsEntryPreservesExplicitOpen() {
        val page = assistantEntryPage(14, VoiceMode.TAP)
        assertEquals(15L, page.revision)
        assertEquals("Ask once", page.actions.single().label)
    }

    @Test fun muteBargeInAndDisconnect() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.emit(LiveEvent.Audio(ByteArray(2)))
        runCurrent()
        assertEquals(LiveState.SPEAKING, s.live.state)
        s.emit(LiveEvent.Interrupted)
        runCurrent()
        assertEquals(1, s.flushes)
        s.live.command("live-mute")
        s.live.microphoneFrame(ByteArray(2))
        assertEquals(0, s.sent)
        assertEquals("Unmute", s.cards.last().first.actions.first().label)
        s.live.command("live-unmute")
        s.live.microphoneFrame(ByteArray(2))
        assertEquals(1, s.sent)
        s.live.link(LinkStateBits.CXR_CONTROL_UP)
        s.live.stop()
        assertEquals(1, s.ended)
        assertEquals(LiveState.ERROR, s.live.state)
    }

    @Test fun skillChoicesOnlyAcceptOneFreshAction() = runTest {
        val s = start()
        s.skills.handler = { request ->
            skillResult(request, SkillStatus.NEEDS_INPUT, input = SkillInputRequest("ambiguous", "Which stop?",
                listOf(SkillChoice("North", null, "r_NORTHNORTHNORTHNORTHNO"))))
        }
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("c", "sk_transit__stops", "{}"))))
        runCurrent()
        assertTrue(s.notices.single().transient)
        val chip = s.notices.single().actions.single()
        assertEquals("North", chip.label)
        s.draining = true
        s.emit(LiveEvent.SpeechStarted)
        runCurrent()
        assertEquals(1, s.flushes)
        s.live.choose("live-choice:stale:0")
        assertTrue(s.choice.isEmpty())
        s.live.choose(chip.id)
        s.live.choose(chip.id)
        assertEquals("North", JSONObject(s.choice).getString("selected"))
        s.live.stop()
    }

    @Test fun cancellingSessionCancelsAnInFlightSkillAndCamera() = runTest {
        val s = start()
        s.skills.handler = { null }
        s.live.command("live-see")
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("c", "sk_transit__stops", "{}"))))
        runCurrent()
        assertEquals(1, s.skills.invocations.size)
        s.live.stop("Microphone revoked")
        runCurrent()
        assertEquals(1, s.skills.cancels.size)
        assertNull(s.cue)
        assertEquals(LiveState.ERROR, s.live.state)
    }

    @Test fun unwornGraceIdleAndSocketFailure() = runTest {
        val s = start()
        s.live.link(linked)
        advanceTimeBy(9000)
        s.live.link(worn)
        advanceTimeBy(2000)
        assertEquals(0, s.ended)
        s.live.link(linked)
        advanceTimeBy(10000)
        runCurrent()
        assertEquals(1, s.ended)
        val idle = start()
        advanceTimeBy(300000)
        runCurrent()
        assertEquals(1, idle.ended)
        val failed = start()
        failed.emit(LiveEvent.Failed)
        runCurrent()
        assertEquals(LiveState.ERROR, failed.live.state)
    }

    @Test fun escalationRequiresConfiguredTapWithoutOtherChoices() {
        assertNull(goLiveAction(VoiceMode.LIVE, true, false, "t"))
        assertNull(goLiveAction(VoiceMode.TAP, false, false, "t"))
        assertNull(goLiveAction(VoiceMode.TAP, true, true, "t"))
        assertEquals("Go Live", goLiveAction(VoiceMode.TAP, true, false, "t")?.label)
    }

    @Test fun interruptedAndMutedTurnsRenewToolLimitsAndPreserveWriteProtection() = runTest {
        val s = start()
        fun invoke(id: String, name: String) {
            s.emit(LiveEvent.Calls(listOf(AssistantToolCall(id, "sk_transit__$name", "{}"))))
            runCurrent()
        }
        invoke("a", "save")
        s.emit(LiveEvent.Interrupted)
        advanceTimeBy(61_000)
        invoke("b", "stops")
        assertEquals("completed", s.results.last().second.getString("status"))
        assertTrue(s.live.command("live-mute"))
        advanceTimeBy(61_000)
        assertTrue(s.live.command("live-unmute"))
        invoke("c", "stops")
        assertEquals(3, s.skills.invocations.size)
        invoke("d", "save")
        assertEquals(TOOL_ERROR_ALREADY_USED, s.results.last().second.getString("code"))
        assertEquals(0, s.ended)
        s.live.stop()
    }

    @Test fun geminiCancellationOmitsWriteResultAndTrailingCompletionPreservesInputAndGuard() = runTest {
        val socket = FakeLiveSocket()
        val s = Session(this, GeminiLiveTransport(socket))
        s.live.start(worn)
        runCurrent()
        s.live.microphoneStarted()
        socket.listener.opened()
        fun frame(json: String) {
            socket.listener.received(json)
            runCurrent()
        }
        fun save(id: String) = frame("""{"toolCall":{"functionCalls":[{"id":"$id","name":"sk_transit__save"}]}}""")
        frame("""{"setupComplete":{}}""")
        s.skills.handler = { null }
        frame("""{"toolCall":{"functionCalls":[{"id":"a","name":"sk_transit__save"},{"id":"b","name":"sk_transit__stops"}]}}""")
        frame("""{"toolCallCancellation":{"ids":["a"]}}""")
        s.skills.handler = { skillResult(it) }
        s.skills.gateway.onResult(skillResult(s.skills.invocations.single()))
        runCurrent()
        val results = socket.sent.last().getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(1, results.length())
        assertEquals("b", results.getJSONObject(0).getString("id"))
        assertTrue(s.skills.cancels.isEmpty())
        frame("""{"serverContent":{"interrupted":true}}""")
        frame("""{"serverContent":{"inputTranscription":{"text":"new question"}}}""")
        frame("""{"serverContent":{"turnComplete":true}}""")
        save("retry")
        val duplicate = socket.sent.last().getJSONObject("toolResponse").getJSONArray("functionResponses")
        assertEquals(TOOL_ERROR_ALREADY_USED, duplicate.getJSONObject(0).getJSONObject("response").getString("code"))
        assertEquals(2, s.skills.invocations.size)
        frame("""{"serverContent":{"outputTranscription":{"text":"answer"},"turnComplete":true}}""")
        assertEquals(listOf("new question", "answer"), s.history.threads().single().messages.map { it.text })
        frame("""{"serverContent":{"inputTranscription":{"text":"again"}}}""")
        save("fresh")
        assertEquals(3, s.skills.invocations.size)
        s.live.stop()
    }

    @Test fun interruptedWriteReturnsOnceAndCannotBeReplayed() = runTest {
        val s = start()
        s.skills.handler = { null }
        fun save(id: String) = s.emit(LiveEvent.Calls(listOf(AssistantToolCall(id, "sk_transit__save", "{}"))))
        save("a")
        runCurrent()
        s.emit(LiveEvent.Interrupted)
        runCurrent()
        assertTrue(s.skills.cancels.isEmpty())
        s.skills.gateway.onResult(skillResult(s.skills.invocations.single()))
        runCurrent()
        assertEquals("completed", s.results.single().second.getString("status"))
        save("b")
        runCurrent()
        assertEquals(TOOL_ERROR_ALREADY_USED, s.results.last().second.getString("code"))
        assertEquals(1, s.skills.invocations.size)
        s.live.stop()
    }

    @Test fun cancellationOnlyDropsNamedCallsAndIdleSpeechPreservesReads() = runTest {
        val s = start()
        s.skills.handler = { null }
        fun read(id: String) = AssistantToolCall(id, "sk_transit__stops", "{}")
        s.emit(LiveEvent.Calls(listOf(read("a"), read("b"))))
        runCurrent()
        s.emit(LiveEvent.SpeechStarted)
        runCurrent()
        assertTrue(s.skills.cancels.isEmpty())
        s.emit(LiveEvent.Cancel(setOf("a")))
        runCurrent()
        assertEquals(2, s.skills.invocations.size)
        s.skills.gateway.onResult(skillResult(s.skills.invocations.last()))
        runCurrent()
        assertEquals("b", s.results.single().first.callId)
        s.emit(LiveEvent.Calls(listOf(read("c"))))
        runCurrent()
        s.emit(LiveEvent.Interrupted)
        runCurrent()
        assertEquals(2, s.skills.cancels.size)
        s.live.stop()
    }

    @Test fun blankCameraArgumentsAndMutedKeepAlive() = runTest {
        val s = start()
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("a", TAKE_PHOTO_TOOL_NAME, " "))))
        runCurrent()
        assertEquals(1, s.images)
        assertTrue(s.results.single().second.getBoolean("ok"))
        s.live.command("live-mute")
        advanceTimeBy(91_000)
        assertEquals(1, s.pauses)
        assertEquals(2, s.keepAlives)
        s.live.stop()
    }

    @Test fun textOnlyDoesNotSpeakAndUsesReadingTime() = runTest {
        val s = start()
        s.emit(LiveEvent.Audio(ByteArray(2)))
        runCurrent()
        assertEquals(LiveState.LISTENING, s.live.state)
        val reply = "abc".repeat(900)
        s.emit(LiveEvent.Transcript(false, reply))
        s.emit(LiveEvent.Done)
        runCurrent()
        advanceTimeBy(300)
        assertEquals(reply, s.band?.body)
        assertEquals(45_000L, s.band?.ttlMs)
        assertEquals(1, s.notices.size)
        s.live.stop()
    }

    @Test fun drainingLossAndBargeInUsePlaybackProgress() = runTest {
        val s = start()
        s.route = LiveRoute.GLASSES_HALF_DUPLEX
        s.emit(LiveEvent.Audio(ByteArray(2)))
        s.emit(LiveEvent.Transcript(false, "short answer"))
        s.emit(LiveEvent.Done)
        runCurrent()
        advanceTimeBy(300)
        assertEquals("short answer", s.band?.body)
        s.live.noticeClosed(NexusNoticeCloseReason.TIMEOUT)
        s.band = null
        s.onLost!!.invoke()
        settle()
        assertEquals("short answer", s.band?.body)
        s.playedMs = 99
        s.emit(LiveEvent.Truncate("item"))
        s.emit(LiveEvent.Interrupted)
        runCurrent()
        assertEquals(99L, s.truncated)
        s.live.stop()
    }

    private fun TestScope.settle() {
        advanceTimeBy(300)
        runCurrent()
    }

    @Test fun bandGoesFromTheWearersWordsToTheReplyWithoutEnteringAgain() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.emit(LiveEvent.Transcript(true, "what time"))
        runCurrent()
        assertTrue(s.band!!.transient)
        assertEquals("You · MIC", s.band?.title)
        assertEquals("what time", s.band?.body)
        assertTrue(s.band!!.interactive)
        // Twenty fragments in 200 ms are one patch.
        repeat(20) {
            s.emit(LiveEvent.Transcript(true, " is it"))
            advanceTimeBy(10)
        }
        settle()
        assertEquals(1, s.noticeUpdates.size)
        assertTrue(s.band!!.body!!.endsWith("is it"))
        s.emit(LiveEvent.Audio(ByteArray(2)))
        s.emit(LiveEvent.Transcript(false, "It is "))
        settle()
        assertEquals(LiveState.SPEAKING, s.live.state)
        assertEquals("Assistant · MIC", s.band?.title)
        assertEquals("It is", s.band?.body)
        assertTrue(s.band!!.footer!!.length <= 40 && s.band!!.footer!!.endsWith("is it”"))
        s.emit(LiveEvent.Transcript(false, "noon."))
        s.emit(LiveEvent.Done)
        settle()
        assertEquals("It is noon.", s.band?.body)
        assertEquals(8_000L, s.band?.ttlMs)
        assertEquals("one entrance for the turn", 1, s.notices.size)
        assertEquals(0, s.hides)
        assertFalse(s.cards.any { it.second })
        s.emit(LiveEvent.Transcript(true, "thanks"))
        settle()
        assertEquals("a new turn restarts the band's lifetime", 2, s.notices.size)
        assertEquals("thanks", s.band?.body)
        assertTrue(s.band?.footer.isNullOrEmpty())
        s.live.stop()
        assertNull(s.band)
    }

    @Test fun muteBargeInTapAndCloseClearTheBandUntilTheNextTurn() = runTest {
        val s = start()
        s.emit(LiveEvent.Transcript(false, "a long"))
        s.emit(LiveEvent.Interrupted)
        settle()
        assertNull(s.band)
        s.emit(LiveEvent.Transcript(true, "hello"))
        settle()
        assertTrue(s.live.command("live-mute"))
        settle()
        assertNull(s.band)
        s.emit(LiveEvent.Transcript(false, "too late"))
        settle()
        assertNull(s.band)
        assertTrue(s.live.command("live-unmute"))
        s.emit(LiveEvent.Transcript(true, "again"))
        settle()
        s.live.noticeTapped()
        s.emit(LiveEvent.Transcript(false, "reply"))
        s.emit(LiveEvent.Done)
        settle()
        assertNull("a tapped band stays away for the turn", s.band)
        s.emit(LiveEvent.Transcript(true, "next"))
        settle()
        assertEquals("next", s.band?.body)
        // Another plugin takes the slot: only the finished reply asks for it back.
        s.live.noticeClosed(NexusNoticeCloseReason.REPLACED)
        s.band = null
        s.emit(LiveEvent.Transcript(false, "part"))
        settle()
        assertNull(s.band)
        s.emit(LiveEvent.Done)
        settle()
        assertEquals("part", s.band?.body)
        s.live.stop()
    }

    @Test fun aPendingChoiceKeepsTheBandThroughSpeechRepliesAndErrors() = runTest {
        val s = start()
        s.skills.handler = { request ->
            skillResult(request, SkillStatus.NEEDS_INPUT, input = SkillInputRequest("ambiguous", "Which stop?",
                listOf(SkillChoice("North", null, "r_NORTHNORTHNORTHNORTHNO"))))
        }
        s.emit(LiveEvent.Transcript(true, "next bus"))
        s.emit(LiveEvent.Transcript(true, " please"))
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("c", "sk_transit__stops", "{}"))))
        runCurrent()
        val choice = s.band!!
        assertEquals("North", choice.actions.single().label)
        assertEquals("MIC", choice.footer)
        s.emit(LiveEvent.Transcript(false, "Which one?"))
        s.emit(LiveEvent.Done)
        s.emit(LiveEvent.ReplyFailed("failed"))
        s.emit(LiveEvent.Interrupted)
        s.emit(LiveEvent.Transcript(true, "the north one"))
        settle()
        assertEquals(choice, s.band)
        s.live.choose(choice.actions.single().id)
        settle()
        assertEquals("North", s.band?.body)
        assertTrue(s.band!!.actions.isEmpty())
        s.live.stop()
    }

    @Test fun aSpokenReplyHoldsTheBandToItsLastWord() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.emit(LiveEvent.Audio(ByteArray(2)))
        s.emit(LiveEvent.Transcript(false, "short"))
        s.draining = true
        s.emit(LiveEvent.Done)
        advanceTimeBy(12_100)
        runCurrent()
        assertEquals(LiveNoticeBand.SPOKEN_GRACE_MS, s.noticeUpdates.last().ttlMs)
        s.draining = false
        s.live.routeChanged()
        advanceTimeBy(3_000)
        val settled = s.noticeUpdates.size
        advanceTimeBy(10_000)
        assertEquals(settled, s.noticeUpdates.size)
        s.live.stop()
    }

    @Test fun anErrorSurvivesTheEndOfItsTurnAndAPhotoShowsInTheTitle() = runTest {
        val s = start()
        s.emit(LiveEvent.Transcript(true, "look"))
        settle()
        s.shot = { delay(5_000); byteArrayOf(1) }
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("p", TAKE_PHOTO_TOOL_NAME, "{}"))))
        settle()
        assertEquals("You · MIC · CAM", s.band?.title)
        s.emit(LiveEvent.Transcript(false, "Let me look."))
        settle()
        assertEquals("Assistant · MIC · CAM", s.band?.title)
        advanceTimeBy(5_000)
        settle()
        assertEquals("Assistant · MIC", s.band?.title)
        assertEquals("“look”", s.band?.footer)
        assertEquals(1, s.images)
        assertTrue(s.results.single().second.getBoolean("ok"))
        assertFalse("the island does not flare", s.cards.any { it.second })
        assertTrue(s.live.command("live-see"))
        settle()
        assertEquals("Assistant · MIC · CAM", s.band?.title)
        s.live.command("live-blind")
        settle()
        assertEquals("Assistant · MIC", s.band?.title)
        assertEquals("“look”", s.band?.footer)
        assertEquals("a cancelled photo is never sent", 1, s.images)
        s.emit(LiveEvent.ReplyFailed("Please try again."))
        s.emit(LiveEvent.Interrupted)
        settle()
        assertEquals("Please try again.", s.band?.body)
        s.live.stop()
    }

    @Test fun aFailedPhotoSaysSoAndLiveGoesOn() = runTest {
        val s = start()
        s.shot = { null }
        s.live.command("live-see")
        runCurrent()
        assertNull(s.cue)
        assertEquals("Photo unavailable", s.cards.last().first.headline)
        assertTrue(s.cards.last().second)
        advanceTimeBy(4_000)
        s.shot = { delay(9_000); byteArrayOf(1) }
        s.live.command("live-see")
        advanceTimeBy(7_900)
        assertEquals("CAM", s.cue?.title)
        advanceTimeBy(200)
        assertNull(s.cue)
        assertEquals("Photo unavailable", s.cards.last().first.headline)
        s.live.command("live-see")
        s.live.hubError("PIN_RATE_LIMITED")
        assertNull(s.cue)
        assertEquals("Photo unavailable", s.cards.last().first.headline)
        assertEquals(0, s.images)
        assertEquals(LiveState.LISTENING, s.live.state)
        s.live.stop()
    }

    @Test fun removingTheGlassesCancelsThePhotoAtOnce() = runTest {
        val s = start()
        s.shot = { delay(5_000); byteArrayOf(1) }
        s.live.command("live-see")
        runCurrent()
        assertTrue(s.live.status.capturingPhoto)
        s.live.link(linked)
        assertNull(s.cue)
        assertFalse(s.live.status.capturingPhoto)
        assertFalse(s.live.command("live-see"))
        assertNull(s.cue)
        s.live.link(worn)
        advanceTimeBy(6_000)
        assertEquals(1, s.captures)
        assertEquals(0, s.images)
        s.live.stop()
    }

    @Test fun tenVisionTicksOnlyUpdateTheRootCard() = runTest {
        val s = start()
        s.capable = true
        assertTrue(s.live.command("live-vision"))
        val before = s.publishes
        val body = s.live.page().body as PageBody.Conversation
        assertTrue(body.caption!!.contains("Vision on"))
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(before, s.publishes)
        assertEquals(body, s.live.page().body)
        assertTrue(s.cards.last().first.secondary!!.contains("CAM 0:50"))
        s.live.command("live-vision-off")
        assertTrue(s.publishes > before)
        s.live.stop()
    }

    @Test fun visionCountsDownAndDropsLateFramesWithoutTakingPhotos() = runTest {
        val s = start()
        assertEquals("Photo", s.live.status.cameraLabel)
        assertFalse(s.live.command("live-vision"))
        s.capable = true
        assertEquals("Vision", s.live.status.cameraLabel)
        assertTrue(s.live.command("live-vision"))
        assertEquals("Vision off", s.live.status.cameraLabel)
        s.incoming!!(byteArrayOf(1))
        s.live.command("live-see")
        advanceTimeBy(6000)
        runCurrent()
        assertTrue(liveDetail(s.live.status).contains("CAM 0:54"))
        assertTrue(s.cards.last().first.secondary!!.contains("CAM 0:54"))
        advanceTimeBy(54000)
        runCurrent()
        assertEquals(1, s.streamStops)
        assertNull(s.cue)
        s.incoming!!(byteArrayOf(1))
        assertEquals(1, s.images)
        assertEquals(0, s.captures)
        s.live.stop()
    }

    @Test fun streamStopsOnManualStopSettingsUnwornErrorAndLiveEnd() = runTest {
        val s = start()
        s.capable = true
        for (command in listOf("live-vision-off", "live-blind")) {
            assertTrue(s.live.command("live-vision"))
            assertTrue(s.live.command(command))
            assertNull(s.cue)
        }
        assertTrue(s.live.command("live-vision"))
        s.live.link(linked)
        assertNull(s.cue)
        s.live.link(worn)
        assertTrue(s.live.command("live-vision"))
        s.terminal!!(NexusVisionStopReason.CAPTURE_FAILED)
        assertNull(s.cue)
        advanceTimeBy(10000)
        assertEquals(0, s.captures)
        assertTrue(s.live.command("live-vision"))
        s.live.stop()
        assertNull(s.cue)
        assertEquals(4, s.streamStops)
    }

    @Test fun streamToolsRequireCapabilityAndRejectConcurrentPhoto() = runTest {
        var allowed = true
        val vision = LiveVisionController({ allowed }, { true }, { error("unexpected capture") }, {}, {},
            supported = { true }, open = { _, _ -> LiveStream {} })
        assertEquals(listOf(TAKE_PHOTO_TOOL_NAME, "start_vision", "stop_vision"), liveCameraTools(vision).map { it.name })
        assertTrue(vision.startStream())
        assertFalse(vision.photo())
        allowed = false
        vision.tick()
        assertFalse(vision.capturing)
    }

    @Test fun liveOffersOnlyTheSinglePhotoTool() {
        val vision = LiveVisionController({ true }, { true }, { null }, {}, {})
        assertEquals(listOf(TAKE_PHOTO_TOOL_NAME), liveCameraTools(vision).map { it.name })
        assertFalse(liveInstructions("prompt", emptyList()).contains("vision", ignoreCase = true))
    }

    @Test fun partialRealtimeTranscriptionIsNeverRecordedAsTheQuestion() = runTest {
        val s = start()
        s.emit(LiveEvent.InputItem("a"))
        s.emit(LiveEvent.Transcript(true, "what is", itemId = "a"))
        s.emit(LiveEvent.Transcript(true, " the", itemId = "a"))
        settle()
        assertEquals("what is the", s.band?.body)
        s.emit(LiveEvent.Transcript(false, "Noon."))
        s.emit(LiveEvent.Done)
        s.emit(LiveEvent.Transcript(true, " time", itemId = "a"))
        settle()
        assertTrue(s.history.threads().isEmpty())
        s.emit(LiveEvent.Transcript(true, "What is the time?", replace = true, itemId = "a"))
        settle()
        assertEquals(listOf("What is the time?", "Noon."), s.history.threads().single().messages.map { it.text })
        assertEquals("“What is the time?”", s.band?.footer)
        // A new item starts from nothing, even when the one before never got a reply.
        s.emit(LiveEvent.InputItem("b"))
        s.emit(LiveEvent.Transcript(true, "one", itemId = "b"))
        s.emit(LiveEvent.InputItem("c"))
        s.emit(LiveEvent.Transcript(true, "two", itemId = "c"))
        settle()
        assertEquals("two", s.band?.body)
        s.live.stop()
    }

    @Test fun longSpeechKeepsItsTail() {
        assertEquals("short", liveTail(" short ", 40))
        val tail = liveTail("alpha bravo charlie delta", 15)
        assertEquals("… delta", liveTail("alpha bravo charlie delta", 12))
        assertTrue(tail.length <= 15 && tail.startsWith("… "))
        assertEquals(12, liveTail("ก".repeat(50), 12).length)
    }

    @Test fun phoneCardSaysWhereRepliesGo() {
        fun detail(state: LiveState, route: LiveRoute) = liveDetail(LiveStatus(state, route, false, true))
        assertEquals("Setting up the conversation", detail(LiveState.CONNECTING, LiveRoute.NO_PRIVATE_OUTPUT))
        assertEquals("Replies on earbuds", detail(LiveState.LISTENING, LiveRoute.EARBUDS_FULL_DUPLEX))
        assertEquals("Replies in text", detail(LiveState.LISTENING, LiveRoute.NO_PRIVATE_OUTPUT))
        assertEquals("Microphone paused", detail(LiveState.MUTED, LiveRoute.GLASSES_HALF_DUPLEX))
        assertEquals("Gemini Live, ready", liveLaunchDetail("Gemini Live", true))
        assertEquals("Gemini Live, connect your glasses to start", liveLaunchDetail("Gemini Live", false))
    }

    @Test fun connectingOpenAcknowledgesAndDisabledActivityStopsImmediately() = runTest {
        val s = Session(this)
        s.live.start(worn)
        assertTrue(s.live.awaitingMicrophone)
        val count = s.cards.size
        s.live.reopened()
        assertEquals(count + 1, s.cards.size)
        s.live.hubError("ACTIVITY_DISABLED")
        assertEquals(1, s.ended)
        assertEquals(2, s.closes)
    }

    @Test fun focusLossWhileSpeakingMutesWithoutEndingTheInputStream() = runTest {
        val s = start()
        s.route = LiveRoute.EARBUDS_FULL_DUPLEX
        s.emit(LiveEvent.Audio(ByteArray(2)))
        runCurrent()
        s.focusLost = true
        s.live.routeChanged()
        assertEquals(LiveState.MUTED, s.live.state)
        assertEquals(1, s.interrupts)
        assertEquals(0, s.pauses)
        assertEquals(1, s.flushes)
        s.live.microphoneFrame(ByteArray(2))
        assertEquals(0, s.sent)
        s.live.stop()
    }

    @Test fun muteWhileDiscardingAudioStillEndsListeningInput() = runTest {
        val s = start()
        s.emit(LiveEvent.Audio(ByteArray(2)))
        runCurrent()
        assertTrue(s.live.command("live-mute"))
        assertEquals(1, s.pauses)
        assertEquals(1, s.interrupts)
        s.live.stop()
    }

    @Test fun completedTurnClearsActionGuardWhenNextToolCallPrecedesTranscript() = runTest {
        val s = start()
        fun save(id: String) {
            s.emit(LiveEvent.Calls(listOf(AssistantToolCall(id, "sk_transit__save", "{}"))))
            runCurrent()
        }
        save("a")
        assertEquals("completed", s.results.last().second.getString("status"))
        s.emit(LiveEvent.Done)
        runCurrent()
        save("b")
        assertEquals("completed", s.results.last().second.getString("status"))
        assertEquals(2, s.skills.invocations.size)
        s.live.stop()
    }

    @Test fun staysActiveWhenWearDetectionNeverReportsWornAndStopsAfterObservedRemoval() = runTest {
        val s = Session(this)
        s.live.start(linked)
        runCurrent()
        s.live.microphoneStarted()
        s.emit(LiveEvent.Ready)
        runCurrent()
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(0, s.ended)
        s.live.microphoneFrame(ByteArray(4))
        assertEquals(1, s.sent)
        assertTrue(s.live.command("live-see"))
        s.live.link(worn)
        s.live.link(linked)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, s.ended)
    }

    @Test fun persistsReplyWithoutInputTranscriptionAndPreservesUserAcrossActiveToolDone() = runTest {
        val s = start()
        s.skills.handler = { null }
        s.emit(LiveEvent.Transcript(true, "take a note"))
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("c1", "sk_transit__stops", "{}"))))
        runCurrent()
        s.emit(LiveEvent.Done)
        runCurrent()
        s.skills.gateway.onResult(skillResult(s.skills.invocations.single()))
        runCurrent()
        s.emit(LiveEvent.Transcript(false, "Saved your note."))
        s.emit(LiveEvent.Done)
        runCurrent()
        s.emit(LiveEvent.Transcript(false, "Direct reply without user transcript."))
        s.emit(LiveEvent.Done)
        runCurrent()
        val messages = s.history.threads().single().messages
        assertEquals(
            listOf("take a note", "Saved your note.", "(Live voice)", "Direct reply without user transcript."),
            messages.map { it.text },
        )
        s.emit(LiveEvent.Fatal("OpenAI quota or spend limit reached. Check your API billing."))
        runCurrent()
        assertEquals(1, s.ended)
        assertEquals("OpenAI quota or spend limit reached. Check your API billing.", s.lastError)
    }

    @Test fun textOnlyGoodbyeKeepsGracePeriodEvenWhenRejectedAudioFramesArrive() = runTest {
        val s = start()
        s.route = LiveRoute.NO_PRIVATE_OUTPUT
        s.emit(LiveEvent.Calls(listOf(AssistantToolCall("e1", END_LIVE, "{}"))))
        runCurrent()
        s.emit(LiveEvent.Audio(ByteArray(4)))
        s.emit(LiveEvent.Transcript(false, "Goodbye!"))
        s.emit(LiveEvent.Done)
        runCurrent()
        assertEquals(0, s.ended)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(0, s.ended)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, s.ended)
    }
}
