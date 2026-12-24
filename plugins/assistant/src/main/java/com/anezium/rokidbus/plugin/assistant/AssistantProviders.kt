package com.anezium.rokidbus.plugin.assistant

import android.content.Context
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** The providers in the order the phone lists them, and what each one still needs. */
internal object AssistantProviders {
    data class Entry(val id: String, val title: String, val caption: String)

    /**
     * ChatGPT leads because a plan needs no key, followed by named API services and
     * self-hosted Hermes. Custom stays last as the escape hatch for everything the
     * catalog does not name.
     */
    val entries = listOf(
        Entry(CodexAuthStore.CHATGPT_PROVIDER_ID, "ChatGPT", "Sign in with your ChatGPT plan"),
        Entry(ProviderCatalog.openAi.id, "OpenAI", "Pay-as-you-go API key"),
        Entry(ProviderCatalog.openRouter.id, "OpenRouter", "One key, many models"),
        Entry(ProviderCatalog.minimax.id, "MiniMax", "Coding Plan or API key"),
        Entry(ProviderCatalog.deepSeek.id, "DeepSeek", "Chat and Reasoner models"),
        Entry(ProviderCatalog.zai.id, "GLM (Z.ai)", "Zhipu's GLM models"),
        Entry(ProviderCatalog.hermes.id, "Hermes", "Your Hermes API server"),
        Entry(ProviderCatalog.custom.id, "Custom", "Any OpenAI-compatible server"),
    )

    fun isChatGpt(id: String): Boolean = id == CodexAuthStore.CHATGPT_PROVIDER_ID

    fun title(id: String): String = entries.firstOrNull { it.id == id }?.title ?: id

    fun selected(store: CodexAuthStore): String =
        store.selectedProviderId() ?: when (store.authMode()) {
            CodexAuthStore.AUTH_MODE_CHATGPT -> CodexAuthStore.CHATGPT_PROVIDER_ID
            else -> ProviderCatalog.openAi.id
        }

    fun isReady(store: CodexAuthStore, id: String): Boolean =
        if (isChatGpt(id)) {
            store.oauthTokens() != null
        } else {
            val preset = ProviderCatalog.requirePreset(id)
            !store.providerApiKey(id).isNullOrBlank() &&
                (preset.defaultBaseUrl.isNotBlank() || store.providerBaseUrl(id).isNotBlank())
        }

    fun modelId(store: CodexAuthStore, id: String): String =
        if (isChatGpt(id)) store.chatGptModel() else store.providerModel(id)

    fun modelTitle(store: CodexAuthStore, id: String, modelId: String = modelId(store, id)): String =
        store.availableModels(id).firstOrNull { it.id == modelId }?.title ?: modelId.ifBlank { "No model" }
}

/** One repository for every settings page, so its retry pause holds across them. */
internal object ModelCatalogs {
    @Volatile private var instance: ModelCatalogRepository? = null

    fun get(context: Context): ModelCatalogRepository = instance ?: synchronized(this) {
        instance ?: context.applicationContext.let { app ->
            ModelCatalogRepository(
                CodexAuthStore(app),
                refreshChatGpt = { CodexChatGptOAuth.refreshStoredTokens(app) },
            )
        }.also { instance = it }
    }

    /** Checks every connected provider whose saved list is older than six hours. */
    suspend fun refreshConfigured(context: Context, store: CodexAuthStore) = coroutineScope {
        AssistantProviders.entries.filter { AssistantProviders.isReady(store, it.id) }
            .forEach { entry -> launch { get(context).refresh(entry.id) } }
    }
}

internal fun effortHint(effort: String): String? = when (effort) {
    "none" -> "Answers at once"
    "low" -> "Fast, right for most questions"
    "medium" -> "Slower, better on multi-step questions"
    "high" -> "Slow, for hard questions"
    "xhigh" -> "Very slow, for the hardest questions"
    "max", "ultra" -> "The deepest and slowest"
    else -> null
}

internal fun effortLabel(effort: String): String = when (effort) {
    "xhigh" -> "X-High"
    else -> effort.replaceFirstChar(Char::uppercaseChar)
}

internal fun idleWindowLabel(minutes: Int): String = when (minutes) {
    CodexAuthStore.SEVEN_DAYS_IN_MINUTES -> "7 days"
    CodexAuthStore.UNLIMITED_IDLE_WINDOW_MINUTES -> "Never"
    else -> "$minutes minutes"
}
