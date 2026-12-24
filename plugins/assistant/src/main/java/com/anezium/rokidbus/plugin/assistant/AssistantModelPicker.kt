package com.anezium.rokidbus.plugin.assistant

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One line of the picker: what it reads, and the model it stands for. */
internal data class ModelChoice(val title: String, val sub: String?, val modelId: String?)

/**
 * The lines for [query]. [defaultTitle] adds the "follow the default" line, whose id is null,
 * and a query the list does not contain is offered as an id when [allowTyped] says the
 * provider takes one.
 */
internal fun modelChoices(
    models: List<AvailableModel>,
    query: String,
    defaultTitle: String?,
    allowTyped: Boolean,
): List<ModelChoice> = buildList {
    val wanted = query.trim()
    if (defaultTitle != null && wanted.isEmpty()) add(ModelChoice(defaultTitle, null, null))
    models.filter { it.id.contains(wanted, true) || it.title.contains(wanted, true) }
        .mapTo(this) { ModelChoice(it.title, it.id.takeIf { id -> id != it.title }, it.id) }
    if (allowTyped && wanted.isNotEmpty() && models.none { it.id == wanted }) {
        add(ModelChoice("Use “$wanted”", "Model id typed by you", wanted))
    }
}

/**
 * The searchable list of a provider's models, with its refresh. [onSelect] receives null for
 * the [defaultTitle] line.
 */
internal fun showAssistantModelPicker(
    activity: Activity,
    scope: CoroutineScope,
    store: CodexAuthStore,
    providerId: String,
    selectedId: String?,
    defaultTitle: String? = null,
    onSelect: (String?) -> Unit,
) {
    val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val ready = AssistantProviders.isReady(store, providerId)
    val allowTyped = !AssistantProviders.isChatGpt(providerId)
    val search = NexusUi.field(activity, if (allowTyped) "Search, or type a model id" else "Search models")
    var choices = emptyList<ModelChoice>()

    fun load() {
        choices = modelChoices(store.availableModels(providerId), search.text.toString(), defaultTitle, allowTyped)
    }
    load()
    val adapter = object : BaseAdapter() {
        override fun getCount(): Int = choices.size
        override fun getItem(position: Int): Any = choices[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val choice = choices[position]
            return AssistantPhoneUi.row(activity, choice.title, choice.sub).apply {
                if (choice.modelId == selectedId) trailing(AssistantPhoneUi.dot(activity), 8)
            }
        }
    }
    val status = NexusUi.cardBody(activity, catalogStatus(store, providerId, null))
    val refresh = NexusUi.textButton(activity, "Refresh")
    refresh.isEnabled = ready
    refresh.alpha = if (ready) 1f else 0.4f
    refresh.setOnClickListener {
        refresh.isEnabled = false
        status.text = "Checking available models…"
        scope.launch {
            val result = ModelCatalogs.get(activity).refresh(providerId, force = true)
            status.text = catalogStatus(store, providerId, result)
            refresh.isEnabled = true
            load()
            adapter.notifyDataSetChanged()
        }
    }
    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            load()
            adapter.notifyDataSetChanged()
        }
    })
    val list = ListView(activity).apply {
        this.adapter = adapter
        divider = android.graphics.drawable.ColorDrawable(NexusUi.LINE2)
        dividerHeight = NexusUi.dp(activity, 1)
        setOnItemClickListener { _, _, position, _ ->
            val choice = choices.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onSelect(choice.modelId)
        }
    }
    dialog.setContentView(
        NexusUi.fixedRoot(activity).apply {
            addView(
                LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    val side = NexusUi.dp(activity, 8)
                    setPadding(side, side, side, side)
                    addView(NexusUi.backButton(activity) { dialog.dismiss() })
                    addView(AssistantPhoneUi.headline(activity, "Model"), AssistantPhoneUi.weighted())
                    addView(refresh)
                },
                NexusUi.block(),
            )
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    val side = NexusUi.dp(activity, 20)
                    setPadding(side, 0, side, NexusUi.dp(activity, 10))
                    addView(search, NexusUi.block())
                    addView(BusTheme.gap(activity, 8))
                    addView(status, NexusUi.block())
                },
                NexusUi.block(),
            )
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        },
    )
    dialog.window?.apply {
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(NexusUi.BG))
        statusBarColor = Color.TRANSPARENT
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN,
        )
    }
    dialog.show()
}

private fun catalogStatus(store: CodexAuthStore, providerId: String, last: ModelCatalogRefresh?): String {
    val cached = store.cachedModelCatalog(providerId)
    val failed = last == ModelCatalogRefresh.UNAVAILABLE
    return when {
        cached != null && failed -> "Couldn't refresh. Showing the list from ${relativeAge(cached.updatedAtMs)}."
        cached != null -> "${cached.models.size} models, checked ${relativeAge(cached.updatedAtMs)}"
        !AssistantProviders.isReady(store, providerId) -> "Connect this provider to see all its models."
        failed -> "Couldn't get the list. These are built-in suggestions."
        else -> "Built-in suggestions. Refresh to see all the models."
    }
}
