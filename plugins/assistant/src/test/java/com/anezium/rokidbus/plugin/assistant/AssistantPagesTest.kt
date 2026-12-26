package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.shared.ComposerSlot
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageActionType
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageSurfaceAction
import com.anezium.rokidbus.shared.PageSurfaceValidationResult
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.PageTemplateContract
import org.junit.Assert.*
import org.junit.Test

class AssistantPagesTest {
    private val status = LiveStatus(LiveState.LISTENING, LiveRoute.GLASSES_HALF_DUPLEX, false, true, true)
    private val task = AgentTask("work", "Research", "", createdAtMs = 1)
    private fun thread(i: Int) = AssistantThread("id-$i", "Title $i", 0, i.toLong(),
        listOf(AssistantThreadMessage("assistant", "Answer $i", false, null, i.toLong())))

    private fun checkPage(page: NexusPage.Content): PageBody {
        assertTrue(page.live)
        val actions = page.actions.map {
            PageSurfaceAction(it.id, it.label, it.kind.wireValue, it.confirm,
                if (it.typed == NexusActionType.ComposeSend) PageActionType.ComposeSend else null)
        }
        val json = PageTemplateContract.encode(page.body).toString()
        assertTrue(json.toByteArray().size < 65_536)
        val result = PageTemplateContract.decode(page.body.template, json, actions, "assistant", 7)
        assertTrue(result.toString(), result is PageSurfaceValidationResult.Valid)
        return page.body
    }

    @Test fun mainKeepsSelectionDuringLoadingAndLiveTransitions() {
        val cold = checkPage(AssistantPages.main(1, null, emptyList(), null, false)).items
        assertEquals(listOf("live", "new", "loading"), cold.map { it.id })
        assertFalse(cold.first().enabled)
        assertFalse(cold.last().enabled)
        assertTrue(cold.none { it.section != null })
        val entries = (1..23).map(::thread)
        val ready = task.copy(id = "done", status = AgentTaskStatus.COMPLETED)
        val rows = checkPage(AssistantPages.main(2, entries, listOf(task, ready), null, true)).items
        assertEquals(listOf("live", "new", "id-23", "id-22", "all-threads", "tasks"), rows.map { it.id })
        assertEquals(PageTarget.Action("go-live"), rows.first().target)
        assertEquals(PageTarget.Page("assistant:new"), rows[1].target)
        assertEquals(listOf("RECENT", "BACKGROUND"), rows.mapNotNull { it.section })
        assertEquals("1 running · 1 ready", rows.last().sub)
        assertEquals("23", rows[4].sub)
        val active = checkPage(AssistantPages.main(3, emptyList(), emptyList(), status, true)).items.first()
        assertEquals("live", active.id)
        assertEquals("Live · Listening", active.label)
        assertEquals(PageTarget.Page(LIVE_PAGE), active.target)
        val list = checkPage(AssistantPages.threads(4, entries)).items
        assertEquals(20, list.size)
        assertTrue(list.first().sub!!.endsWith(" · Answer 23"))
        assertEquals(PageTarget.Page("assistant:thread:id-23"), list.first().target)
        assertEquals("No conversations yet", (AssistantPages.threads(1, emptyList()).body as PageBody.SelectableList).emptyText)
    }

    @Test fun newestMessagesFitEncodedBytesEvenWithEscapesAndUnicode() {
        val messages = List(40) { i -> AssistantThreadMessage(if (i % 2 == 0) "user" else "assistant",
            "$i " + "漢😀\n\"\\".repeat(800), false, null, i.toLong()) }
        val page = AssistantPages.thread(1, "id-1", thread(1).copy(messages = messages), true, true)
        val body = checkPage(page) as PageBody.Conversation
        assertTrue(PageTemplateContract.encode(body).toString().toByteArray().size <= 60_000)
        assertTrue(body.messages.size in 2..39)
        assertTrue(body.messages.all { it.text.length <= 2000 && !it.text.last().isHighSurrogate() })
        assertTrue(body.messages.last().text.startsWith("39 "))
        assertEquals(ConversationRole.RECEIVED, body.messages.last().role)
        assertEquals(ConversationRole.OURS, body.messages.dropLast(1).last().role)
        val bar = body.composer!!
        assertTrue(bar.showsDictate && bar.showsType)
        assertEquals(1000, bar.maxChars)
        assertEquals("go-live", bar.tool("live")!!.actionId)
        assertEquals("send", bar.sendActionId)
        val fresh = checkPage(AssistantPages.thread(2, "fresh", null, false, true)) as PageBody.Conversation
        assertEquals("fresh", fresh.threadKey)
        assertTrue(fresh.composer!!.tools.isEmpty())
    }

    @Test fun rollingOffOldTurnsPreservesTheIdsUsedToReconcileSentBubbles() {
        val messages = List(42) { i -> AssistantThreadMessage(if (i % 2 == 0) "user" else "assistant",
            "message $i", false, null, (i / 2).toLong()) }
        fun ids(start: Int): List<String> {
            val entry = thread(1).copy(messages = messages.drop(start).take(40))
            val body = checkPage(AssistantPages.thread(1, entry.id, entry, false, true)) as PageBody.Conversation
            return body.messages.map { it.id }
        }
        assertEquals(ids(0).drop(2), ids(2).dropLast(2))
    }

    @Test fun liveUsesTypeBetweenMuteAndCameraAndKeepsEndLast() {
        val hud = LiveHud()
        hud.add(true, "first\n question")
        assertEquals("first question", hud.activity(status, null).wholeSecondary)
        hud.add(false, "Answer   " + "a".repeat(90))
        val card = hud.activity(status, null)
        assertEquals("Live · Listening", card.headline)
        assertEquals(60, card.wholeSecondary!!.length)
        assertEquals(listOf("pause", "camera", "stop"), card.actions.map { it.glyph })
        assertEquals("live-mute", card.defaultActionId)
        val muted = status.copy(state = LiveState.MUTED, cameraSeconds = 12)
        val mutedCard = hud.activity(muted, "B".repeat(80))
        assertEquals("live-unmute", mutedCard.defaultActionId)
        assertEquals(40, mutedCard.headline!!.length)
        val bar = (checkPage(hud.page(muted)) as PageBody.Conversation).composer!!
        assertFalse(bar.showsDictate)
        assertEquals("live-send", bar.sendActionId)
        assertEquals(listOf("Unmute", "Vision off", "End"), bar.tools.map { it.label })
        assertEquals(listOf("live-unmute", "live-vision-off", "live-end"), bar.tools.map { it.actionId })
        assertEquals(listOf(ComposerSlot.Tool("audio"), ComposerSlot.Type, ComposerSlot.Tool("camera"),
            ComposerSlot.Tool("end")), bar.slots().filterNot { it == ComposerSlot.Send })
        val unmuted = (checkPage(hud.page(status)) as PageBody.Conversation).composer!!
        assertEquals(bar.slots(), unmuted.slots())
        assertEquals(listOf("live-mute", "live-vision", "live-end"), unmuted.tools.map { it.actionId })
        assertNull((checkPage(hud.page(status, supportsTools = false)) as PageBody.Conversation).composer)
        val ended = checkPage(hud.page(null)) as PageBody.Conversation
        assertEquals(2, ended.messages.size)
        assertNull(ended.composer)
    }

    @Test fun taskReportRemainsWholeAndOnlyRunningTasksOfferStop() {
        val report = "a".repeat(4095) + "😀" + "漢".repeat(11000)
        val finished = task.copy(status = AgentTaskStatus.COMPLETED, report = report, summary = "Done", unread = true)
        val body = checkPage(AssistantPages.task(2, finished)) as PageBody.Document
        assertTrue(body.segments.all { it.text.length <= 4096 })
        assertEquals(report, body.segments.drop(2).joinToString("") { it.text })
        assertTrue(body.items.isEmpty())
        assertEquals(PageTarget.Action("task-stop:work"), checkPage(AssistantPages.task(3, task)).items.single().target)
        assertEquals(PageTarget.Page("assistant:task:work"), checkPage(AssistantPages.tasks(4, listOf(finished))).items.single().target)
        assertEquals("No background tasks", (AssistantPages.tasks(5, emptyList()).body as PageBody.SelectableList).emptyText)
    }

    @Test fun coldLoadAndDeletionRefreshOnlyOpenPagesAndSuppressionFollowsVisibility() {
        val pages = AssistantPageState<String> { 0 }
        val key = AssistantPageState.Key(1, 1, "assistant:thread:id-1")
        val frame = pages.open(key, "old", false)
        val sent = mutableListOf<String>()
        val snapshot = AssistantPageState.Snapshot(listOf(thread(1)), emptyList(), true, VoiceMode.TAP)
        pages.visibility(key, 500)
        pages.loaded(snapshot) { sent += it.request }
        assertEquals(listOf("old"), sent)
        assertTrue(pages.reading("id-1"))
        pages.append("id-1", "Follow-up", at = 2)
        assertEquals(listOf("Answer 1", "Follow-up"), frame.local!!.messages.map { it.text })
        val other = AssistantPageState.Key(1, 2, AssistantPages.TASKS)
        pages.open(other, "tasks", false)
        pages.visibility(other, 500)
        assertFalse(pages.reading("id-1"))
        pages.loaded(snapshot.copy(tasks = listOf(task))) { sent += it.request }
        assertEquals(listOf("old", "tasks"), sent)
        assertNotNull(frame.local)
        pages.visibility(key, 500)
        pages.loaded(snapshot.copy(threads = emptyList())) { sent += it.request }
        assertEquals(listOf("old", "tasks", "old"), sent)
        assertNull(frame.local)
        pages.close(key)
        assertFalse(pages.reading("id-1"))
    }

    @Test fun draftIdSurvivesBackUntilSendAndUnsavedTurnsStayInTheirFrame() {
        val pages = AssistantPageState<String> { 0 }
        val key = AssistantPageState.Key(1, 2, AssistantPages.NEW)
        val id = pages.open(key, "a", false).threadId!!
        pages.close(key)
        val frame = pages.open(key, "b", false)
        assertEquals(id, frame.threadId)
        pages.append(id, "question", at = 1)
        assertEquals("question", frame.local!!.messages.single().text)
        pages.append(id, "question", "answer", 2)
        assertEquals(listOf("question", "answer"), frame.local!!.messages.map { it.text })
        assertNull(pages.thread(id))
        pages.close(key)
        val next = pages.open(key, "c", false)
        assertNotEquals(id, next.threadId)
        assertNull(next.local)
    }
}
