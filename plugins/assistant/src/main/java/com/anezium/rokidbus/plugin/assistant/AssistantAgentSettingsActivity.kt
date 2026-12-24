package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Whether long requests run in the background, what they may read, and which model does them. */
class AssistantAgentSettingsActivity : Activity() {
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var enabled: AssistantPhoneUi.SwitchRow
    private lateinit var personal: AssistantPhoneUi.SwitchRow
    private lateinit var engineSlot: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enabled = AssistantPhoneUi.SwitchRow(this, "Background agent") { on ->
            if (on) "Takes the long requests" else "Assistant answers everything itself"
        }.onChange {
            authStore.setSubAgentEnabled(it)
            render()
        }
        personal = AssistantPhoneUi.SwitchRow(this, "Read my things") { on ->
            if (on) {
                "Notes, reminders, calendar, files and approved plugin skills. It never changes them"
            } else {
                "Web only, nothing personal"
            }
        }.onChange {
            authStore.setSubAgentReadPersonalContext(it)
            render()
        }
        engineSlot = AssistantPhoneUi.slot(this)
        AssistantPhoneUi.setPage(
            this,
            AssistantPhoneUi.backHeader(this, "Background agent"),
            AssistantPhoneUi.column(this).apply {
                addView(
                    AssistantPhoneUi.hint(
                        context,
                        "Long requests run on their own while you do something else. You get a notice on the " +
                            "glasses when the answer is ready.",
                    ),
                    NexusUi.block(),
                )
                addView(AssistantPhoneUi.group(context, enabled.view, personal.view), NexusUi.block())
                addView(engineSlot, NexusUi.block())
            },
        )
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        val on = authStore.subAgentEnabled()
        enabled.render(on)
        personal.render(authStore.subAgentReadPersonalContext())
        personal.view.visibility = if (on) View.VISIBLE else View.GONE
        engineSlot.removeAllViews()
        if (on) renderEngine()
    }

    private fun renderEngine() {
        val mainProvider = AssistantProviders.selected(authStore)
        val chosen = authStore.subAgentProviderId()
        val provider = chosen ?: mainProvider
        val rows = listOfNotNull(
            AssistantPhoneUi.navRow(
                this,
                "Provider",
                value = if (chosen == null) "Same as Assistant" else AssistantProviders.title(chosen),
            ) { chooseProvider(chosen) },
            AssistantPhoneUi.navRow(
                this,
                "Model",
                value = AssistantProviders.modelTitle(authStore, provider, target().modelId),
            ) { chooseModel(provider) },
            effortView(provider),
        )
        engineSlot.addView(AssistantPhoneUi.label(this, "Engine"), NexusUi.block())
        engineSlot.addView(AssistantPhoneUi.group(this, *rows.toTypedArray()), NexusUi.block())
        if (!AssistantProviders.isReady(authStore, provider)) {
            engineSlot.addView(
                AssistantPhoneUi.hint(this, "${AssistantProviders.title(provider)} is not connected yet.").apply {
                    setTextColor(NexusUi.AMBER)
                },
                NexusUi.block(),
            )
        }
    }

    private fun target(): ResolvedSubAgentTarget =
        SubAgentTargetResolver.resolve(authStore, AssistantProviders.selected(authStore))

    private fun chooseProvider(chosen: String?) {
        val options = listOf<Pair<String?, String>>(null to "Same as Assistant") +
            AssistantProviders.entries
                .filter { AssistantProviders.isReady(authStore, it.id) || it.id == chosen }
                .map { it.id to it.title }
        AssistantPhoneUi.choose(this, "Provider", options, chosen) { id ->
            authStore.setSubAgentProviderId(id)
            render()
        }
    }

    private fun chooseModel(provider: String) {
        val default = AssistantProviders.modelTitle(authStore, provider)
        showAssistantModelPicker(
            this,
            scope,
            authStore,
            provider,
            authStore.subAgentModel(),
            defaultTitle = "Same as Assistant ($default)",
        ) { model ->
            authStore.setSubAgentModel(model)
            render()
        }
    }

    private fun effortView(provider: String): LinearLayout? {
        val levels = if (AssistantProviders.isChatGpt(provider)) {
            listOf("low", "medium", "high", "xhigh")
        } else {
            ProviderCatalog.preset(provider)?.supportedEfforts.orEmpty()
        }
        if (levels.isEmpty()) return null
        return effortControl(
            this,
            listOf("" to "Auto") + levels.map { it to effortLabel(it) },
            authStore.subAgentReasoningEffort().orEmpty(),
            { effort ->
                // Read when Auto is the choice in force, so this is the level Auto lands on.
                effort.ifEmpty { null }?.let(::effortHint)
                    ?: target().reasoningEffort.ifEmpty { null }?.let { "Uses ${effortLabel(it)} with this model" }
            },
        ) { effort ->
            authStore.setSubAgentReasoningEffort(effort.ifEmpty { null })
        }
    }
}
