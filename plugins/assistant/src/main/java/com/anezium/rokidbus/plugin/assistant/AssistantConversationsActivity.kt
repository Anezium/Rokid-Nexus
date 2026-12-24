package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.NexusUi

/** Every conversation kept on this phone, newest first. */
class AssistantConversationsActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val threadStore by lazy { AssistantThreadStore(applicationContext) }
    private lateinit var listSlot: LinearLayout
    private lateinit var privacy: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        listSlot = AssistantPhoneUi.slot(this)
        privacy = AssistantPhoneUi.hint(this, "")
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Conversations"),
            AssistantPhoneUi.column(this).apply {
                addView(privacy, NexusUi.block())
                addView(listSlot, NexusUi.block())
            },
        )
    }

    override fun onResume() {
        super.onResume()
        privacy.text = if (authStore.keepPhotosInConversations()) {
            "Saved on this phone only, photos included. Delete a conversation to erase them."
        } else {
            "Saved on this phone only. Photos are not kept."
        }
        load()
    }

    /** The store is a file read; never let it land on the frame that is drawing. */
    private fun load() {
        Thread {
            val threads = runCatching { threadStore.threads() }.getOrDefault(emptyList())
            runOnUiThread {
                if (!isFinishing && !isDestroyed) show(threads)
            }
        }.start()
    }

    private fun show(threads: List<AssistantThread>) {
        listSlot.removeAllViews()
        if (threads.isEmpty()) {
            listSlot.addView(
                AssistantPhoneUi.group(
                    this,
                    AssistantPhoneUi.row(this, "No conversations yet", "Ask the glasses something and it shows up here"),
                ),
                NexusUi.block(),
            )
            return
        }
        val rows = threads.map { thread ->
            AssistantPhoneUi.navRow(this, thread.title, threadSummary(thread)) {
                startActivity(AssistantConversationActivity.intent(this, thread.id))
            }
        }
        listSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray()), NexusUi.block())
        listSlot.addView(
            LinearLayout(this).apply {
                addView(AssistantPhoneUi.errorButton(context, "Delete all conversations") { confirmDeleteAll(threads.size) })
            },
            NexusUi.block(),
        )
    }

    private fun confirmDeleteAll(count: Int) {
        val what = if (count == 1) "The only conversation is" else "All $count conversations are"
        AssistantPhoneUi.confirm(
            this,
            title = "Delete all conversations",
            body = "$what removed from this phone. This cannot be undone.",
            action = "Delete all",
        ) {
            Thread {
                runCatching { threadStore.deleteAll() }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "Conversations deleted.", Toast.LENGTH_SHORT).show()
                    load()
                }
            }.start()
        }
    }
}

internal fun threadSummary(thread: AssistantThread, nowMs: Long = System.currentTimeMillis()): String {
    val questions = thread.messages.count { it.role == "user" }
    val photos = thread.messages.count { it.hadPhoto }
    return listOfNotNull(
        relativeAge(thread.updatedAtMs, nowMs).replaceFirstChar(Char::uppercaseChar),
        "$questions questions".takeIf { questions > 1 },
        when (photos) {
            0 -> null
            1 -> "1 photo"
            else -> "$photos photos"
        },
    ).joinToString(", ")
}
