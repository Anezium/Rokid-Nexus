package com.anezium.rokidbus.plugin.kakaotalk

import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageActionSpec
import com.anezium.rokidbus.shared.ComposerSlot
import com.anezium.rokidbus.shared.ConversationComposer
import com.anezium.rokidbus.shared.ConversationMessage
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageRow
import com.anezium.rokidbus.shared.PageSurfaceContract
import com.anezium.rokidbus.shared.PageTarget
import com.anezium.rokidbus.shared.PageTemplateContract
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal enum class KakaoStatus(val caption: String) {
    CONNECTING("Connecting to KakaoTalk…"),
    UNLINKED("Link a KakaoTalk test account in Nexus on the phone"),
    READY("No recent conversations"),
    SIGNED_OUT("KakaoTalk signed Nexus out · forget and link again on the phone"),
    OFFLINE("KakaoTalk disconnected · reopen to reconnect"),
}

internal data class KakaoMessage(val id: String, val text: String, val mine: Boolean, val author: String?)
internal data class KakaoChat(val id: String, val title: String, val group: Boolean, val history: String, val messages: List<KakaoMessage>)
internal data class KakaoSnapshot(val status: KakaoStatus = KakaoStatus.CONNECTING, val chats: List<KakaoChat> = emptyList()) {
    companion object {
        fun read(raw: String): KakaoSnapshot {
            val root = JSONObject(raw)
            val state = if (root.optBoolean("ready")) KakaoStatus.READY else KakaoStatus.OFFLINE
            return KakaoSnapshot(state, root.optJSONArray("chats").objects(48).mapNotNull { chat ->
                val id = chat.optString("id").takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true } ?: return@mapNotNull null
                val title = chat.optString("title").take(160).ifBlank { "KakaoTalk conversation" }
                val history = chat.optJSONArray("messages").objects(24).mapNotNull messages@ { message ->
                    val log = message.optString("id").take(96).takeIf { it.isNotBlank() } ?: return@messages null
                    KakaoMessage(log, message.optString("text"), message.optBoolean("mine"),
                        message.optString("author").takeIf { it.isNotBlank() })
                }
                KakaoChat(id, title, chat.optBoolean("group"), chat.optString("history"), history)
            }.distinctBy { it.id })
        }

        private fun JSONArray?.objects(cap: Int): List<JSONObject> =
            if (this == null) emptyList() else (0 until minOf(cap, length())).mapNotNull(::optJSONObject)
    }
}

internal object KakaoPages {
    const val ROOT = "kakaotalk-messages:main"
    const val SEND = "send"
    const val MAX_REPLY_CHARS = 1000
    private const val PREFIX = "kakaotalk-messages:chat:"

    fun key(chat: KakaoChat): String = MessageDigest.getInstance("SHA-256")
        .digest(chat.id.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }

    fun pageId(chat: KakaoChat) = PREFIX + key(chat)
    fun chat(pageId: String, snapshot: KakaoSnapshot): KakaoChat? =
        if (pageId.startsWith(PREFIX)) snapshot.chats.firstOrNull { pageId(it) == pageId } else null

    fun render(page: String, revision: Long, snapshot: KakaoSnapshot, interactive: Boolean): NexusPage.Content {
        if (page == ROOT) {
            val rows = snapshot.chats.take(PageTemplateContract.MAX_ITEMS).map { chat ->
                PageRow(key(chat), clip(chat.title, PageTemplateContract.MAX_LABEL_CHARS),
                    sub = if (chat.group) "Group" else null, target = PageTarget.Page(pageId(chat)))
            }
            return NexusPage.Content(revision, "KakaoTalk", PageBody.SelectableList(rows, emptyText = snapshot.status.caption), live = true)
        }
        val chat = chat(page, snapshot) ?: return NexusPage.Content(revision, "KakaoTalk",
            PageBody.Summary(text = if (snapshot.status == KakaoStatus.READY) "Conversation unavailable" else snapshot.status.caption),
            live = true)
        if (!interactive) return NexusPage.Content(revision, "KakaoTalk", PageBody.Summary(text = "Update both Nexus hubs to read and reply"))
        val ready = snapshot.status == KakaoStatus.READY
        val title = clip(chat.title, PageSurfaceContract.MAX_TITLE_CHARS)
        val caption = when {
            !ready -> snapshot.status.caption
            chat.history == "unloaded" -> "Loading available messages…"
            chat.history == "limited" -> "Earlier messages may only be available in KakaoTalk"
            else -> null
        }
        return NexusPage.Content(revision, title, PageBody.Conversation(
            threadKey = key(chat),
            messages = history(chat),
            caption = caption,
            composer = ConversationComposer(
                recipient = clip(chat.title, PageTemplateContract.MAX_RECIPIENT_CHARS),
                sendActionId = SEND,
                maxChars = minOf(MAX_REPLY_CHARS, PageSurfaceContract.MAX_COMPOSE_TEXT_CHARS),
                replyable = ready,
                unavailableText = "KakaoTalk disconnected".takeUnless { ready },
                unavailableSub = "Reopen KakaoTalk Messages or check the linked account".takeUnless { ready },
                layout = listOf(ComposerSlot.Dictate, ComposerSlot.Type, ComposerSlot.Send),
            ),
        ), listOf(NexusPageActionSpec(SEND, "Send", typed = NexusActionType.ComposeSend)), live = true)
    }

    private fun history(chat: KakaoChat): List<ConversationMessage> {
        var budget = 48_000
        return chat.messages.asReversed().distinctBy { it.id }.take(PageTemplateContract.MAX_MESSAGES).mapNotNull { message ->
            val text = clip(message.text, PageTemplateContract.MAX_MESSAGE_TEXT_CHARS)
            val sender = message.author?.let { clip(it, PageTemplateContract.MAX_SENDER_CHARS) }
                ?.takeIf { chat.group && !message.mine }
            val cost = text.toByteArray(Charsets.UTF_8).size + text.sumOf { c ->
                when { c < ' ' -> 5; c == '"' || c == '\\' -> 1; else -> 0 }
            } + 800
            if (cost > budget) null else {
                budget -= cost
                ConversationMessage(message.id, if (message.mine) ConversationRole.OURS else ConversationRole.RECEIVED, text, sender)
            }
        }.asReversed()
    }

    private fun clip(value: String, limit: Int): String =
        if (value.length > limit && value[limit - 1].isHighSurrogate()) value.take(limit - 1) else value.take(limit)
}
