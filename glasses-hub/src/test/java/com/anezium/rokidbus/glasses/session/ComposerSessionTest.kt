package com.anezium.rokidbus.glasses.session

import com.anezium.rokidbus.glasses.session.SessionEffect.RequestPage
import com.anezium.rokidbus.glasses.session.SessionEffect.SendAction
import com.anezium.rokidbus.glasses.session.SessionEffect.SendCompose
import com.anezium.rokidbus.shared.ComposeDictateFinal
import com.anezium.rokidbus.shared.ComposeDictatePartial
import com.anezium.rokidbus.shared.ComposeDictationReason
import com.anezium.rokidbus.shared.ComposeTypeDone
import com.anezium.rokidbus.shared.ComposeTypeText
import com.anezium.rokidbus.shared.ConversationComposer
import com.anezium.rokidbus.shared.ConversationMessage
import com.anezium.rokidbus.shared.ConversationMessageStatus
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageActionType
import com.anezium.rokidbus.shared.PageActionTypeContract
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageDestination
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageSurfaceRequest
import com.anezium.rokidbus.shared.PageTemplateContract
import com.anezium.rokidbus.shared.QuickActionPolicyContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan 028a §5.3-5.4, §6 and §7 on the glasses: the history, the root card and the composer. */
class ComposerSessionTest {
    private var negotiated = true
    private var wallNow = 50_000_000L
    private val items = TypedPageItems(
        isLocalPage = PageTemplateContract::isLocalPageId,
        providerPageAllowed = { true },
        extended = { negotiated },
    )
    private val reducer = SessionReducer(
        items,
        isLocalPage = PageTemplateContract::isLocalPageId,
        launcherActive = { negotiated },
        wallClock = { wallNow },
    )
    private val screens = SessionScreens(items, { if (it == "relay") "Relay" else null }, { "14:02" }, { it }, { wallNow })
    private var model = SessionModel()
    private var effects: List<SessionEffect> = emptyList()

    // ---- the composer ------------------------------------------------------------------------

    @Test
    fun `a tap focuses Dictate first and Step walks the buttons without wrapping`() {
        openThread("t1", at = 1_000)
        focus(at = 3_000)
        assertEquals(ComposerFocus(ComposerRules.DICTATE, 0), top().composerFocus)
        assertTrue(effects.none { it is SendCompose || it is SendAction })

        send(SessionEvent.Step(-1, 3_100))
        assertEquals(0, top().composerFocus?.index)
        send(SessionEvent.Step(1, 3_200))
        assertEquals(ComposerFocus(ComposerRules.TYPE, 1), top().composerFocus)
        send(SessionEvent.Step(1, 3_300))
        assertEquals(1, top().composerFocus?.index)

        send(SessionEvent.Back(3_400))
        assertNull(top().composerFocus)
        assertTrue(model.state is SessionState.InPage)
    }

    @Test
    fun `focusing and starting a capture need a press begun after the screen was drawn`() {
        openThread("t1", at = 1_000)
        shown(3_000)
        press(2_990)
        assertNull(top().composerFocus)
        press(3_010)
        assertEquals(ComposerRules.DICTATE, top().composerFocus?.key)

        shown(3_100)
        press(3_090)
        assertNull(model.capture)
        assertTrue(effects.none { it is SendCompose })
        press(3_110)
        val start = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.DictateStart
        assertEquals(model.capture?.captureId, start.captureId)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a tap finishes a dictation into a draft and sends nothing`() {
        openThread("t1", at = 1_000)
        startCapture(CaptureKind.DICTATE, at = 3_000)
        val id = model.capture!!.captureId
        compose(ComposeInbound.Partial(ComposeDictatePartial(id, "see you")))
        assertEquals("see you", model.capture?.liveText)

        send(SessionEvent.Enter(4_000, pressStartMs = 3_990))
        val stop = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.DictateStop
        assertFalse(stop.stop.cancel)
        assertTrue(model.capture!!.finishing)
        assertNull(model.draft)

        compose(ComposeInbound.Final(ComposeDictateFinal(id, ComposeDictationReason.COMPLETED, "see you soon")))
        assertNull(model.capture)
        assertEquals(Draft("relay", "t1", destination("t1"), "Ana", "see you soon"), model.draft)
        assertNull(top().composerFocus)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `Send exists only for this thread's ready draft and needs a fresh press on its own focus`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)

        shown(5_000)
        press(5_010)
        assertEquals(ComposerFocus(ComposerRules.SEND, 0), top().composerFocus)
        assertTrue(effects.none { it is SendAction })

        // The press that began before the Send focus was drawn sends nothing.
        shown(5_100)
        press(5_090)
        assertTrue(effects.none { it is SendAction })
        assertNull(model.pendingSend)

        press(5_200)
        val action = effects.filterIsInstance<SendAction>().single().action
        assertEquals("send", action.actionId)
        assertEquals(PageSurfaceContract.MODE_COMPOSE, action.mode)
        assertEquals("see you", action.text)
        assertEquals(action.invocationId, model.pendingSend?.invocationId)
        assertNull(top().composerFocus)

        // While it is in flight, nothing else sends.
        shown(5_300)
        press(5_310)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a handed-off reply clears the draft and resolves the thread's history and root card`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)

        send(SessionEvent.PageResult(JSONObject().put("invocationId", action.invocationId).put("status", "done"), 5_500))
        assertNull(model.draft)
        assertNull(model.pendingSend)
        assertEquals(
            listOf(Handoff("relay", "t1", "see you", SentFrom(model.generation, 1, "relay:thread", null, ShownMessages(setOf("m1", "m2", "m3"))))),
            model.handoffs,
        )
        assertEquals(HistoryState.HANDED_OFF, model.history.entries.single().state)
        assertNull(top().outcome)
        val bubble = conversationBlock().bubbles.single { it.key == SessionScreens.HANDOFF_BUBBLE }
        assertEquals(SessionScreens.HANDED_TO_APP, bubble.meta)

        send(SessionEvent.Back(5_600))
        assertTrue(root().stops.none { it.kind == RootStopKind.NOTICE_PREVIEW })
        assertEquals(0, root().stops.single { it.kind == RootStopKind.NOTIFICATIONS }.count)
        assertTrue(model.history.visible(wallNow).isEmpty())
    }

    @Test
    fun `dismissing Relay history does not lock repeated dictation on its open reply screen`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        dictate("bringing coffee", at = 6_000)
        val second = sendDraft(at = 8_000)
        assertEquals("bringing coffee", second.text)
        result(second, "done", now = 8_500)
        assertNull(model.draft)
        assertNull(model.pendingSend)
        assertEquals(listOf("see you", "bringing coffee"), model.handoffs.map { it.text })
        assertTrue(model.history.visible(wallNow).isEmpty())
        assertTrue(model.state is SessionState.InPage)
    }

    @Test
    fun `Relay resolved entries leave Notifications while other plugins retain their removed history`() {
        val relay = conversationNotice("t1", "Ana", "hello")
        val other = conversationNotice("t2", "Bo", "hi", owner = "other")
        val history = NotificationHistory().add(relay).add(other)
        val resolved = history.markHandedOff("relay", "t1").withdraw("other", "t2")
        assertEquals(listOf("other"), resolved.visible(wallNow).map { it.notice.ownerPluginId })
        assertEquals(HistoryState.WITHDRAWN, resolved.visible(wallNow).single().state)
        assertEquals(listOf("other"), resolved.withdraw("relay", "t1").visible(wallNow).map { it.notice.ownerPluginId })
        val fresh = resolved.add(relay.copy(body = "new message"))
        assertEquals(listOf("relay", "other"), fresh.visible(wallNow).map { it.notice.ownerPluginId })
    }

    @Test
    fun `the reply just sent stays on screen through every revision until its page shows it`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)
        assertEquals(listOf(SessionScreens.PENDING), sentBubbles("see you"))

        // A revision the provider computed before it recorded the reply: still sending.
        respond(requestOf(), conversation("t1"), revision = 2, now = 5_300)
        assertEquals(listOf(SessionScreens.PENDING), sentBubbles("see you"))

        send(SessionEvent.PageResult(JSONObject().put("invocationId", action.invocationId).put("status", "done"), 5_500))
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        // Another such revision lands after the result: the reply does not blink out.
        respond(requestOf(), conversation("t1"), revision = 3, now = 5_700)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertEquals(3L, (top().status as FrameStatus.Shown).revision)

        // The revision carrying it takes over: one bubble, the provider's.
        respond(requestOf(), withReply("t1", "h-1", "see you"), revision = 4, now = 5_900)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertTrue(conversationBlock().bubbles.none { it.key == SessionScreens.HANDOFF_BUBBLE })
        assertTrue(model.handoffs.isEmpty())

        // Once taken over it never comes back, even when the page no longer shows the reply.
        respond(requestOf(), conversation("t1"), revision = 5, now = 6_100)
        assertTrue(sentBubbles("see you").isEmpty())
    }

    @Test
    fun `a revision carrying the reply before its result shows it once`() {
        openThread("t1", at = 1_000)
        dictate("j'arrive", at = 3_000)
        val action = sendDraft(at = 5_000)
        // The same words were already ours on the page: only a new message of ours is the reply.
        assertEquals(listOf(null, SessionScreens.PENDING), sentBubbles("j'arrive"))

        respond(requestOf(), withReply("t1", "h-1", " j'arrive "), revision = 2, now = 5_300)
        assertEquals(listOf(null, SessionScreens.HANDED_TO_APP), sentBubbles("j'arrive"))

        send(SessionEvent.PageResult(JSONObject().put("invocationId", action.invocationId).put("status", "done"), 5_500))
        assertTrue(model.handoffs.isEmpty())
        assertEquals(listOf(null, SessionScreens.HANDED_TO_APP), sentBubbles("j'arrive"))
    }

    @Test
    fun `an unrelated message before or after the result never takes the reply's place`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)

        // Before the result: someone else's new message is not the reply.
        respond(requestOf(), thread("t1", extra = listOf(received("m4", "where are you?"))), revision = 2, now = 5_300)
        assertEquals(listOf(SessionScreens.PENDING), sentBubbles("see you"))

        result(action, "done", now = 5_500)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertEquals(1, model.handoffs.size)

        // After it, neither.
        val later = listOf(received("m4", "where are you?"), received("m5", "hello?"))
        respond(requestOf(), thread("t1", extra = later), revision = 3, now = 5_700)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertEquals(SessionScreens.HANDOFF_BUBBLE, conversationBlock().bubbles.last().key)

        // Its own copy takes over, once, wherever the provider put it.
        respond(requestOf(), thread("t1", extra = later.take(1) + ours("h-1", "see you") + later.drop(1)), revision = 4, now = 5_900)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertTrue(conversationBlock().bubbles.none { it.key == SessionScreens.HANDOFF_BUBBLE })
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `an older message of ours entering the page is not the reply`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        // A larger window shows an older "see you" of ours, before everything the page showed.
        val older = listOf(ours("m0", "see you", status = null), received("m0b", "running late"))
        respond(requestOf(), thread("t1", older = older), revision = 2, now = 5_700)
        assertEquals(listOf(null, SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertEquals(1, model.handoffs.size)

        respond(requestOf(), thread("t1", older = older, extra = listOf(ours("h-1", "see you"))), revision = 3, now = 5_900)
        assertEquals(listOf(null, SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `replies sent one after another before any copy each stay until their own copy arrives`() {
        openThread("t1", at = 1_000)
        dictate("ok", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        dictate("ok", at = 6_000)
        val second = sendDraft(at = 8_000)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP, SessionScreens.PENDING), sentBubbles("ok"))

        result(second, "done", now = 8_500)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP, SessionScreens.HANDED_TO_APP), sentBubbles("ok"))
        assertEquals(2, model.handoffs.size)

        // The first reply's copy stands for the first only.
        respond(requestOf(), thread("t1", extra = listOf(ours("h-1", "ok"))), revision = 2, now = 8_700)
        assertEquals(listOf("m:h-1", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        respond(requestOf(), thread("t1", extra = listOf(ours("h-1", "ok"), ours("h-2", "ok"))), revision = 3, now = 8_900)
        assertEquals(listOf("m:h-1", "m:h-2"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `an earlier reply's copy taking another id is never the next identical reply's, in flight or handed off`() {
        openThread("t1", at = 1_000)
        dictate("ok", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        respond(requestOf(), thread("t1", extra = listOf(ours("h-1", "ok"))), revision = 2, now = 5_700)
        assertEquals(listOf("m:h-1"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())

        dictate("ok", at = 6_000)
        val second = sendDraft(at = 8_000)
        assertEquals(listOf("m:h-1", SessionScreens.DRAFT_BUBBLE), sentKeys("ok"))

        // Computed before Relay recorded the second reply: the app's own copy of the first one
        // replaces Relay's record of it, in its place, under another id.
        val firstCopied = listOf(ours("m-first-ok", "ok", status = null))
        respond(requestOf(), thread("t1", extra = firstCopied), revision = 3, now = 8_200)
        assertEquals(listOf("m:m-first-ok", SessionScreens.DRAFT_BUBBLE), sentKeys("ok"))
        assertEquals(listOf(null, SessionScreens.PENDING), sentBubbles("ok"))

        result(second, "done", now = 8_500)
        assertEquals(listOf("m:m-first-ok", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        respond(requestOf(), thread("t1", extra = firstCopied), revision = 4, now = 8_700)
        assertEquals(listOf("m:m-first-ok", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        // The second reply's own copy takes over once, and keeps doing so under the app's id.
        respond(requestOf(), thread("t1", extra = firstCopied + ours("h-2", "ok")), revision = 5, now = 8_900)
        assertEquals(listOf("m:m-first-ok", "m:h-2"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())

        respond(requestOf(), thread("t1", extra = firstCopied + ours("m-second-ok", "ok", status = null)), revision = 6, now = 9_100)
        assertEquals(listOf("m:m-first-ok", "m:m-second-ok"), sentKeys("ok"))
    }

    @Test
    fun `a claimed copy taking another id is never the next identical reply's`() {
        openThread("t1", at = 1_000)
        dictate("ok", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        dictate("ok", at = 6_000)
        result(sendDraft(at = 8_000), "done", now = 8_500)
        assertEquals(listOf(SessionScreens.HANDOFF_BUBBLE, "${SessionScreens.HANDOFF_BUBBLE} 1"), sentKeys("ok"))

        respond(requestOf(), thread("t1", extra = listOf(ours("h-1", "ok"))), revision = 2, now = 8_700)
        assertEquals(listOf("m:h-1", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))

        val firstCopied = listOf(ours("m-first-ok", "ok", status = null))
        respond(requestOf(), thread("t1", extra = firstCopied), revision = 3, now = 8_900)
        assertEquals(listOf("m:m-first-ok", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        respond(requestOf(), thread("t1", extra = firstCopied + ours("h-2", "ok")), revision = 4, now = 9_100)
        assertEquals(listOf("m:m-first-ok", "m:h-2"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `an earlier reply in other words filling in its copy never lends one to the next identical reply`() {
        openThread("t1", at = 1_000)
        dictate("first", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        dictate("ok", at = 6_000)
        result(sendDraft(at = 8_000), "done", now = 8_500)

        // The second reply's copy is shown before the first one's.
        respond(requestOf(), thread("t1", extra = listOf(ours("h-2", "ok"))), revision = 2, now = 8_700)
        assertEquals(listOf(SessionScreens.HANDOFF_BUBBLE), sentKeys("first"))
        assertEquals(listOf("m:h-2"), sentKeys("ok"))

        dictate("ok", at = 9_000)
        val third = sendDraft(at = 11_000)
        assertEquals(listOf("m:h-2", SessionScreens.DRAFT_BUBBLE), sentKeys("ok"))

        // The first reply's copy fills in, in its place before the second's; the third has none yet.
        val both = listOf(ours("h-1", "first"), ours("h-2", "ok"))
        respond(requestOf(), thread("t1", extra = both), revision = 3, now = 11_200)
        assertEquals(listOf("m:h-1"), sentKeys("first"))
        assertEquals(listOf("m:h-2", SessionScreens.DRAFT_BUBBLE), sentKeys("ok"))
        assertEquals(listOf(SessionScreens.HANDED_TO_APP, SessionScreens.PENDING), sentBubbles("ok"))

        result(third, "done", now = 11_500)
        assertEquals(listOf("m:h-2", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)
        for (revision in 4L..6L) {
            respond(requestOf(), thread("t1", extra = both), revision = revision, now = 11_500 + revision * 100)
            assertEquals(listOf("m:h-2", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        }

        respond(requestOf(), thread("t1", extra = both + ours("h-3", "ok")), revision = 7, now = 12_400)
        assertEquals(listOf("m:h-2", "m:h-3"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `a third reply handed off before the first copy keeps its bubble until a copy for it arrives`() {
        openThread("t1", at = 1_000)
        dictate("first", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        dictate("ok", at = 6_000)
        result(sendDraft(at = 8_000), "done", now = 8_500)
        dictate("ok", at = 9_000)
        result(sendDraft(at = 11_000), "done", now = 11_500)
        assertEquals(3, model.handoffs.size)
        assertEquals(listOf("${SessionScreens.HANDOFF_BUBBLE} 1", "${SessionScreens.HANDOFF_BUBBLE} 2"), sentKeys("ok"))

        respond(requestOf(), thread("t1", extra = listOf(ours("h-2", "ok"))), revision = 2, now = 11_700)
        assertEquals(listOf(SessionScreens.HANDOFF_BUBBLE), sentKeys("first"))
        assertEquals(listOf("m:h-2", "${SessionScreens.HANDOFF_BUBBLE} 1"), sentKeys("ok"))

        val both = listOf(ours("h-1", "first"), ours("h-2", "ok"))
        for (revision in 3L..4L) {
            respond(requestOf(), thread("t1", extra = both), revision = revision, now = 11_700 + revision * 100)
            assertEquals(listOf("m:h-1"), sentKeys("first"))
            assertEquals(listOf("m:h-2", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
            assertEquals(1, model.handoffs.size)
        }

        respond(requestOf(), thread("t1", extra = both + ours("h-3", "ok")), revision = 5, now = 12_300)
        assertEquals(listOf("m:h-2", "m:h-3"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `identical replies are counted, so renamed copies in any order keep one bubble per reply`() {
        openThread("t1", at = 1_000)
        for (sent in 0 until 3) {
            dictate("ok", at = 3_000L + sent * 5_000)
            result(sendDraft(at = 5_000L + sent * 5_000), "done", now = 5_500L + sent * 5_000)
        }
        assertEquals(3, model.handoffs.size)
        assertEquals(3, sentKeys("ok").size)

        // The last reply's copy comes first: it stands for one reply, whichever.
        respond(requestOf(), thread("t1", extra = listOf(ours("h-3", "ok"))), revision = 2, now = 15_700)
        assertEquals(listOf("m:h-3", SessionScreens.HANDOFF_BUBBLE, "${SessionScreens.HANDOFF_BUBBLE} 1"), sentKeys("ok"))

        // Relay replaces that record with the app's own copy, and another reply's copy lands before it.
        val renamed = listOf(ours("h-1", " ok"), received("m4", "great"), ours("m-ok-1", "ok", status = null))
        respond(requestOf(), thread("t1", extra = renamed), revision = 3, now = 15_900)
        assertEquals(listOf("m:h-1", "m:m-ok-1", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        respond(requestOf(), thread("t1", extra = renamed + ours("h-2", "ok  ")), revision = 4, now = 16_100)
        assertEquals(listOf("m:h-1", "m:m-ok-1", "m:h-2"), sentKeys("ok"))
        assertTrue(model.handoffs.isEmpty())

        // Every copy renamed in place: three bubbles still, none of them ours again.
        val captured = listOf(ours("m-ok-2", "ok", status = null), received("m4", "great"), ours("m-ok-1", "ok", status = null), ours("m-ok-3", "ok", status = null))
        respond(requestOf(), thread("t1", extra = captured), revision = 5, now = 16_300)
        assertEquals(listOf("m:m-ok-2", "m:m-ok-1", "m:m-ok-3"), sentKeys("ok"))
    }

    @Test
    fun `a provider dropping an earlier copy may draw a reply twice, never hide it`() {
        openThread("t1", at = 1_000)
        // An earlier reply of ours in the same words reads first: its message is no longer captured.
        respond(requestOf(), thread("t1", older = listOf(ours("h-0", "ok"))), revision = 2, now = 2_000)
        dictate("ok", at = 3_000)
        val action = sendDraft(at = 5_000)
        assertEquals(listOf("m:h-0", SessionScreens.DRAFT_BUBBLE), sentKeys("ok"))

        // The provider's bounded log drops that earlier copy.
        respond(requestOf(), conversation("t1"), revision = 3, now = 5_300)
        assertEquals(listOf(SessionScreens.PENDING), sentBubbles("ok"))
        result(action, "done", now = 5_500)
        assertEquals(listOf(SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))

        // Its own copy then counts as the one dropped: the reply is drawn twice, not lost.
        respond(requestOf(), withReply("t1", "h-1", "ok"), revision = 4, now = 5_700)
        assertEquals(listOf("m:h-1", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))

        // A second identical reply is never hidden either, through more copies and drops.
        dictate("ok", at = 6_000)
        result(sendDraft(at = 8_000), "done", now = 8_500)
        assertEquals(2, model.handoffs.size)
        respond(requestOf(), thread("t1", extra = listOf(ours("h-2", "ok"))), revision = 5, now = 8_700)
        assertTrue(sentKeys("ok").size >= 2)
        respond(requestOf(), thread("t1", extra = listOf(ours("h-1", "ok"), ours("h-2", "ok"))), revision = 6, now = 8_900)
        assertEquals(listOf("m:h-1", "m:h-2", SessionScreens.HANDOFF_BUBBLE), sentKeys("ok"))
        assertEquals(1, model.handoffs.size)

        // The duplicate ends with its frame.
        send(SessionEvent.Back(9_100))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `a purge of its owner erases a handed-off reply, and another owner's purge keeps it`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        send(SessionEvent.NoticePurged("other"))
        assertEquals(1, model.handoffs.size)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        send(SessionEvent.NoticePurged("relay"))
        assertTrue(model.handoffs.isEmpty())
        assertTrue(SessionEffect.ShowFrame in effects)
        assertTrue(sentBubbles("see you").isEmpty())

        // Nothing brings it back: a later revision of the same page, still without the reply.
        respond(requestOf(), conversation("t1"), revision = 2, now = 5_900)
        assertTrue(sentBubbles("see you").isEmpty())
    }

    @Test
    fun `a reply handed off from a page that closed is gone before its owner is purged`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        send(SessionEvent.Back(5_600))
        assertTrue(model.state is SessionState.Root)
        assertTrue(model.handoffs.isEmpty())
        send(SessionEvent.NoticePurged("relay"))
        assertTrue(model.handoffs.isEmpty())
        assertTrue(model.history.entries.isEmpty())
    }

    @Test
    fun `an invalidated provider takes its handed-off replies with it`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        send(SessionEvent.ProviderInvalidated("relay"))
        assertTrue(model.handoffs.isEmpty())

        // Its Retry is answered without the reply: none of ours is drawn for it.
        shown(6_000)
        press(6_010)
        respond(requestOf(), conversation("t1"), revision = 2, now = 6_200)
        assertTrue(sentBubbles("see you").isEmpty())
    }

    @Test
    fun `a reply kept on its page lasts while the registration that took it answers, whatever the revisions`() {
        registration = "reg-1"
        openThread("t1", at = 1_000)
        respond(requestOf(), conversation("t1"), revision = 50, now = 2_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        // The link drops; the Retry is answered by the same registration: the reply is still ours to show.
        send(SessionEvent.LinkLost)
        send(SessionEvent.LinkRestored)
        assertEquals(1, model.handoffs.size)
        shown(6_000)
        press(6_010)
        respond(requestOf(), conversation("t1"), revision = 50, now = 6_200)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        // Again, now answered by a new registration with the same messages: its page says what it knows.
        send(SessionEvent.LinkLost)
        send(SessionEvent.LinkRestored)
        shown(7_000)
        press(7_010)
        registration = "reg-2"
        respond(requestOf(), conversation("t1"), revision = 50, now = 7_200)
        assertTrue(model.handoffs.isEmpty())
        assertTrue(sentBubbles("see you").isEmpty())
        respond(requestOf(), conversation("t1"), revision = 51, now = 7_400)
        assertTrue(sentBubbles("see you").isEmpty())
    }

    @Test
    fun `a thread opened again never shows an earlier page's kept reply, whatever its revision`() {
        registration = "reg-1"
        openThread("t1", at = 1_000, owner = "other")
        respond(requestOf(), conversation("t1"), revision = 50, now = 2_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        // Back and in again in the same session: the same frame index and page, a new answer.
        send(SessionEvent.Back(5_600))
        assertTrue(model.handoffs.isEmpty())
        openThreadCard(at = 6_000, owner = "other")
        assertTrue(sentBubbles("see you").isEmpty())

        // A new notice, a new session, a new registration counting from 1 with the same messages, then past 50.
        registration = "reg-2"
        openThread("t1", at = 10_000)
        for (revision in listOf(2L, 50L, 51L)) {
            respond(requestOf(), conversation("t1"), revision = revision, now = 12_000 + revision)
            assertTrue(sentBubbles("see you").isEmpty())
        }
    }

    @Test
    fun `a page that stops showing the thread ends the kept reply`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        respond(requestOf(), PageBody.Summary(primary = "Thread moved"), revision = 2, now = 5_700)
        assertTrue(model.handoffs.isEmpty())
        respond(requestOf(), conversation("t1"), revision = 3, now = 5_900)
        assertTrue(sentBubbles("see you").isEmpty())
    }

    @Test
    fun `an evicted frame keeps its kept reply until its page answers again`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        // Covered by another page and evicted for memory: nothing is drawn, nothing is forgotten.
        val page = model.state as SessionState.InPage
        val sentFrom = page.frames.single()
        val evicted = sentFrom.copy(status = FrameStatus.Unavailable(null, SessionReducer.UNAVAILABLE_EVICTED))
        model = model.copy(state = page.copy(frames = listOf(evicted, sentFrom.copy(pageId = "relay:main"))))
        send(SessionEvent.Tick(5_700))
        assertEquals(1, model.handoffs.size)

        // Uncovered, its page answers again: without the reply it is still ours to show, with it the page's.
        send(SessionEvent.Back(5_800))
        respond(requestOf(), conversation("t1"), revision = 2, now = 6_000)
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertEquals(SessionScreens.HANDOFF_BUBBLE, sentKeys("see you").single())
        respond(requestOf(), withReply("t1", "h-1", "see you"), revision = 3, now = 6_200)
        assertEquals(listOf("m:h-1"), sentKeys("see you"))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `a kept reply belongs to its page, not to the history, so it outlives the display bound and ends with its frame`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        result(sendDraft(at = 5_000), "done", now = 5_500)

        wallNow += com.anezium.rokidbus.shared.NoticeSurfaceContract.MAX_HISTORY_AGE_MS + 1
        send(SessionEvent.Tick(6_000))
        assertTrue(model.history.visible(wallNow).isEmpty())
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))

        send(SessionEvent.Back(6_100))
        assertTrue(model.handoffs.isEmpty())
    }

    @Test
    fun `a copy published before a refusal is the one bubble of an unconfirmed reply, and Type still edits it`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)

        // The provider could not confirm the handoff and recorded it as unconfirmed before refusing.
        val copy = ours("h-1", "see you", status = ConversationMessageStatus.UNCONFIRMED)
        respond(requestOf(), thread("t1", extra = listOf(copy)), revision = 2, now = 5_300)
        assertEquals(listOf("m:h-1"), sentKeys("see you"))
        result(action, "rejected", now = 5_500)
        assertEquals(DraftState.UNCONFIRMED, model.draft?.state)
        assertEquals(listOf("m:h-1"), sentKeys("see you"))
        assertEquals(listOf(SessionScreens.UNCONFIRMED_CHECK_PHONE), sentBubbles("see you"))
        assertTrue(model.handoffs.isEmpty())

        // The draft is still the wearer's to edit, never to send again as is.
        focus(at = 6_000)
        assertEquals(ComposerFocus(ComposerRules.TYPE, 1), top().composerFocus)
        shown(6_100)
        press(6_110)
        val start = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.TypeStart
        assertEquals("see you", start.start.initialText)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `an unconfirmed reply is drawn once whether its copy comes before or after the timeout or the refusal`() {
        // A copy handed off before the result timed out: the provider's bubble alone.
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        sendDraft(at = 5_000)
        respond(requestOf(), withReply("t1", "h-1", "see you"), revision = 2, now = 5_300)
        send(SessionEvent.Tick(5_200 + PageSurfaceContract.PAGE_TIMEOUT_MS))
        assertEquals(DraftState.UNCONFIRMED, model.draft?.state)
        assertEquals(listOf("m:h-1"), sentKeys("see you"))
        assertEquals(listOf(SessionScreens.HANDED_TO_APP), sentBubbles("see you"))
        assertTrue(effects.none { it is SendAction })

        // Refused first, its copy afterwards: the draft's bubble until the copy, then the copy alone.
        reset()
        openThread("t1", at = 100_000)
        dictate("see you", at = 103_000)
        val action = sendDraft(at = 105_000)
        result(action, "rejected", now = 105_500)
        assertEquals(listOf(SessionScreens.DRAFT_BUBBLE), sentKeys("see you"))
        val copy = ours("h-1", "see you", status = ConversationMessageStatus.UNCONFIRMED)
        respond(requestOf(), thread("t1", extra = listOf(copy)), revision = 2, now = 105_700)
        assertEquals(listOf("m:h-1"), sentKeys("see you"))
        assertEquals(DraftState.UNCONFIRMED, model.draft?.state)
    }

    @Test
    fun `an unanswered send is unconfirmed, focuses Type next and is never sent again`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        sendDraft(at = 5_000)

        send(SessionEvent.Tick(5_200 + PageSurfaceContract.PAGE_TIMEOUT_MS))
        assertEquals(DraftState.UNCONFIRMED, model.draft?.state)
        assertNull(model.pendingSend)
        val draftBubble = conversationBlock().bubbles.single { it.key == SessionScreens.DRAFT_BUBBLE }
        assertEquals(SessionScreens.UNCONFIRMED_CHECK_PHONE, draftBubble.meta)

        // A reconnect or the passing of time resends nothing.
        send(SessionEvent.LinkLost)
        send(SessionEvent.LinkRestored)
        send(SessionEvent.Tick(30_000))
        assertTrue(effects.none { it is SendAction })

        // Type first, prefilled with the retained text; Send is not offered for it.
        reopenThread("t1", at = 40_000)
        focus(at = 43_000)
        assertEquals(ComposerFocus(ComposerRules.TYPE, 1), top().composerFocus)
        shown(43_100)
        press(43_110)
        val start = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.TypeStart
        assertEquals("see you", start.start.initialText)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a failed dictation offers Type and never falls back to another microphone`() {
        openThread("t1", at = 1_000)
        startCapture(CaptureKind.DICTATE, at = 3_000)
        compose(ComposeInbound.Final(ComposeDictateFinal(model.capture!!.captureId, ComposeDictationReason.MIC_UNAVAILABLE)))
        assertNull(model.capture)
        assertTrue(model.micUnavailable)
        assertNull(model.draft)
        assertTrue(effects.none { it is SendCompose })
        // Type is focused at once, and the microphone's state is said.
        assertEquals(ComposerFocus(ComposerRules.TYPE, 1), top().composerFocus)
        assertEquals("${SessionScreens.MIC_UNAVAILABLE} · ${SessionScreens.USE_TYPE}", screen().status)
        val buttons = screen().footer as InlineFooter.Buttons
        assertEquals(ComposerRules.TYPE, buttons.buttons.single { it.selected }.key)

        // Back in reading, the composer's line says it; the next tap focuses Type again.
        send(SessionEvent.Back(4_000))
        val footer = screen().footer as InlineFooter.StatusLine
        assertEquals(SessionScreens.MIC_UNAVAILABLE, footer.text)
        assertEquals(SessionScreens.USE_TYPE, footer.sub)
        focus(at = 5_000)
        assertEquals(ComposerRules.TYPE, top().composerFocus?.key)
    }

    @Test
    fun `Back cancels a capture and the earlier draft stays, even when the phone answers late`() {
        openThread("t1", at = 1_000)
        dictate("first", at = 3_000)
        // Ready draft: Send, Dictate, Type.
        startCapture(CaptureKind.TYPE, at = 6_000, steps = 2)
        val id = model.capture!!.captureId
        compose(ComposeInbound.Text(ComposeTypeText(id, "first and more")))

        send(SessionEvent.Back(7_000))
        assertEquals(ComposeOutbound.TypeCancel(id), effects.filterIsInstance<SendCompose>().single().message)
        assertNull(model.capture)
        assertEquals("first", model.draft?.text)
        assertEquals(DraftState.READY, model.draft?.state)

        compose(ComposeInbound.Done(ComposeTypeDone(id, committed = true, text = "first and more")))
        assertEquals("first", model.draft?.text)
    }

    @Test
    fun `an empty committed typing is the one explicit discard`() {
        openThread("t1", at = 1_000)
        dictate("first", at = 3_000)
        startCapture(CaptureKind.TYPE, at = 6_000, steps = 2)
        compose(ComposeInbound.Done(ComposeTypeDone(model.capture!!.captureId, committed = true, text = "")))
        assertNull(model.draft)
        assertNull(model.capture)
    }

    @Test
    fun `the draft survives root, Back and the session closing`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val draft = model.draft

        assertEquals("back root · ${SessionScreens.DRAFT_KEPT}", screen().hint?.back)
        send(SessionEvent.Back(5_000))
        assertTrue(model.state is SessionState.Root)
        assertEquals(draft, model.draft)
        send(SessionEvent.Back(5_100))
        assertEquals(SessionState.Closed, model.state)
        assertEquals(draft, model.draft)

        reopenThread("t1", at = 10_000)
        assertEquals(draft, model.draft)
        focus(at = 13_000)
        assertEquals(ComposerRules.SEND, top().composerFocus?.key)
    }

    @Test
    fun `another thread's capture replaces the draft only when it completes, and says so before`() {
        openThread("t1", at = 1_000)
        dictate("for Ana", at = 3_000)
        send(SessionEvent.Back(5_000))
        send(SessionEvent.Back(5_100))

        openThread("t2", at = 10_000, owner = "chat", recipient = "Bo")
        startCapture(CaptureKind.DICTATE, at = 13_000)
        val id = model.capture!!.captureId
        compose(ComposeInbound.Partial(ComposeDictatePartial(id, "for Bo")))
        val live = conversationBlock().bubbles.single { it.key == SessionScreens.LIVE_BUBBLE }
        assertEquals("replaces the draft for Ana", live.meta)
        assertEquals("for Ana", model.draft?.text)

        // Cancelled: Ana's draft stays.
        send(SessionEvent.Back(14_000))
        assertEquals("for Ana", model.draft?.text)

        dictate("for Bo", at = 15_000)
        assertEquals(Draft("chat", "t2", destination("t2", "chat"), "Bo", "for Bo"), model.draft)
    }

    @Test
    fun `triple tap is not recognised over a capture and the session never opens over one`() {
        openThread("t1", at = 1_000)
        startCapture(CaptureKind.DICTATE, at = 3_000)
        send(SessionEvent.TripleTap(4_000))
        assertTrue(model.state is SessionState.InPage)
        assertTrue(model.capture != null)
        assertEquals(listOf(SessionEffect.None), effects)

        // Taken down from elsewhere, the capture is cancelled with it; only then does a session open.
        val id = model.capture!!.captureId
        send(SessionEvent.Abort)
        assertEquals(SessionState.Closed, model.state)
        assertNull(model.capture)
        assertTrue(effects.contains(SendCompose(ComposeOutbound.DictateStop(com.anezium.rokidbus.shared.ComposeDictateStop(id, cancel = true)))))
        send(SessionEvent.TripleTap(6_000))
        assertTrue(model.state is SessionState.Opening)
    }

    @Test
    fun `link loss cancels a capture and keeps the draft, and the return replays nothing`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        startCapture(CaptureKind.DICTATE, at = 6_000, steps = 1)
        val id = model.capture!!.captureId

        send(SessionEvent.LinkLost)
        assertNull(model.capture)
        assertTrue(effects.contains(SendCompose(ComposeOutbound.DictateStop(com.anezium.rokidbus.shared.ComposeDictateStop(id, cancel = true)))))
        assertEquals(DraftState.READY, model.draft?.state)
        assertEquals("see you", model.draft?.text)

        send(SessionEvent.LinkRestored)
        assertTrue(effects.none { it is SendAction || it is SendCompose })
        // The page needs the wearer's Retry and a new deliberate Send.
        assertTrue(top().status is FrameStatus.Unavailable)
    }

    @Test
    fun `losing the data plane ends a capture like a link loss, keeping the earlier draft`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        startCapture(CaptureKind.DICTATE, at = 6_000, steps = 1)
        val id = model.capture!!.captureId
        compose(ComposeInbound.Partial(ComposeDictatePartial(id, "said while the phone hub died")))

        send(SessionEvent.DataPlaneLost)
        assertNull(model.capture)
        assertTrue(effects.any { it is SendCompose })
        assertEquals("see you", model.draft?.text)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a withdrawn thread loses its draft's authority until a new notice for it reopens Type`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)

        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertEquals("see you", model.draft?.text)
        assertEquals(HistoryState.WITHDRAWN, model.history.entries.single().state)
        val line = screen().footer as InlineFooter.StatusLine
        assertEquals(ComposerRules.REPLY_UNAVAILABLE, line.text)
        assertEquals(StatusLineStyle.OFF, line.style)
        assertEquals(SessionScreens.NOT_SENT_HERE, conversationBlock().bubbles.single { it.key == SessionScreens.DRAFT_BUBBLE }.meta)
        shown(5_000)
        press(5_010)
        assertNull(top().composerFocus)

        // Another thread's notice changes nothing; the same thread's reopens Type, prefilled.
        arrive(conversationNotice("t9", "Zoe", "hi"))
        assertFalse(model.draft!!.reopened)
        arrive(conversationNotice("t1", "Ana", "still there?"))
        assertTrue(model.draft!!.reopened)
        focus(at = 6_000)
        assertEquals(ComposerFocus(ComposerRules.TYPE, 1), top().composerFocus)
        shown(6_100)
        press(6_110)
        val start = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.TypeStart
        assertEquals("see you", start.start.initialText)
        compose(ComposeInbound.Done(ComposeTypeDone(start.captureId, committed = true, text = "see you, sorry")))
        assertEquals(DraftState.READY, model.draft?.state)

        // Then OK, then a new Send.
        focus(at = 7_000)
        assertEquals(ComposerRules.SEND, top().composerFocus?.key)
    }

    @Test
    fun `a capture completing after its thread was withdrawn cannot be sent as is`() {
        openThread("t1", at = 1_000)
        startCapture(CaptureKind.DICTATE, at = 3_000)
        val id = model.capture!!.captureId
        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        compose(ComposeInbound.Final(ComposeDictateFinal(id, ComposeDictationReason.COMPLETED, "late")))
        assertEquals("late", model.draft?.text)
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        shown(5_000)
        press(5_010)
        assertNull(top().composerFocus)
    }

    @Test
    fun `a purge ends the owner's capture and its draft's authority`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        startCapture(CaptureKind.DICTATE, at = 6_000, steps = 1)
        val id = model.capture!!.captureId
        send(SessionEvent.NoticePurged("relay"))
        assertNull(model.capture)
        assertTrue(effects.contains(SendCompose(ComposeOutbound.DictateStop(com.anezium.rokidbus.shared.ComposeDictateStop(id, cancel = true)))))
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertTrue(model.history.entries.isEmpty())
    }

    @Test
    fun `authority_lost or a page that cannot reply keeps the text and withholds Send`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)
        send(
            SessionEvent.PageResult(
                JSONObject().put("invocationId", action.invocationId).put("status", "rejected").put("code", PageSurfaceContract.CODE_AUTHORITY_LOST),
                5_500,
            ),
        )
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertEquals("see you", model.draft?.text)
        assertNull(top().outcome)
        assertTrue(screen().footer is InlineFooter.StatusLine)

        // A page revision saying the thread cannot be replied to does the same for a fresh draft.
        reset()
        openThread("t1", at = 1_000)
        dictate("again", at = 3_000)
        val request = requestOf()
        respond(request, conversation("t1", replyable = false), revision = 2, now = 5_000)
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertEquals("again", model.draft?.text)
        shown(5_100)
        press(5_110)
        assertNull(top().composerFocus)
    }

    @Test
    fun `a page answer that crossed a withdrawal while no revision was shown never reopens the draft`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        // The thread page is opened again and still loading when the withdrawal arrives.
        openRoot(4_000)
        val card = root().stops.indexOfFirst { it.kind == RootStopKind.NOTICE_PREVIEW }
        repeat(card) { send(SessionEvent.Step(1, 4_900L + it)) }
        send(SessionEvent.Enter(5_000))
        val request = effects.filterIsInstance<RequestPage>().single().request
        assertEquals("relay:thread", request.correlation.pageId)
        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)

        // The answer in flight may have been computed before the withdrawal: it proves nothing.
        respond(request, conversation("t1"), now = 5_100)
        assertFalse(model.draft!!.reopened)
        assertTrue(screen().footer is InlineFooter.StatusLine)
        shown(6_000)
        press(6_010)
        assertNull(top().composerFocus)

        // Only a newer revision that still says it can reply reopens Type.
        respond(requestOf(), conversation("t1"), revision = 7, now = 7_000)
        assertTrue(model.draft!!.reopened)
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a newer replyable revision of the draft's own thread reopens Type like a new notice, never Send as is`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        // The app reposts its notification without the reply action: the event is withdrawn.
        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        val request = requestOf()

        // The revision the authority was lost on proves nothing, whatever it says.
        respond(request, conversation("t1"), revision = 1, now = 4_000, expectShown = false)
        assertFalse(model.draft!!.reopened)
        assertTrue(screen().footer is InlineFooter.StatusLine)

        // It reposts with the reply action and no new message: only the page says it can reply.
        respond(request, conversation("t1"), revision = 2, now = 5_000)
        assertTrue(model.draft!!.reopened)
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertTrue(screen().footer is InlineFooter.Buttons)
        focus(at = 6_000)
        assertEquals(ComposerRules.TYPE, top().composerFocus?.key)
        assertTrue(effects.none { it is SendAction })

        // Type reopens it prefilled as a new capture; only its OK makes it ready, then a new Send.
        shown(6_100)
        press(6_110)
        val start = effects.filterIsInstance<SendCompose>().single().message as ComposeOutbound.TypeStart
        assertEquals("see you", start.start.initialText)
        compose(ComposeInbound.Done(ComposeTypeDone(start.captureId, committed = true, text = "see you")))
        assertEquals(DraftState.READY, model.draft?.state)
        assertTrue(effects.none { it is SendAction })
        focus(at = 7_000)
        assertEquals(ComposerRules.SEND, top().composerFocus?.key)

        // A later revision that cannot reply takes it back.
        respond(request, conversation("t1", replyable = false), revision = 3, now = 8_000)
        assertEquals(DraftState.AUTHORITY_LOST, model.draft?.state)
        assertFalse(model.draft!!.reopened)
    }

    @Test
    fun `another thread's draft is named on the focused Dictate and Type before a capture starts`() {
        openThread("t1", at = 1_000)
        // With no draft anywhere, focus names nothing.
        focus(at = 2_000)
        assertEquals(ScreenHint(SessionScreens.FOCUS_START, SessionScreens.BACK_READING), screen().hint)
        send(SessionEvent.Back(2_100))
        assertNull(top().composerFocus)
        dictate("for Ana", at = 3_000)

        openThread("t2", at = 10_000, owner = "chat", recipient = "Bo")
        focus(at = 12_000)
        assertEquals(ComposerRules.DICTATE, top().composerFocus?.key)
        assertEquals(ScreenHint("tap start · replaces the draft for Ana", SessionScreens.BACK_READING), screen().hint)
        send(SessionEvent.Step(1, 12_100))
        assertEquals(ComposerRules.TYPE, top().composerFocus?.key)
        assertEquals("tap start · replaces the draft for Ana", screen().hint?.action)
        // Nothing is replaced yet.
        assertEquals("for Ana", model.draft?.text)
    }

    @Test
    fun `a group thread's received bubbles carry their sender's name, and only those`() {
        openThread("t1", at = 1_000)
        val group = conversation("t1").copy(
            messages = listOf(
                ConversationMessage("m1", ConversationRole.RECEIVED, "on est devant", sender = "Mika"),
                ConversationMessage("m2", ConversationRole.RECEIVED, "moi aussi", sender = "Alan"),
                ConversationMessage("m3", ConversationRole.OURS, "j'arrive", sender = "Me"),
                ConversationMessage("m4", ConversationRole.RECEIVED, "ok"),
            ),
        )
        respond(requestOf(), group, revision = 2, now = 2_000)
        assertEquals(listOf("Mika", "Alan", null, null), conversationBlock().bubbles.map { it.sender })
    }

    @Test
    fun `a withdrawn preview retains its arrival time only in history`() {
        arrive(conversationNotice("t1", "Ana", "on est devant"))
        openRoot(at = 1_000)
        fun card() = screen().blocks.first() as ScreenBlock.Card
        assertEquals("14:02", card().time)
        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertTrue(root().stops.none { it.kind == RootStopKind.NOTICE_PREVIEW })
        assertEquals(wallNow, model.history.entries.single().notice.atWallMs)
    }

    @Test
    fun `a refused send without authority_lost is unconfirmed and offers Type first`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)
        send(
            SessionEvent.PageResult(
                JSONObject().put("invocationId", action.invocationId).put("status", "rejected").put("message", "unconfirmed · check on the phone"),
                5_500,
            ),
        )
        assertEquals(DraftState.UNCONFIRMED, model.draft?.state)
        assertNull(model.pendingSend)
        focus(at = 6_000)
        assertEquals(ComposerRules.TYPE, top().composerFocus?.key)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a stale send keeps the draft for a new Send on the new revision`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)
        send(SessionEvent.PageResult(JSONObject().put("invocationId", action.invocationId).put("status", "stale"), 5_500))
        assertEquals(DraftState.READY, model.draft?.state)
        assertNull(model.pendingSend)
        assertTrue(effects.none { it is SendAction })
        focus(at = 6_000)
        assertEquals(ComposerRules.SEND, top().composerFocus?.key)
    }

    @Test
    fun `bubbles take their side from the role alone`() {
        openThread("t1", at = 1_000)
        val sides = conversationBlock().bubbles.map { it.key to it.side }
        assertEquals(
            listOf("m:m1" to BubbleSide.LEFT, "m:m2" to BubbleSide.RIGHT, "m:m3" to BubbleSide.NONE),
            sides,
        )
        val header = screen().header
        assertEquals("RELAY · ANA", header?.title)
        assertEquals("tap reply", screen().hint?.action)
    }

    @Test
    fun `a conversation follows its end until scrolled up, then keeps its stop across layouts`() {
        openThread("t1", at = 1_000)
        val frame = FrameIdentity(model.generation, 1)
        val revision = (top().status as FrameStatus.Shown).revision
        val starts = listOf(DocumentAnchor("m:m1", 0), DocumentAnchor("m:m2", 0), DocumentAnchor("m:m3", 0))
        // The first layout lands at the end, with no anchor: the end is followed.
        send(SessionEvent.DocumentPaged(frame, "relay:thread", revision, starts, 0))
        assertEquals(2, top().page)
        assertNull(top().anchor)
        assertEquals("swipe scroll · tap reply", screen().hint?.action)
        assertEquals("3/3", screen().header?.trail)

        // Scrolled up, the stop is held by its anchor; a longer layout keeps it where it falls.
        send(SessionEvent.Step(-1, 2_000))
        assertEquals(1, top().page)
        assertEquals(starts[1], top().anchor)
        val longer = starts + DocumentAnchor("m:m3", 40)
        send(SessionEvent.DocumentPaged(frame, "relay:thread", revision, longer, 1))
        assertEquals(1, top().page)
        assertEquals(starts[1], top().anchor)

        // Scrolled back to the end, the end is followed again: a longer layout lands on its last stop.
        send(SessionEvent.Step(1, 2_100))
        send(SessionEvent.Step(1, 2_200))
        assertEquals(3, top().page)
        assertNull(top().anchor)
        send(SessionEvent.DocumentPaged(frame, "relay:thread", revision, longer + DocumentAnchor("live", 0), 3))
        assertEquals(4, top().page)
        assertNull(top().anchor)
        assertTrue(effects.none { it is RequestPage || it is SendAction })
    }

    // ---- notifications ------------------------------------------------------------------------

    @Test
    fun `the root's conversation card keeps its entry until withdrawn`() {
        arrive(conversationNotice("t1", "Ana", "on est devant"))
        openRoot(at = 1_000)
        val card = root().stops.first()
        assertEquals(NoticeCardKind.CONVERSATION, card.notice?.kind)
        assertEquals("relay:thread", card.pageId)
        val entryId = card.notice?.entryId

        // A newer thread of the same owner neither swaps the card nor makes it an aggregate.
        arrive(conversationNotice("t2", "Bo", "on my way"))
        val after = root().stops.first()
        assertEquals(entryId, after.notice?.entryId)
        assertEquals(NoticeCardKind.CONVERSATION, after.notice?.kind)
        assertEquals("Ana", after.text)
        assertEquals(2, root().stops.single { it.kind == RootStopKind.NOTIFICATIONS }.count)

        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertTrue(root().stops.none { it.kind == RootStopKind.NOTICE_PREVIEW })
        assertEquals(HistoryState.WITHDRAWN, model.history.entry(entryId!!)?.state)
        // A press begun on the vanished card cannot open its replacement.
        press(3_000, start = 2_000)
        assertTrue(effects.none { it is RequestPage })

        openRoot(at = 4_000)
        assertEquals("Bo", root().stops.first().text)
        shown(5_000)
        press(5_100)
        val request = effects.filterIsInstance<RequestPage>().single().request
        assertEquals("relay:thread", request.correlation.pageId)
        assertEquals(destination("t2").paramsJson, request.paramsJson)
    }

    @Test
    fun `removing the selected preview requires a new drawn contact on its replacement`() {
        arrive(conversationNotice("t1", "Ana", "hello"))
        openRoot(at = 1_000)
        shown(2_000)
        send(SessionEvent.NoticeWithdrawn("relay", "t1"))
        assertEquals(RootStopKind.NOTIFICATIONS, root().stops[root().selected].kind)
        press(2_500, start = 2_100)
        assertTrue(model.state is SessionState.Root)
        shown(3_000)
        press(3_100, start = 2_100)
        assertTrue(model.state is SessionState.Root)
        press(3_200)
        assertTrue(model.state is SessionState.InPage)
    }

    @Test
    fun `a one-to-one card does not repeat its sender before each line`() {
        // Relay sends a thread's messages as lines, each under its sender's name.
        arrive(conversationNotice("t1", "Mika", "").copy(body = null, lines = listOf("Mika: Can you check the build", "Mika: CI is red")))
        openRoot(at = 1_000)
        val drawn = screen().blocks.first() as ScreenBlock.Card
        assertEquals("Mika", drawn.primary)
        assertEquals("Can you check the build CI is red", drawn.secondary)
    }

    @Test
    fun `a group card keeps every sender, and so does a thread with a reply of ours`() {
        arrive(conversationNotice("t1", "Team", "").copy(body = null, lines = listOf("Mika: Can you check the build", "Ana: on it")))
        openRoot(at = 1_000)
        assertEquals("Mika: Can you check the build Ana: on it", (screen().blocks.first() as ScreenBlock.Card).secondary)

        val reply = conversationNotice("t2", "Mika", "").copy(body = null, lines = listOf("Mika: Can you check the build", "Me: on it"))
        assertEquals("Mika: Can you check the build Me: on it", reply.message)
        // A body is read the same way, its line breaks kept.
        assertEquals("check the build\nCI is red", conversationNotice("t3", "Mika", "Mika: check the build\nMika: CI is red").message)
        assertEquals("Mikael: hi", conversationNotice("t4", "Mika", "Mikael: hi").message)
    }

    @Test
    fun `a sender's name is matched as written, never as a pattern, and only before a whole message`() {
        fun lines(title: String, vararg said: String) = conversationNotice("t1", title, "").copy(body = null, lines = said.toList()).message

        // Characters that mean something in a pattern are only characters.
        assertEquals("hi there", lines("Ana (work) [x]*", "Ana (work) [x]*: hi", "Ana (work) [x]*: there"))
        assertEquals("Ana work: hi", lines("Ana (work)", "Ana work: hi"))
        assertEquals("A.na: hi", lines("Ana", "A.na: hi"))
        // A bare or cut prefix is not a sender before a message: every line stays as it came.
        assertEquals("Mika: hi Mika:", lines("Mika", "Mika: hi", "Mika:"))
        assertEquals("Mika:", lines("Mika", "Mika:"))
        assertEquals("Mik: hi", lines("Mika", "Mik: hi"))
        assertEquals("Mika:hi", lines("Mika", "Mika:hi"))
        // Nothing to say is no preview, and an empty title strips nothing.
        assertNull(lines("Mika", "", "  "))
        assertNull(conversationNotice("t1", "Mika", "  ").message)
        assertEquals(": hi", lines("", ": hi"))
        assertEquals("Mika: hi", lines("  ", "Mika: hi"))
    }

    @Test
    fun `a one-to-one card from another conversation owner drops the repeated sender too`() {
        arrive(conversationNotice("t1", "Mika", "", owner = "chat").copy(body = null, lines = listOf("Mika: build is green", "Mika: merging")))
        openRoot(at = 1_000)
        val drawn = screen().blocks.first() as ScreenBlock.Card
        assertEquals("Mika", drawn.primary)
        assertEquals("build is green merging", drawn.secondary)
    }

    @Test
    fun `several live threads of one owner make an aggregate opening its main page`() {
        arrive(conversationNotice("t1", "Ana", "hi"))
        arrive(conversationNotice("t2", "Bo", "hello"))
        openRoot(at = 1_000)
        val card = root().stops.first()
        assertEquals(NoticeCardKind.AGGREGATE, card.notice?.kind)
        assertEquals("2 conversations", card.text)
        assertEquals("Bo, Ana", card.notice?.secondary)
        send(SessionEvent.Enter(2_000))
        assertEquals("relay:main", effects.filterIsInstance<RequestPage>().single().request.correlation.pageId)
    }

    @Test
    fun `generic destinations open from root and history with a local fallback offline`() {
        for (history in listOf(false, true)) for (offline in listOf(false, true)) {
            reset()
            val entry = conversationNotice("q", "Question", "Answer").copy(conversation = false)
            arrive(if (history) entry.copy(body = null, lines = listOf("The", "answer")) else entry)
            openRoot(at = 1_000)
            val card = screen().blocks.first() as ScreenBlock.Card
            assertEquals(NoticeCardKind.GENERIC, root().stops.first().notice?.kind)
            assertEquals("Question", card.primary)
            assertEquals(if (history) "The answer" else "Answer", card.secondary)
            if (history) {
                val local = LocalPages({ model.history }, { emptyList() }, { emptyList() }, { true }, { "14:02" }, { wallNow })
                repeat(root().stops.indexOfFirst { it.kind == RootStopKind.NOTIFICATIONS }) { send(SessionEvent.Step(1, 1_900L + it)) }
                send(SessionEvent.Enter(2_000))
                send(SessionEvent.PageResponse(local.answer(requestOf()), 2_100))
            }
            if (offline) send(SessionEvent.LinkLost)
            send(SessionEvent.Enter(2_200))
            val saved = model.history.entries.single()
            assertEquals(if (offline) HistoryState.NEW else HistoryState.SEEN, saved.state)
            assertEquals(if (offline) RootStops.NOTICE_PAGE_ID else "relay:thread", top().pageId)
            assertEquals(if (offline) NotificationHistory.entryParams(saved.id) else destination("q").paramsJson, top().paramsJson)
        }
    }

    @Test
    fun `generic previews never repeat the primary text`() {
        for (title in listOf(" ", "Answer")) {
            val notice = conversationNotice("q", title, "Answer").copy(conversation = false)
            val preview = NotificationHistory().generic(HistoryEntry("1", notice))
            assertEquals("Answer", preview.text)
            assertNull(preview.card?.secondary)
        }
    }

    @Test
    fun `a withdrawn generic destination opens the saved copy even while linked`() {
        for (history in listOf(false, true)) {
            reset()
            arrive(conversationNotice("q", "Question", "Answer", "assistant").copy(conversation = false))
            openRoot(at = 1_000)
            // The displayed stop may predate the withdrawal.
            model = model.copy(history = model.history.withdraw("assistant", "q"))
            if (history) {
                val local = LocalPages({ model.history }, { emptyList() }, { emptyList() }, { true }, { "14:02" }, { wallNow })
                repeat(root().stops.indexOfFirst { it.kind == RootStopKind.NOTIFICATIONS }) { send(SessionEvent.Step(1, 1_900L + it)) }
                send(SessionEvent.Enter(2_000))
                send(SessionEvent.PageResponse(local.answer(requestOf()), 2_100))
            }
            send(SessionEvent.Enter(2_200))
            val saved = model.history.entries.single()
            assertEquals(HistoryState.WITHDRAWN, saved.state)
            assertEquals(RootStops.NOTICE_PAGE_ID, top().pageId)
            assertEquals(NotificationHistory.entryParams(saved.id), top().paramsJson)
        }
    }

    @Test
    fun `a Notifications row opens the exact thread and marks its entry seen`() {
        arrive(NoticeEntry("todo", "Todo", "Milk", null, atWallMs = wallNow))
        arrive(conversationNotice("t1", "Ana", "on est devant"))
        val local = LocalPages({ model.history }, { emptyList() }, { emptyList() }, { true }, { "14:02" }, { wallNow })
        openRoot(at = 1_000)
        val notifications = root().stops.indexOfFirst { it.kind == RootStopKind.NOTIFICATIONS }
        repeat(notifications) { send(SessionEvent.Step(1, 1_900L + it)) }
        send(SessionEvent.Enter(2_000))
        send(SessionEvent.PageResponse(local.answer(requestOf()), 2_100))
        assertEquals(2, items.rows((top().status as FrameStatus.Shown).snapshot.page).size)

        send(SessionEvent.Enter(2_200))
        val request = requestOf()
        assertEquals("relay:thread", request.correlation.pageId)
        assertEquals(destination("t1").paramsJson, request.paramsJson)
        assertEquals(HistoryState.SEEN, model.history.entries.first().state)
        assertEquals(HistoryState.NEW, model.history.entries.last().state)
    }

    @Test
    fun `without the launcher bundle a conversation page is never drawn nor composed`() {
        negotiated = false
        arrive(conversationNotice("t1", "Ana", "hi"))
        openRoot(at = 1_000)
        // The host keeps the bundle's fields out of the history then; even given one, the page stays inert.
        send(SessionEvent.Enter(2_000))
        respond(requestOf(), conversation("t1"), now = 2_100, expectShown = false)
        assertTrue(top().status is FrameStatus.Unavailable)
        assertNull(model.capture)
    }

    @Test
    fun `the history is bounded, aged, purged by owner and keeps the band's text`() {
        var history = NotificationHistory()
        repeat(31) { history = history.add(NoticeEntry("relay", "Relay", "Ana", "msg $it", atWallMs = it.toLong())) }
        assertEquals(maxHistory, history.entries.size)
        assertEquals("msg 30", history.entries.first().notice.body)

        val day = 24L * 60 * 60 * 1000
        val aged = NotificationHistory()
            .add(NoticeEntry("relay", "Relay", null, "old", atWallMs = 0))
            .add(NoticeEntry("relay", "Relay", null, "new", atWallMs = day))
        assertEquals(listOf("new"), aged.visible(day).map { it.notice.body })
        assertEquals(listOf("new", "old"), aged.visible(day - 1).map { it.notice.body })

        // The redacted text the band showed is kept as it was, never rewritten.
        val redacted = NotificationHistory().add(NoticeEntry("relay", "Relay", "Hidden sender", "New message", atWallMs = 0))
        assertEquals("Hidden sender", redacted.entries.single().notice.text)
        assertEquals("New message", redacted.entries.single().notice.body)

        val mixed = NotificationHistory()
            .add(NoticeEntry("relay", "Relay", null, "a", atWallMs = 0, eventKey = "k1"))
            .add(NoticeEntry("todo", "Todo", null, "b", atWallMs = 0, eventKey = "k1"))
        assertEquals(listOf("todo"), mixed.purge("relay").entries.map { it.notice.ownerPluginId })
        val withdrawn = mixed.withdraw("relay", "k1")
        assertEquals(listOf(HistoryState.NEW, HistoryState.WITHDRAWN), withdrawn.entries.map { it.state })
        // Withdrawn is never rolled back to seen.
        val id = withdrawn.entries.last().id
        assertEquals(HistoryState.WITHDRAWN, withdrawn.markSeen(id).entry(id)?.state)
    }

    // ---- helpers ------------------------------------------------------------------------------

    private val maxHistory = com.anezium.rokidbus.shared.NoticeSurfaceContract.MAX_HISTORY_ENTRIES

    private fun reset() {
        model = SessionModel()
        effects = emptyList()
    }

    private fun destination(thread: String, owner: String = "relay") =
        PageDestination("$owner:thread", JSONObject().put("thread", thread).toString())

    private fun conversationNotice(thread: String, sender: String, text: String, owner: String = "relay") = NoticeEntry(
        ownerPluginId = owner,
        sourceLabel = if (owner == "relay") "Relay" else owner,
        title = sender,
        body = text,
        atWallMs = wallNow,
        destination = destination(thread, owner),
        eventKey = thread,
        conversation = true,
    )

    private fun arrive(entry: NoticeEntry) = send(SessionEvent.NoticeArrived(NoticePreview(RootStops.NOTICE_PAGE_ID, entry.text), entry))

    private fun conversation(thread: String, recipient: String = "Ana", replyable: Boolean = true) = PageBody.Conversation(
        threadKey = thread,
        messages = listOf(
            ConversationMessage("m1", ConversationRole.RECEIVED, "on est devant"),
            ConversationMessage("m2", ConversationRole.OURS, "j'arrive"),
            ConversationMessage("m3", ConversationRole.UNKNOWN, "?"),
        ),
        caption = "captured 14:02",
        composer = ConversationComposer(recipient, "send", 500, replyable),
    )

    /** The thread's page in a revision that carries a reply of ours, as its provider recorded it. */
    private fun withReply(thread: String, id: String, text: String) = conversation(thread).let {
        it.copy(messages = it.messages + ConversationMessage(id, ConversationRole.OURS, text, status = ConversationMessageStatus.HANDED_OFF))
    }

    /** The thread's page with [older] before its usual messages and [extra] after them. */
    private fun thread(thread: String, extra: List<ConversationMessage> = emptyList(), older: List<ConversationMessage> = emptyList()) =
        conversation(thread).let { it.copy(messages = older + it.messages + extra) }

    @Test
    fun `a refused send that says not_sent keeps the draft sendable`() {
        openThread("t1", at = 1_000)
        dictate("see you", at = 3_000)
        val action = sendDraft(at = 5_000)
        send(
            SessionEvent.PageResult(
                JSONObject().put("invocationId", action.invocationId).put("status", "rejected")
                    .put("code", PageSurfaceContract.CODE_NOT_SENT).put("message", "Not sent · the connection is unavailable"),
                5_500,
            ),
        )
        assertEquals(DraftState.READY, model.draft?.state)
        assertNull(model.pendingSend)
        shown(5_600)
        val draftBubble = conversationBlock().bubbles.single { it.key == SessionScreens.DRAFT_BUBBLE }
        assertEquals(SessionScreens.DRAFT_NOT_SENT, draftBubble.meta)
        assertTrue(effects.none { it is SendAction })
    }

    @Test
    fun `a dictation that heard nothing keeps the microphone on offer`() {
        openThread("t1", at = 1_000)
        startCapture(CaptureKind.DICTATE, at = 3_000)
        compose(ComposeInbound.Final(ComposeDictateFinal(model.capture!!.captureId, ComposeDictationReason.NO_SPEECH)))
        assertNull(model.capture)
        assertFalse(model.micUnavailable)
        assertNull(model.draft)
        assertEquals(ComposerRules.TYPE, top().composerFocus?.key)
    }

    private fun ours(id: String, text: String, status: ConversationMessageStatus? = ConversationMessageStatus.HANDED_OFF) =
        ConversationMessage(id, ConversationRole.OURS, text, status = status)

    private fun received(id: String, text: String) = ConversationMessage(id, ConversationRole.RECEIVED, text)

    /** The meta line of each bubble saying [text], in order. */
    private fun sentBubbles(text: String): List<String?> = conversationBlock().bubbles.filter { it.text.trim() == text }.map { it.meta }

    /** The key of each bubble saying [text], in order: a message's own, or the hub's. */
    private fun sentKeys(text: String): List<String> = conversationBlock().bubbles.filter { it.text.trim() == text }.map { it.key }

    /** The registration the phone stamps on the page answers and results that follow; none when null. */
    private var registration: String? = null

    private fun stamped(payload: JSONObject): JSONObject =
        payload.apply { registration?.let { put(PageSurfaceContract.FIELD_PROVIDER_REGISTRATION_ID, it) } }

    private fun result(action: com.anezium.rokidbus.shared.PageSurfaceInvocation, status: String, now: Long) =
        send(SessionEvent.PageResult(stamped(JSONObject().put("invocationId", action.invocationId).put("status", status)), now))

    private val sendAction: JSONObject
        get() = JSONObject().put("id", "send").put("label", "Send").put("kind", "plugin").put("confirm", false)
            .put(PageActionTypeContract.FIELD_TYPED, PageActionTypeContract.encode(PageActionType.ComposeSend))
            .put(QuickActionPolicyContract.FIELD_HUB_QUICK, false)

    private fun respond(
        request: PageSurfaceRequest,
        body: PageBody,
        revision: Long = 1,
        now: Long,
        expectShown: Boolean = true,
    ) {
        val payload = PageSurfaceContract.correlationPayload(request.correlation)
            .put("revision", revision).put("template", body.template).put("title", "Ana")
            .put("body", PageTemplateContract.encode(body)).put("actions", JSONArray().put(sendAction)).put("live", true)
        send(SessionEvent.PageResponse(stamped(payload), now))
        if (expectShown) assertTrue(top().status is FrameStatus.Shown)
    }

    /** The request in flight for the top frame: the last one asked, or the one that showed it. */
    private fun requestOf(): PageSurfaceRequest {
        val top = top()
        val requestId = when (val status = top.status) {
            is FrameStatus.Loading -> status.requestId
            is FrameStatus.Shown -> status.requestId
            is FrameStatus.Unavailable -> error("no request")
        }
        val frameIndex = (model.state as SessionState.InPage).frames.size
        return PageSurfaceRequest(
            com.anezium.rokidbus.shared.PageCorrelation(requestId, model.generation, frameIndex, top.pageId),
            SessionReducer.REASON_OPEN,
            top.paramsJson,
        )
    }

    /** A conversation notice, a new session, its card, and the thread's page shown. */
    private fun openThread(thread: String, at: Long, owner: String = "relay", recipient: String = "Ana") {
        arrive(conversationNotice(thread, recipient, "on est devant", owner))
        reopenThread(thread, at, owner, recipient)
    }

    private fun reopenThread(thread: String, at: Long, owner: String = "relay", recipient: String = "Ana") {
        openRoot(at)
        openThreadCard(at, thread, owner, recipient)
    }

    /** From the root, the conversation card opens its thread's page. */
    private fun openThreadCard(at: Long, thread: String = "t1", owner: String = "relay", recipient: String = "Ana") {
        val card = root().stops.indexOfFirst { it.kind == RootStopKind.NOTICE_PREVIEW }
        val steps = card - root().selected
        repeat(kotlin.math.abs(steps)) { send(SessionEvent.Step(if (steps > 0) 1 else -1, at + 900L + it)) }
        send(SessionEvent.Enter(at + 1_000))
        val request = effects.filterIsInstance<RequestPage>().single().request
        assertEquals("$owner:thread", request.correlation.pageId)
        respond(request, conversation(thread, recipient), now = at + 1_100)
    }

    private fun openRoot(at: Long) {
        if (model.state != SessionState.Closed) {
            while (model.state != SessionState.Closed) send(SessionEvent.Back(at - 10))
        }
        send(SessionEvent.TripleTap(at))
        send(SessionEvent.Tick(at + PageSurfaceContract.GATE_MS))
        assertTrue(model.state is SessionState.Root)
    }

    /** Reading to focus: the screen is drawn at [at], the press begins after it. */
    private fun focus(at: Long) {
        shown(at)
        press(at + 10)
    }

    /** Focus, [steps] along the buttons, then a fresh press starts [kind]. */
    private fun startCapture(kind: CaptureKind, at: Long, steps: Int = if (kind == CaptureKind.TYPE) 1 else 0) {
        focus(at)
        repeat(steps) { send(SessionEvent.Step(1, at + 20 + it)) }
        shown(at + 100)
        press(at + 110)
        assertEquals(kind, model.capture?.kind)
    }

    /** A completed dictation of [text], from reading. */
    private fun dictate(text: String, at: Long) {
        val steps = if (model.draft?.isFor(model.capture?.ownerPluginId ?: currentOwner(), currentThread()) == true &&
            model.draft?.state == DraftState.READY
        ) {
            1
        } else {
            0
        }
        startCapture(CaptureKind.DICTATE, at, steps)
        val id = model.capture!!.captureId
        send(SessionEvent.Enter(at + 500, pressStartMs = at + 490))
        compose(ComposeInbound.Final(ComposeDictateFinal(id, ComposeDictationReason.COMPLETED, text)))
        assertNull(model.capture)
    }

    /** From reading with a ready draft: focus lands on Send, a fresh press sends it. */
    private fun sendDraft(at: Long): com.anezium.rokidbus.shared.PageSurfaceInvocation {
        focus(at)
        assertEquals(ComposerRules.SEND, top().composerFocus?.key)
        shown(at + 100)
        press(at + 110)
        return effects.filterIsInstance<SendAction>().single().action
    }

    private fun currentOwner(): String? = PageTemplateContract.namespaceOf(top().pageId)

    private fun currentThread(): String? =
        (top().status as? FrameStatus.Shown)?.let { items.conversation(it.snapshot.page)?.threadKey }

    private fun compose(message: ComposeInbound) = send(SessionEvent.ComposeReceived(message, 0))

    private fun shown(atMs: Long) {
        send(SessionEvent.FocusShown(SessionFocus.tokenOf(model) ?: error("nothing on screen"), atMs))
    }

    private fun press(at: Long, start: Long = at) = send(SessionEvent.Enter(at + 40, pressStartMs = start))

    private fun send(event: SessionEvent) {
        val transition = reducer.reduce(model, event)
        model = transition.model
        effects = transition.effects
    }

    private fun screen(): SessionScreen = screens.screen(model.state, null, model.generation, CommandFacts.of(model))

    private fun conversationBlock(): ScreenBlock.Conversation = screen().blocks.filterIsInstance<ScreenBlock.Conversation>().single()

    private fun root() = model.state as SessionState.Root
    private fun top() = (model.state as SessionState.InPage).frames.last()
}
