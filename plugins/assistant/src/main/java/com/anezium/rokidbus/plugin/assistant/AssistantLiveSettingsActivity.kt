package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import com.anezium.rokidbus.client.ui.NexusUi

class AssistantLiveSettingsActivity : Activity() {
    private val store by lazy { CodexAuthStore(applicationContext) }
    private lateinit var mode: AssistantPhoneUi.Segmented<VoiceMode>
    private lateinit var engine: AssistantPhoneUi.Segmented<LiveEngine>
    private lateinit var vision: AssistantPhoneUi.SwitchRow
    private lateinit var key: AssistantPhoneUi.Row
    private lateinit var voice: AssistantPhoneUi.Row
    private lateinit var model: AssistantPhoneUi.Row

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = AssistantPhoneUi.Segmented(this, "Voice mode", listOf(VoiceMode.TAP to "Tap", VoiceMode.LIVE to "Live"),
            { if (it == VoiceMode.TAP) "Ask once by voice or keyboard" else "Opening Assistant starts a continuous conversation" },
        ) { store.voiceMode = it; render() }
        engine = AssistantPhoneUi.Segmented(this, "Realtime engine", LiveEngine.entries.map { it to it.title },
            { "Audio, recent conversation and requested images go to ${it.title}. API charges may apply." },
        ) { store.liveEngine = it; render() }
        key = AssistantPhoneUi.navRow(this, "API key", onClick = ::editKey)
        model = AssistantPhoneUi.navRow(this, "Live model", onClick = ::editModel)
        voice = AssistantPhoneUi.navRow(this, "Voice") {
            val current = store.liveEngine
            val options = listOf(null to "Default") + current.voices.map { it to it }
            AssistantPhoneUi.choose(this, "Voice", options, store.liveVoice(current)) {
                store.setLiveVoice(current, it)
                render()
            }
        }
        vision = AssistantPhoneUi.SwitchRow(this, "Vision") {
            if (it) "On request · Photos and live video when supported" else "Off · No camera access in Live"
        }.onChange {
            store.liveVisionPolicy = if (it) LiveVisionPolicy.ON_REQUEST else LiveVisionPolicy.OFF
            if (!it) AssistantPluginService.liveCommand("live-blind")
            render()
        }

        AssistantPhoneUi.setPage(this, AssistantPhoneUi.backHeader(this, "Live voice"), AssistantPhoneUi.column(this).apply {
            addView(AssistantPhoneUi.group(context, mode.view, engine.view, key, model, voice), NexusUi.block())
            addView(AssistantPhoneUi.hint(context,
                "Full-duplex on earbuds · Half-duplex on glasses speakers. Without a verified private output, read replies on the glasses."),
                NexusUi.block())
            addView(AssistantPhoneUi.group(context, vision.view), NexusUi.block())
            addView(NexusUi.activityDisplaySettingsRow(context, "assistant"), NexusUi.block())
            addView(AssistantPhoneUi.hint(context,
                "Ask for one photo or tap Vision to watch for a minute. Older hubs show Photo instead. " +
                    "Vision off stops watching. Mute pauses voice only. Assistant does not save these images. " +
                    "Engine, model and voice changes apply next session."),
                NexusUi.block())
        })
        render()
    }

    private fun render() {
        mode.render(store.voiceMode)
        engine.render(store.liveEngine)
        key.sub(store.liveEngine.title + if (store.liveKey().isNullOrBlank()) " · Add key" else " · Saved")
        model.sub(store.liveModel)
        voice.sub(store.liveVoice() ?: "Default")
        vision.render(store.liveVisionPolicy == LiveVisionPolicy.ON_REQUEST)
    }

    private fun editKey() {
        val gemini = store.liveEngine == LiveEngine.GEMINI_LIVE
        val configured = !store.liveKey().isNullOrBlank()
        AssistantPhoneUi.edit(this, "${store.liveEngine.title} API key",
            if (gemini) "Encrypted on this phone." else "Shared with the OpenAI API provider and transcription. A ChatGPT sign-in does not include an API key.",
            "Paste your key", "", AssistantPhoneUi.Field.SECRET,
            onForget = if (!configured) null else ({
                val effect = if (gemini) "Gemini Live will need a new key."
                    else "This also removes the key used by the OpenAI API provider and transcription."
                AssistantPhoneUi.confirm(this, "Forget API key?", effect, "Forget") {
                    if (gemini) store.geminiLiveApiKey = null else store.clearProviderApiKey(ProviderCatalog.openAi.id)
                    render()
                }
            }),
        ) { input ->
            val value = input.trim()
            if (value.isBlank() || value.any { it.code !in 33..126 }) return@edit "Enter a valid API key."
            runCatching {
                if (gemini) store.geminiLiveApiKey = value else store.saveProviderApiKey(ProviderCatalog.openAi.id, value)
                render()
            }.exceptionOrNull()?.let { "Could not save this key." }
        }
    }

    private fun editModel() {
        AssistantPhoneUi.edit(this, "Live model", "Leave blank for the default model.",
            store.liveEngine.defaultModel, store.liveModel, maxChars = 128,
        ) { input ->
            store.liveModel = normalizedLiveModel(input)
                ?: return@edit "Use printable ASCII characters without spaces."
            render()
            null
        }
    }
}

internal fun normalizedLiveModel(input: String) = input.trim().takeIf(::validLiveModel)

internal fun validLiveModel(input: String) = input.length <= 128 && input.all { it in '!'..'~' }
