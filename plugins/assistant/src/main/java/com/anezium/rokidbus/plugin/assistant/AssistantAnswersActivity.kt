package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.anezium.rokidbus.client.ui.NexusUi

/** How the wearer asks, what an answer looks and sounds like, and how long a chat lasts. */
class AssistantAnswersActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val threadStore by lazy { AssistantThreadStore(applicationContext) }

    private lateinit var previewSlot: LinearLayout
    private lateinit var visual: AssistantPhoneUi.Segmented<AssistantVisualAnswers>
    private lateinit var speak: AssistantPhoneUi.SwitchRow
    private lateinit var input: AssistantPhoneUi.Segmented<AssistantInputMode>
    private lateinit var personaRow: AssistantPhoneUi.Row
    private lateinit var keep: AssistantPhoneUi.SwitchRow
    private lateinit var windowRow: AssistantPhoneUi.Row
    private lateinit var photos: AssistantPhoneUi.SwitchRow

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewSlot = AssistantPhoneUi.slot(this)
        visual = AssistantPhoneUi.Segmented(
            this,
            "Drawn answers",
            listOf(
                AssistantVisualAnswers.OFF to "Off",
                AssistantVisualAnswers.TEMPLATES to "Templates",
                AssistantVisualAnswers.FREE_PAGES to "Free pages",
            ),
            { mode ->
                when (mode) {
                    AssistantVisualAnswers.OFF -> "Every answer stays as text"
                    AssistantVisualAnswers.TEMPLATES -> "Forecasts, figures and steps use fixed layouts"
                    AssistantVisualAnswers.FREE_PAGES -> "The model draws the page itself. Some come out cut off"
                }
            },
        ) { mode ->
            authStore.setVisualAnswers(mode)
            render()
        }
        speak = switchRow("Speak answers", "You hear the answer as it appears", "Text on the glasses only") {
            authStore.setSpeakAnswers(it)
        }
        input = AssistantPhoneUi.Segmented(
            this,
            "Start with",
            listOf(
                AssistantInputMode.VOICE_ONLY to "Voice",
                AssistantInputMode.VOICE_AND_TYPE to "Voice + Type",
                AssistantInputMode.TYPE_FIRST to "Type",
            ),
            { mode ->
                when (mode) {
                    AssistantInputMode.VOICE_ONLY -> "Ask out loud, no keyboard"
                    AssistantInputMode.VOICE_AND_TYPE ->
                        "A Type button appears while it listens. You type on your phone, in Keyboard & remote"
                    AssistantInputMode.TYPE_FIRST ->
                        "Opens a text field, the mic stays off. You type on your phone, in Keyboard & remote"
                }
            },
        ) { mode ->
            authStore.setInputMode(mode)
            render()
        }
        personaRow = AssistantPhoneUi.navRow(this, "Personality", onClick = ::editPersona)
        personaRow.sub.maxLines = 2
        personaRow.sub.ellipsize = TextUtils.TruncateAt.END
        keep = switchRow(
            "Remember what was said",
            "Follow-up questions keep their context",
            "Every question starts over",
        ) { authStore.setKeepConversation(it) }
        windowRow = AssistantPhoneUi.navRow(this, "Start fresh after", onClick = ::chooseWindow)
        photos = switchRow(
            "Keep photos",
            "The assistant can look at them again",
            "Only a note that there was a photo",
        ) { on ->
            authStore.setKeepPhotosInConversations(on)
            // Turning this off is a promise the wearer expects kept now, not at the
            // next question: erase what is already on disk.
            if (!on) Thread { runCatching { threadStore.deleteAllPhotos() } }.start()
        }

        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Answers & voice"),
            AssistantPhoneUi.column(this).apply {
                addView(previewSlot, NexusUi.block())
                addView(AssistantPhoneUi.group(context, visual.view, speak.view), NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Asking"), NexusUi.block())
                addView(AssistantPhoneUi.group(context, input.view, personaRow), NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Conversation"), NexusUi.block())
                addView(AssistantPhoneUi.group(context, keep.view, windowRow, photos.view), NexusUi.block())
            },
        )
        render()
    }

    private fun switchRow(title: String, on: String, off: String, change: (Boolean) -> Unit) =
        AssistantPhoneUi.SwitchRow(this, title) { if (it) on else off }.onChange {
            change(it)
            render()
        }

    private fun render() {
        visual.render(authStore.visualAnswers())
        speak.render(authStore.speakAnswers())
        input.render(authStore.inputMode())
        personaRow.sub(personaSummary(authStore.customSystemPrompt()))
        keep.render(authStore.keepConversation())
        windowRow.value(idleWindowLabel(authStore.conversationIdleWindowMinutes()))
        windowRow.visibility = if (authStore.keepConversation()) View.VISIBLE else View.GONE
        photos.render(authStore.keepPhotosInConversations())
        renderPreview(authStore.visualAnswers())
    }

    private fun personaSummary(prompt: String): String =
        prompt.lineSequence().firstOrNull(String::isNotBlank)?.trim() ?: "Standard assistant"

    /** The same made-up forecast, the way each choice would put it on the glasses. */
    private fun renderPreview(mode: AssistantVisualAnswers) {
        val body = when (mode) {
            AssistantVisualAnswers.OFF ->
                AssistantPhoneUi.hudText(this, "Rain from 3 pm, 9 to 12 °C. Take a jacket: wind picks up in the evening.")
            AssistantVisualAnswers.TEMPLATES -> LinearLayout(this).apply {
                listOf("12h" to "11°", "15h" to "12°", "18h" to "10°", "21h" to "9°").zip(
                    listOf("cloud", "rain", "rain", "wind"),
                ).forEach { (point, sky) ->
                    addView(
                        LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            listOf(
                                AssistantPhoneUi.hudText(context, point.first, 12f, NexusUi.GREEN_DIM),
                                AssistantPhoneUi.hudText(context, point.second, 22f),
                                AssistantPhoneUi.hudText(context, sky, 12f),
                            ).forEach { addView(it.apply { gravity = Gravity.CENTER_HORIZONTAL }, NexusUi.block()) }
                        },
                        AssistantPhoneUi.weighted(),
                    )
                }
            }
            AssistantVisualAnswers.FREE_PAGES -> LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(AssistantPhoneUi.hudText(context, "12° then rain", 26f))
                addView(AssistantPhoneUi.hudText(context, "Jacket today. Wind after 9 pm."))
            }
        }
        // One height for the three, so choosing does not move the controls underneath.
        body.minimumHeight = NexusUi.dp(this, 78)
        previewSlot.removeAllViews()
        previewSlot.addView(
            AssistantPhoneUi.hudCard(this, "Assistant", null, body).apply {
                contentDescription = "Example of an answer on the glasses"
            },
            NexusUi.block(),
        )
    }

    private fun editPersona() {
        AssistantPhoneUi.edit(
            this,
            title = "Personality",
            body = "A persona, a tone, rules to follow. Leave it empty for the standard assistant.",
            placeholder = "You are…",
            value = authStore.customSystemPrompt(),
            maxChars = CodexAuthStore.MAX_CUSTOM_SYSTEM_PROMPT_CHARS,
        ) { text ->
            authStore.setCustomSystemPrompt(text)
            render()
            null
        }
    }

    private fun chooseWindow() {
        AssistantPhoneUi.choose(
            this,
            "Start fresh after",
            CodexAuthStore.SUPPORTED_IDLE_WINDOW_MINUTES.map { it to idleWindowLabel(it) },
            authStore.conversationIdleWindowMinutes(),
        ) { minutes ->
            authStore.setConversationIdleWindowMinutes(minutes)
            render()
        }
    }
}
