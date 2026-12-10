package com.anezium.rokidbus.plugin.kakaotalk

import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.shared.ComposerSlot
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageTarget
import org.junit.Assert.*
import org.junit.Test

class KakaoPagesTest {
    private val chat = KakaoChat("9007199254740993", "Nexus test group", true, "bounded", listOf(
        KakaoMessage("1", "안녕하세요", false, "Minji"),
        KakaoMessage("2", "Hello", true, null),
    ))

    @Test fun listUsesOpaqueTargetsAndNeverExposesRoomIds() {
        val root = KakaoPages.render(KakaoPages.ROOT, 7, KakaoSnapshot(KakaoStatus.READY, listOf(chat)), true)
        val rows = (root.body as PageBody.SelectableList).items
        val target = rows.single().target as PageTarget.Page
        assertEquals(KakaoPages.pageId(chat), target.pageId)
        assertFalse(target.pageId.contains(chat.id))
        assertEquals("Group", rows.single().sub)
        assertNotEquals(target.pageId, KakaoPages.pageId(chat.copy(id = "9007199254740992")))
    }

    @Test fun groupUsesSharedComposerAndSenderLabels() {
        val page = KakaoPages.render(KakaoPages.pageId(chat), 8, KakaoSnapshot(KakaoStatus.READY, listOf(chat)), true)
        val body = page.body as PageBody.Conversation
        assertEquals(listOf(ConversationRole.RECEIVED, ConversationRole.OURS), body.messages.map { it.role })
        assertEquals("Minji", body.messages.first().sender)
        assertEquals("Nexus test group", body.composer?.recipient)
        assertEquals(listOf(ComposerSlot.Dictate, ComposerSlot.Type, ComposerSlot.Send), body.composer?.slots())
        assertEquals(NexusActionType.ComposeSend, page.actions.single().typed)
        assertTrue(body.composer?.replyable == true)
    }

    @Test fun staleConnectionKeepsMessagesButWithholdsReply() {
        val page = KakaoPages.render(KakaoPages.pageId(chat), 9, KakaoSnapshot(KakaoStatus.OFFLINE, listOf(chat)), true)
        val body = page.body as PageBody.Conversation
        assertEquals(2, body.messages.size)
        assertFalse(body.composer!!.replyable)
        assertNotNull(body.caption)
    }

    @Test fun olderHubsGetNoComposer() {
        val page = KakaoPages.render(KakaoPages.pageId(chat), 1, KakaoSnapshot(KakaoStatus.READY, listOf(chat)), false)
        assertTrue(page.body is PageBody.Summary)
        assertTrue(page.actions.isEmpty())
    }

    @Test fun unknownRoomCannotResolveToAnotherRecipient() {
        val missing = KakaoPages.pageId(chat.copy(id = "3"))
        val snapshot = KakaoSnapshot(KakaoStatus.READY, listOf(chat))
        assertNull(KakaoPages.chat(missing, snapshot))
        assertTrue(KakaoPages.render(missing, 1, snapshot, true).actions.isEmpty())
    }

    @Test fun queueTimeoutNeverDispatches() {
        val dispatch = KakaoDispatch()
        assertEquals("not_sent", dispatch.await(0))
        assertFalse(dispatch.start())
    }

    @Test fun budgetExpiryAfterDispatchIsNeverReportedAsNotSent() {
        val dispatch = KakaoDispatch()
        assertTrue(dispatch.start())
        assertFalse(dispatch.start())
        assertEquals("unconfirmed", dispatch.await(0))
    }

    @Test fun acceptedSendKeepsItsOutcome() {
        val dispatch = KakaoDispatch()
        assertTrue(dispatch.start())
        dispatch.finish("sent")
        assertEquals("sent", dispatch.await(0))
    }
}
