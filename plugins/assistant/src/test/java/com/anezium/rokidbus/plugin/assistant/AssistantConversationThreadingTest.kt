package com.anezium.rokidbus.plugin.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantConversationThreadingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun enabledSecondRequestCarriesFirstCompletedTurn() {
        val store = AssistantThreadStore(temporaryFolder.root) { 1_000L }
        val threading = AssistantConversationThreading(store)
        val firstRequest = threading.prepare(keepConversation = true, idleWindowMinutes = 10)
        assertTrue(firstRequest.history.isEmpty())
        val conversationId = firstRequest.threadId
        assertTrue(!conversationId.isNullOrBlank())

        threading.recordCompletedTurn(
            context = firstRequest,
            userText = "Paris",
            assistantText = "Paris is in France.",
            hadPhoto = false,
        )

        val secondRequest = threading.prepare(keepConversation = true, idleWindowMinutes = 10)
        assertEquals(conversationId, secondRequest.threadId)
        assertEquals(conversationId, store.threads().single().id)
        assertEquals(
            listOf("user", "assistant"),
            secondRequest.history.map(ChatMessage::role),
        )
        assertEquals(
            listOf("Paris", "Paris is in France."),
            secondRequest.history.map(ChatMessage::content),
        )
    }

    @Test
    fun disabledConversationHasNoHistoryAndRecordsNothing() {
        val store = AssistantThreadStore(temporaryFolder.root) { 1_000L }
        val threading = AssistantConversationThreading(store)
        val enabled = threading.prepare(keepConversation = true, idleWindowMinutes = 10)
        threading.recordCompletedTurn(enabled, "First", "Stored", hadPhoto = false)
        val storedMessages = store.threads().single().messages

        val disabled = threading.prepare(keepConversation = false, idleWindowMinutes = 10)
        assertTrue(disabled.history.isEmpty())
        threading.recordCompletedTurn(disabled, "Second", "Must not be stored", hadPhoto = false)

        assertEquals(storedMessages, store.threads().single().messages)
    }

    @Test
    fun explicitThreadBypassesRecencyAndIdleWindowAndNewIdsNeverReplayTheActiveThread() {
        val store = AssistantThreadStore(temporaryFolder.root)
        val threading = AssistantConversationThreading(store)
        var changes = 0
        val unsubscribe = AssistantThreadStore(temporaryFolder.root).addListener { changes++ }
        val older = store.appendTurn(null, "Old", "First", false)
        val active = store.appendTurn(null, "New", "Second", false)
        val selected = threading.selectedThread(older, 0)!!
        assertEquals(older, selected.id)
        assertTrue(liveInstructions("", selected.messages).contains("First"))
        assertTrue(!liveInstructions("", selected.messages).contains("Second"))
        val turn = threading.prepare(true, 0, older)
        assertEquals(older, turn.threadId)
        assertEquals(listOf("Old", "First"), turn.history.map { it.content })
        threading.recordCompletedTurn(turn, "Again", "Third", false)
        assertEquals(4, store.thread(older)?.messages?.size)
        assertEquals(2, store.thread(active)?.messages?.size)
        val newId = store.newThreadId()
        assertEquals(null, threading.selectedThread(newId, 10))
        val fresh = threading.prepare(true, 10, newId)
        assertEquals(newId, fresh.threadId)
        assertTrue(fresh.history.isEmpty())
        val disabled = threading.prepare(false, 10, older)
        assertTrue(disabled.history.isEmpty())
        threading.recordCompletedTurn(disabled, "Private", "Never store", false)
        store.deleteThread(older)
        unsubscribe()
        store.deleteAll()
        assertEquals(4, changes)
    }

    @Test
    fun failedTurnRecordsNothing() {
        val store = AssistantThreadStore(temporaryFolder.root) { 1_000L }
        val threading = AssistantConversationThreading(store)
        val request = threading.prepare(keepConversation = true, idleWindowMinutes = 10)

        threading.recordCompletedTurn(
            context = request,
            userText = "Will fail",
            assistantText = null,
            hadPhoto = false,
        )

        assertTrue(store.threads().isEmpty())
    }

    @Test
    fun replayAttachesOnlyTheTwoMostRecentReadablePhotos() {
        var now = 1_000L
        val store = AssistantThreadStore(temporaryFolder.root) { now }
        val threading = AssistantConversationThreading(store)
        repeat(3) { index ->
            val context = threading.prepare(keepConversation = true, idleWindowMinutes = 10)
            threading.recordCompletedTurn(
                context = context,
                userText = "Photo $index",
                assistantText = "Answer $index",
                hadPhoto = true,
                photoJpeg = byteArrayOf((index + 1).toByte()),
            )
            now += 1L
        }

        val history = threading.prepare(
            keepConversation = true,
            idleWindowMinutes = 10,
        ).history
        val userHistory = history.filter { message -> message.role == "user" }
        assertEquals(2, MAX_REPLAYED_THREAD_PHOTOS)
        assertTrue(userHistory[0].photos.single().isOmittedHistoryPhoto())
        assertEquals(
            listOf(0, 1, 1),
            userHistory.map { message ->
                message.photos.count { photo -> !photo.isOmittedHistoryPhoto() }
            },
        )

        val input = ChatRequest(userText = "What colour was it?", history = history)
            .toCodexResponsesInput()
        val imageUrls = buildList {
            for (messageIndex in 0 until input.length()) {
                val content = input.getJSONObject(messageIndex).getJSONArray("content")
                for (contentIndex in 0 until content.length()) {
                    val item = content.getJSONObject(contentIndex)
                    if (item.optString("type") == "input_image") {
                        add(item.getString("image_url"))
                    }
                }
            }
        }

        assertEquals(
            listOf(
                "data:image/jpeg;base64,Ag==",
                "data:image/jpeg;base64,Aw==",
            ),
            imageUrls,
        )
        val oldestPhotoContent = input.getJSONObject(0).getJSONArray("content")
        assertEquals(
            "Photo 0\n[photo]",
            oldestPhotoContent.getJSONObject(0).getString("text"),
        )
        assertEquals(1, oldestPhotoContent.length())
    }
}
