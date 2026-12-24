package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.NexusUi

/** One saved conversation, question by question, with the photos that were kept. */
class AssistantConversationActivity : Activity() {
    private val threadStore by lazy { AssistantThreadStore(applicationContext) }
    private lateinit var transcript: LinearLayout
    private var thread: AssistantThread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        transcript = AssistantPhoneUi.slot(this)
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Conversation"),
            AssistantPhoneUi.column(this).apply { addView(transcript, NexusUi.block()) },
            AssistantPhoneUi.bar(
                this,
                NexusUi.outlinePillButton(this, "Delete").apply {
                    NexusUi.stylePillAsDanger(context, this)
                    setOnClickListener { confirmDelete() }
                },
            ),
        )
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getStringExtra(EXTRA_THREAD_ID).orEmpty()
        Thread {
            val loaded = runCatching { threadStore.thread(id) }.getOrNull()
            runOnUiThread {
                when {
                    isFinishing || isDestroyed -> Unit
                    loaded == null -> finish()
                    // Coming back to the same text must not throw away the reading position.
                    loaded != thread -> show(loaded)
                }
            }
        }.start()
    }

    private fun show(loaded: AssistantThread) {
        thread = loaded
        transcript.removeAllViews()
        transcript.addView(
            AssistantPhoneUi.hint(this, threadSummary(loaded)).apply { setTextColor(NexusUi.INK3) },
            NexusUi.block(),
        )
        loaded.messages.forEach { message ->
            transcript.addView(
                if (message.role == "user") question(message) else answer(message.text),
                NexusUi.block(),
            )
        }
    }

    private fun question(message: AssistantThreadMessage): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, NexusUi.dp(context, 14), 0, 0)
        val words = message.text.ifBlank { if (message.hadPhoto) "Photo" else "" }
        addView(
            text(words, 17f, NexusUi.INK).apply { typeface = AssistantPhoneUi.medium },
            NexusUi.block(),
        )
        val path = message.photoPath
        when {
            path != null -> addView(photo(path))
            message.hadPhoto -> addView(NexusUi.cardBody(context, "With a photo, not kept"), NexusUi.block())
        }
    }

    private fun answer(value: String): TextView = text(plainReportText(value), 15f, NexusUi.INK2)

    private fun text(value: String, size: Float, color: Int): TextView = NexusUi.cardBody(this, value).apply {
        textSize = size
        setTextColor(color)
        setLineSpacing(NexusUi.dp(context, 4).toFloat(), 1f)
        setTextIsSelectable(true)
    }

    /**
     * The photo behind a turn, decoded off the UI thread into a slot of fixed height so the
     * transcript does not jump as the images land. A photo that has since been erased simply
     * leaves no slot.
     */
    private fun photo(path: String): FrameLayout {
        val slot = FrameLayout(this).apply {
            clipToOutline = true
            background = NexusUi.bordered(context, NexusUi.PANEL, NexusUi.LINE2, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, NexusUi.dp(context, 200))
                .apply { topMargin = NexusUi.dp(context, 10) }
        }
        Thread {
            val bitmap = runCatching {
                threadStore.photoBytes(path)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (bitmap == null) {
                    slot.visibility = View.GONE
                    return@runOnUiThread
                }
                slot.addView(
                    ImageView(this).apply {
                        setImageBitmap(bitmap)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        contentDescription = "Photo sent with this question"
                    },
                )
            }
        }.start()
        return slot
    }

    private fun confirmDelete() {
        val current = thread ?: return
        AssistantPhoneUi.confirm(
            this,
            title = "Delete this conversation",
            body = "“${current.title}” is removed from this phone. This cannot be undone.",
            action = "Delete",
        ) {
            Thread {
                runCatching { threadStore.deleteThread(current.id) }
                runOnUiThread {
                    Toast.makeText(applicationContext, "Conversation deleted.", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }.start()
        }
    }

    internal companion object {
        private const val EXTRA_THREAD_ID = "thread_id"

        fun intent(context: Context, threadId: String): Intent =
            Intent(context, AssistantConversationActivity::class.java).putExtra(EXTRA_THREAD_ID, threadId)
    }
}
