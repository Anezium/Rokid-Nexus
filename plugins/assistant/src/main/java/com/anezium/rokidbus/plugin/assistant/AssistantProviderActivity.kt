package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Who answers: the provider in use with everything it needs, then the others to switch to.
 *
 * Everything the chosen provider needs lives in one slot rebuilt on selection, so no section
 * ever has to juggle another provider's visibility.
 */
class AssistantProviderActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val hermesCapabilitiesClient by lazy { HermesCapabilitiesClient() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var modelRefreshJob: Job? = null
    private var hermesProbeGeneration = 0L

    private lateinit var page: ScrollView
    private lateinit var currentSlot: LinearLayout
    private lateinit var othersSlot: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentSlot = AssistantPhoneUi.slot(this)
        othersSlot = AssistantPhoneUi.slot(this)
        page = AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "AI provider"),
            AssistantPhoneUi.column(this).apply {
                addView(currentSlot, NexusUi.block())
                addView(AssistantPhoneUi.label(context, "Use another provider"), NexusUi.block())
                addView(othersSlot, NexusUi.block())
            },
        )
    }

    override fun onStart() {
        super.onStart()
        modelRefreshJob = scope.launch {
            while (isActive) {
                ModelCatalogs.refreshConfigured(applicationContext, authStore)
                renderCurrent()
                delay(ModelCatalogRepository.REFRESH_INTERVAL_MS)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The ChatGPT flow leaves for the browser and comes back through its own
        // activity, so provider state is only ever trustworthy on resume.
        render()
        maybeDetectHermes(ProviderCatalog.custom)
    }

    override fun onStop() {
        modelRefreshJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        renderCurrent()
        renderOthers()
    }

    // --------------------------------------------------------- current provider

    private fun renderCurrent() {
        currentSlot.removeAllViews()
        val id = AssistantProviders.selected(authStore)
        if (AssistantProviders.isChatGpt(id)) renderChatGpt() else renderApi(ProviderCatalog.requirePreset(id))
    }

    private fun renderChatGpt() {
        val tokens = authStore.oauthTokens()
        if (tokens == null) {
            add(AssistantPhoneUi.group(this, statusRow("ChatGPT", "Sign in to start asking questions", ready = false)))
            add(
                NexusUi.pillButton(this, "Sign in with ChatGPT").apply { setOnClickListener { signIn() } },
            )
            return
        }
        val plan = tokens.planType?.trim()?.takeIf(String::isNotEmpty)?.replaceFirstChar(Char::uppercaseChar)
        // Without an email the stored label is only "ChatGPT <plan>", which the row already says.
        val account = authStore.accountLabel()?.takeUnless { it.startsWith("ChatGPT", ignoreCase = true) } ?: "Signed in"
        add(
            AssistantPhoneUi.group(this,
                *listOfNotNull(
                    statusRow("ChatGPT", if (plan == null) account else "$account, $plan plan", ready = true),
                    chatGptWarning()?.let { message ->
                        AssistantPhoneUi.block(
                            this,
                            null,
                            NexusUi.cardBody(this, message.trim()).apply { setTextColor(NexusUi.AMBER) },
                        )
                    },
                    modelRow(CodexAuthStore.CHATGPT_PROVIDER_ID),
                    effortView(CodexAuthStore.CHATGPT_PROVIDER_ID),
                ).toTypedArray(),
            ),
        )
        add(
            LinearLayout(this).apply {
                addView(NexusUi.textButton(context, "Sign in again").apply { setOnClickListener { signIn() } })
                addView(AssistantPhoneUi.errorButton(context, "Disconnect ChatGPT", ::confirmDisconnect))
            },
        )
    }

    private fun renderApi(preset: ProviderPreset) {
        val id = preset.id
        val ready = AssistantProviders.isReady(authStore, id)
        val hasKey = !authStore.providerApiKey(id).isNullOrBlank()
        val endpoint = authStore.providerBaseUrl(id)
        val hermes = id == ProviderCatalog.custom.id && authStore.providerBackend(id) == ProviderBackend.HERMES
        val caption = AssistantProviders.entries.first { it.id == id }.caption
        val name = AssistantProviders.title(id)
        val status = when {
            ready && hermes -> "Connected, Hermes server detected"
            // Nothing has answered with this key yet, so only say what is known.
            ready -> if (hasKey) "Key saved" else "Ready"
            hasKey -> "Add the endpoint to connect"
            else -> caption
        }
        add(
            AssistantPhoneUi.group(this,
                statusRow(name, status, ready),
                AssistantPhoneUi.navRow(
                    this,
                    "Endpoint",
                    value = endpointHost(endpoint) ?: "Not set",
                ) { editEndpoint(preset) },
                AssistantPhoneUi.navRow(this, "API key", value = if (hasKey) "Saved" else "Not set") { editKey(preset) },
            ),
        )
        if (!ready) {
            add(
                if (endpoint.isBlank()) {
                    NexusUi.pillButton(this, "Add endpoint").apply { setOnClickListener { editEndpoint(preset) } }
                } else {
                    NexusUi.pillButton(this, "Add API key").apply { setOnClickListener { editKey(preset) } }
                },
            )
        }
        add(
            AssistantPhoneUi.group(this,
                *listOfNotNull(modelRow(id), photosRow(id), effortView(id)).toTypedArray(),
            ),
        )
    }

    private fun add(view: View) = currentSlot.addView(view, NexusUi.block())

    private fun statusRow(name: String, sub: String, ready: Boolean): AssistantPhoneUi.Row =
        AssistantPhoneUi.row(this, name, sub)
            .trailing(AssistantPhoneUi.dot(this, if (ready) NexusUi.GREEN else NexusUi.AMBER), 8)

    private fun modelRow(id: String): AssistantPhoneUi.Row {
        val current = AssistantProviders.modelId(authStore, id)
        val cached = authStore.cachedModelCatalog(id)
        val gone = cached != null && current.isNotBlank() && cached.models.none { it.id == current }
        return AssistantPhoneUi.navRow(
            this,
            "Model",
            sub = if (gone) "Not in the provider's current list" else null,
            value = AssistantProviders.modelTitle(authStore, id),
        ) {
            showAssistantModelPicker(this, scope, authStore, id, current) { model ->
                if (model == null) return@showAssistantModelPicker
                if (AssistantProviders.isChatGpt(id)) {
                    authStore.setChatGptModel(model)
                } else {
                    authStore.setProviderModel(id, model)
                    authStore.clearProviderModelSupportsPhotosOverride(id)
                }
                renderCurrent()
            }
        }
    }

    /**
     * A model the catalog knows carries its own photo answer; only another one needs the
     * wearer to say whether it can see.
     */
    private fun photosRow(id: String): AssistantPhoneUi.Row? {
        val current = AssistantProviders.modelId(authStore, id)
        if (authStore.availableModels(id).any { it.id == current && it.vision != null }) return null
        val row = AssistantPhoneUi.SwitchRow(this, "Model can see photos") { on ->
            if (on) "Photos go with your question" else "Photos are left out"
        }
        row.render(authStore.providerModelSupportsPhotos(id))
        row.onChange { on ->
            authStore.setProviderModelSupportsPhotos(id, on)
            row.render(on)
        }
        return row.view
    }

    private fun effortView(id: String): LinearLayout? {
        val efforts = authStore.modelEfforts(id)
        if (efforts.isEmpty()) return null
        return if (AssistantProviders.isChatGpt(id)) {
            effortControl(
                this,
                efforts.map { it to effortLabel(it) },
                authStore.chatGptReasoningEffort(),
                ::effortHint,
                authStore::setChatGptReasoningEffort,
            )
        } else {
            effortControl(
                this,
                listOf("" to "Default") + efforts.map { it to effortLabel(it) },
                authStore.providerEffort(id),
                { if (it.isEmpty()) "The provider decides" else effortHint(it) },
            ) { authStore.setProviderEffort(id, it) }
        }
    }

    // ----------------------------------------------------------------- ChatGPT

    private fun signIn() = startActivity(CodexChatGptSignInActivity.createIntent(this))

    /** The exchange warning only matters while signed in but without a usable key. */
    private fun chatGptWarning(): String? {
        if (authStore.oauthTokens() == null) return null
        if (authStore.hasApiKey()) return null
        if (authStore.isConsumerChatGptAccount()) return null
        return authStore.apiKeyExchangeError()
    }

    private fun confirmDisconnect() {
        AssistantPhoneUi.confirm(
            this,
            title = "Disconnect ChatGPT",
            body = "The account, its key, its background tasks, and the synced memories are " +
                "removed from this phone. Keys you saved for other providers stay.",
            action = "Disconnect",
        ) {
            authStore.clearChatGptAuth()
            val taskStore = AgentTaskStore(applicationContext)
            Thread { runCatching { taskStore.purgeStaleChatGptTasks(authStore) } }.start()
            render()
            toast("Disconnected.")
        }
    }

    // ------------------------------------------------------------ API providers

    private fun editKey(preset: ProviderPreset) {
        val stored = authStore.providerApiKey(preset.id).orEmpty()
        AssistantPhoneUi.edit(
            this,
            title = "${preset.displayName} API key",
            body = "Stays encrypted on this phone.",
            placeholder = preset.keyHint.ifBlank { "Paste your key" },
            value = stored,
            field = AssistantPhoneUi.Field.SECRET,
            onForget = if (stored.isBlank()) null else ({ forgetKey(preset) }),
        ) { typed -> saveKey(preset, typed.trim()) }
    }

    private fun saveKey(preset: ProviderPreset, key: String): String? {
        if (key.isEmpty()) return "Paste a ${preset.displayName} API key first."
        val saved = runCatching {
            if (preset.id == ProviderCatalog.openAi.id) {
                // The legacy path keeps the account label and the Whisper fallback fed.
                authStore.saveApiKey(key, authStore.providerModel(preset.id))
            } else {
                authStore.saveProviderApiKey(preset.id, key)
            }
        }.isSuccess
        if (!saved) return "That key could not be saved."
        connectionChanged(preset)
        return null
    }

    private fun forgetKey(preset: ProviderPreset) {
        AssistantPhoneUi.confirm(
            this,
            title = "Forget this key",
            body = "The ${preset.displayName} key is removed from this phone. Assistant stops " +
                "answering through ${preset.displayName} until you paste it again.",
            action = "Forget",
        ) {
            authStore.clearProviderApiKey(preset.id)
            render()
            toast("Key removed.")
        }
    }

    private fun editEndpoint(preset: ProviderPreset) {
        AssistantPhoneUi.edit(
            this,
            title = "Endpoint",
            body = when {
                preset.backend == ProviderBackend.HERMES -> "The /v1 root of your Hermes API server."
                preset.defaultBaseUrl.isBlank() -> "The /v1 root of your OpenAI-compatible server."
                else -> "Only change this if your plan answers on a different server. Leave it empty for the standard one."
            },
            placeholder = preset.defaultBaseUrl.ifBlank { "https://your-server.example/v1" },
            value = authStore.providerBaseUrl(preset.id),
            field = AssistantPhoneUi.Field.URL,
        ) { typed ->
            val url = typed.trim()
            if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
                "An endpoint starts with https://"
            } else {
                authStore.setProviderBaseUrl(preset.id, url)
                connectionChanged(preset)
                null
            }
        }
    }

    private fun connectionChanged(preset: ProviderPreset) {
        render()
        scope.launch {
            ModelCatalogs.get(applicationContext).refresh(preset.id)
            renderCurrent()
        }
        maybeDetectHermes(preset, announce = true)
    }

    private fun endpointHost(url: String): String? =
        url.removePrefix("https://").removePrefix("http://").substringBefore('/').takeIf(String::isNotBlank)

    private fun maybeDetectHermes(preset: ProviderPreset, announce: Boolean = false) {
        if (
            preset.id != ProviderCatalog.custom.id ||
            AssistantProviders.selected(authStore) != preset.id ||
            authStore.providerDetectedBackend(preset.id) != null ||
            !AssistantProviders.isReady(authStore, preset.id)
        ) {
            return
        }
        val generation = ++hermesProbeGeneration
        val baseUrl = authStore.providerBaseUrl(preset.id)
        val apiKey = authStore.providerApiKey(preset.id).orEmpty()
        scope.launch {
            val backend = when (hermesCapabilitiesClient.discover(baseUrl, apiKey)) {
                is HermesDiscoveryResult.Detected -> ProviderBackend.HERMES
                HermesDiscoveryResult.NotHermes -> ProviderBackend.OPENAI_COMPAT
                HermesDiscoveryResult.Unavailable -> return@launch
            }
            if (generation != hermesProbeGeneration) return@launch
            authStore.setProviderDetectedBackend(preset.id, backend)
            render()
            if (announce && backend == ProviderBackend.HERMES) toast("Hermes server detected.")
        }
    }

    // --------------------------------------------------------- other providers

    private fun renderOthers() {
        val selected = AssistantProviders.selected(authStore)
        othersSlot.removeAllViews()
        val rows = AssistantProviders.entries.filter { it.id != selected }.map { entry ->
            val ready = AssistantProviders.isReady(authStore, entry.id)
            AssistantPhoneUi.navRow(this, entry.title, entry.caption) { select(entry.id) }
                .value(if (ready) "Ready" else "Set up", if (ready) NexusUi.GREEN else NexusUi.INK2)
        }
        othersSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray()), NexusUi.block())
    }

    private fun select(id: String) {
        hermesProbeGeneration += 1
        authStore.setSelectedProviderId(id)
        render()
        page.smoothScrollTo(0, 0)
        if (id == ProviderCatalog.custom.id) maybeDetectHermes(ProviderCatalog.custom)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

/**
 * Reasoning as a strip while its words fit one line, and as a list to choose from when the
 * model offers more levels or the wearer uses larger text.
 */
internal fun effortControl(
    activity: Activity,
    options: List<Pair<String, String>>,
    selected: String,
    hint: (String) -> String?,
    onPick: (String) -> Unit,
): LinearLayout {
    val fits = if (activity.resources.configuration.fontScale > 1.1f) 4 else 6
    if (options.size <= fits) {
        lateinit var strip: AssistantPhoneUi.Segmented<String>
        strip = AssistantPhoneUi.Segmented(activity, "Reasoning", options, hint) { effort ->
            onPick(effort)
            strip.render(effort)
        }
        strip.render(selected)
        return strip.view
    }
    lateinit var row: AssistantPhoneUi.Row
    var current = selected
    fun show() {
        row.value(options.firstOrNull { it.first == current }?.second).sub(hint(current))
    }
    row = AssistantPhoneUi.navRow(activity, "Reasoning") {
        AssistantPhoneUi.choose(activity, "Reasoning", options, current) { effort ->
            onPick(effort)
            current = effort
            show()
        }
    }
    show()
    return row
}
