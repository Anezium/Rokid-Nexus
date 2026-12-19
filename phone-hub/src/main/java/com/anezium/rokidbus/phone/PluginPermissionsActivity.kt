package com.anezium.rokidbus.phone

import com.anezium.rokidbus.client.ui.NexusPluginIcons
import com.anezium.rokidbus.client.ui.NexusUi
import com.anezium.rokidbus.client.ui.PluginCustomIcon
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.shared.ActivityDisplayMode
import com.anezium.rokidbus.shared.AmbientPreferencesContract
import com.anezium.rokidbus.shared.plugin.PluginCapability
import com.anezium.rokidbus.shared.skills.SkillEffect
import com.anezium.rokidbus.shared.skills.SkillOperation

class PluginPermissionsActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var grantStore: PluginGrantStore
    private lateinit var grantReconciler: PluginGrantReconciler
    private lateinit var skillGrantStore: SkillGrantStore
    private var installedPrincipals: List<PhonePluginPrincipal> = emptyList()
    private var developerDetails = false
    private var focusedTarget: PluginGrantTarget? = null
    private var scrollToTarget = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        grantStore = PluginGrantStore(applicationContext)
        skillGrantStore = SkillGrantStore(applicationContext)
        grantReconciler = PluginGrantReconciler(
            discoverCandidates = PhonePluginDiscovery(packageManager)::discover,
            reconcileGrants = grantStore::reconcile,
        )
        focusedTarget = intent?.let(::targetFromIntent)
        scrollToTarget = focusedTarget != null && savedInstanceState == null
        focusedTarget?.let { PluginInstallRecoveryStore(applicationContext).clearSuccess(it) }
        developerDetails = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
            .getBoolean(KEY_DEVELOPER_DETAILS, DeveloperModeStore(applicationContext).isEnabled())
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun buildUi() {
        window.statusBarColor = NexusUi.BG
        window.navigationBarColor = NexusUi.BG
        content = NexusUi.contentColumn(this)
        scroll = ScrollView(this).apply {
            setBackgroundColor(NexusUi.BG)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val root = NexusUi.fixedRoot(this).apply {
            addView(header(), NexusUi.block())
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
    }

    private fun render() {
        content.removeAllViews()
        content.addView(
            NexusUi.cardBody(
                this,
                "Installed plugins stay off until you approve the access they request.",
            ),
            NexusUi.block(),
        )
        content.addView(BusTheme.gap(this, 14))
        content.addView(developerToggle(), NexusUi.block())
        content.addView(BusTheme.gap(this, 22))

        val allCandidates = grantReconciler.reconcile().candidates
        installedPrincipals = allCandidates.mapNotNull { (it as? PhonePluginCandidate.Valid)?.principal }
        val candidates = focusedTarget?.let { target ->
            allCandidates.filter { candidate ->
                when (candidate) {
                    is PhonePluginCandidate.Valid -> target.matches(candidate.principal)
                    is PhonePluginCandidate.Invalid -> candidate.packageName == target.packageName
                }
            }
        } ?: allCandidates
        if (candidates.isEmpty()) {
            content.addView(
                NexusUi.navCard(this, "No plugins installed", "Install a Nexus phone plugin to review its access."),
                NexusUi.block(),
            )
            return
        }
        candidates.forEachIndexed { index, candidate ->
            if (index > 0) content.addView(BusTheme.gap(this, 10))
            val card = candidateCard(candidate)
            content.addView(card, NexusUi.block())
            if (scrollToTarget) {
                scrollToTarget = false
                if (scroll.isLaidOut && !scroll.isLayoutRequested) {
                    scroll.scrollTo(0, card.top - content.paddingTop)
                } else {
                    scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                        override fun onLayoutChange(
                            v: View, left: Int, top: Int, right: Int, bottom: Int,
                            oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                        ) {
                            v.removeOnLayoutChangeListener(this)
                            scroll.scrollTo(0, card.top - content.paddingTop)
                        }
                    })
                }
            }
        }
    }

    private fun candidateCard(candidate: PhonePluginCandidate): LinearLayout =
        NexusUi.card(this).apply {
            when (candidate) {
                is PhonePluginCandidate.Invalid -> renderInvalid(this, candidate)
                is PhonePluginCandidate.Valid -> renderValid(this, candidate.principal)
            }
        }

    private fun renderInvalid(card: LinearLayout, candidate: PhonePluginCandidate.Invalid) {
        card.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    NexusUi.cardTitle(this@PluginPermissionsActivity, candidate.displayName),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(statePill("Invalid", NexusUi.DANGER))
            },
            NexusUi.block(),
        )
        card.addView(BusTheme.gap(this, 8))
        card.addView(NexusUi.cardBody(this, "Nexus cannot use this plugin descriptor."), NexusUi.block())
        if (developerDetails) {
            card.addView(BusTheme.gap(this, 10))
            card.addView(developerText("Package: ${candidate.packageName}\nService: ${candidate.serviceComponent?.flattenToShortString().orEmpty()}\nReason: ${candidate.reason}"))
        }
    }

    private fun renderValid(card: LinearLayout, principal: PhonePluginPrincipal) {
        val state = grantStore.stateFor(principal)
        val stateLabel = when (state) {
            PluginGrantState.Pending -> "Pending"
            PluginGrantState.Denied -> "Denied"
            PluginGrantState.Disabled -> "Disabled"
            is PluginGrantState.Approved -> "Approved"
        }
        val stateColor = when (state) {
            is PluginGrantState.Approved -> NexusUi.GREEN
            PluginGrantState.Denied -> NexusUi.DANGER
            PluginGrantState.Disabled -> NexusUi.INK3
            PluginGrantState.Pending -> NexusUi.AMBER
        }
        val catalogEntry = BusHubService.pluginCatalog(this).entries.singleOrNull { entry ->
            entry.principal?.packageName == principal.packageName && entry.id == principal.descriptor.id
        }
        val provenanceLabel = if (
            catalogEntry?.provenance == PluginProvenance.REGISTRY && catalogEntry.registryAuthor != null
        ) {
            "Verified · ${catalogEntry.registryAuthor}"
        } else {
            "Unverified installed plugin"
        }
        card.addView(
            pluginHeaderRow(
                icon = NexusPluginIcons.resolve(
                    context = this,
                    iconKey = principal.descriptor.iconKey,
                    customIcon = principal.descriptor.iconDrawableResId?.let { resId ->
                        PluginCustomIcon(principal.packageName, resId)
                    },
                    pluginId = principal.descriptor.id,
                ),
                title = principal.descriptor.displayName,
                provenance = provenanceLabel,
                state = stateLabel,
                stateColor = stateColor,
            ),
            NexusUi.block(),
        )
        card.addView(BusTheme.gap(this, 14))

        val live = state is PluginGrantState.Approved
        val selected = ((state as? PluginGrantState.Approved)?.capabilities
            ?: principal.descriptor.requestedCapabilities).toMutableSet()
        principal.descriptor.requestedCapabilities.sortedBy(PluginCapability::wireValue).forEach { capability ->
            card.addView(capabilityRow(capability, selected, live, principal), NexusUi.block())
            card.addView(BusTheme.gap(this, 8))
            if (capability == PluginCapability.ASSISTANT && live && capability in selected) {
                card.addView(assistantTakeoverRow(), NexusUi.block())
                card.addView(BusTheme.gap(this, 8))
            }
            if (capability == PluginCapability.SURFACES && live && capability in selected) {
                activityRows(principal).forEach { row ->
                    card.addView(row, NexusUi.block())
                    card.addView(BusTheme.gap(this, 8))
                }
            } else if (capability == PluginCapability.SURFACES && live) {
                // Activity preferences apply only while the surfaces grant is selected.
                card.addView(
                    NexusUi.cardBody(this, "Allow \"Show on your glasses\" to manage its activity."),
                    NexusUi.block(),
                )
                card.addView(BusTheme.gap(this, 8))
            }
        }

        // Skills keep their own section and store, apart from the activity rows above.
        if (principal.skills != PluginSkillsState.Absent) {
            card.addView(BusTheme.gap(this, 6))
            skillsSection(card, principal, live)
        }

        if (developerDetails) {
            card.addView(BusTheme.gap(this, 6))
            card.addView(
                developerText(
                    "Package: ${principal.packageName}\n" +
                        "Service: ${principal.serviceComponent.flattenToShortString()}\n" +
                        "Plugin ID: ${principal.descriptor.id}\n" +
                        "API: ${principal.descriptor.apiVersion}\n" +
                        "Signer SHA-256: ${principal.signingDigestSha256}\n" +
                        "Receive: ${principal.descriptor.receivePrefixes.joinToString()}",
                ),
            )
        }

        card.addView(BusTheme.gap(this, 6))
        if (live) {
            // Approved: capability switches apply live; the only remaining action is quiet.
            card.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    addView(
                        NexusUi.textButton(this@PluginPermissionsActivity, "Revoke access", danger = true).apply {
                            setOnClickListener { applyDecision(principal) { grantStore.revoke(principal) } }
                        },
                    )
                },
                NexusUi.block(),
            )
        } else {
            card.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        NexusUi.pillButton(this@PluginPermissionsActivity, "Allow on glasses").apply {
                            setOnClickListener { applyDecision(principal) { grantStore.approve(principal, selected) } }
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    addView(
                        NexusUi.textButton(this@PluginPermissionsActivity, "Deny", danger = true).apply {
                            setOnClickListener { applyDecision(principal) { grantStore.deny(principal) } }
                        },
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = NexusUi.dp(this@PluginPermissionsActivity, 10) },
                    )
                },
                NexusUi.block(),
            )
        }
    }

    /**
     * The everyday choices under the `surfaces` grant: whether this plugin's activity shows and
     * whether it is pinned. Neither goes through [applyDecision]: that path tears the plugin
     * down, these only re-send its activity.
     */
    private fun activityRows(principal: PhonePluginPrincipal): List<LinearLayout> {
        val key = principal.grantKey()
        val preferences = PhoneActivityPreferences.shared(applicationContext)
        val preference = preferences.preferenceFor(key)
        return listOf(
            switchRow(
                title = "Show its activity on the glasses",
                note = "Its live card among the glasses activities. Off ends the one it shows now and refuses new ones.",
                checked = preference.enabled,
            ) { checked ->
                preferences.setEnabled(key, checked)
                BusHubService.onActivityPreferencesChanged(key)
            },
            switchRow(
                title = "Pin its activity",
                note = "Always first, never pushed out by another plugin's. Kept as last known when the plugin stops.",
                checked = preference.pinned,
            ) { checked ->
                preferences.setPinned(key, checked)
                BusHubService.onActivityPreferencesChanged(key)
            },
            floatingRow(key, preferences, preference),
            displayRow(key, preference),
        )
    }

    /**
     * Opens the user-owned floating choices for this plugin, with the current one as its value.
     * A plugin kept off the glasses reads as Activities only, which is what that switch means.
     */
    private fun displayRow(key: PluginGrantKey, preference: PhoneActivityPreference): LinearLayout {
        val mode = if (preference.floating) preference.display.mode else ActivityDisplayMode.HIDDEN
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = NexusUi.pressed(context, Color.TRANSPARENT, 8)
            setPadding(0, NexusUi.dp(context, 4), 0, NexusUi.dp(context, 4))
            isClickable = true
            isFocusable = true
            contentDescription = "Floating activities: ${ActivityDisplaySettingsActivity.label(mode)}. Change"
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(context).apply {
                            text = "Floating activities"
                            textSize = 13f
                            setTextColor(NexusUi.INK)
                        },
                    )
                    addView(
                        TextView(context).apply {
                            text = "When it floats over the glasses, and for how long on changes"
                            textSize = 10f
                            setTextColor(NexusUi.INK3)
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                NexusUi.metaLabel(context, ActivityDisplaySettingsActivity.label(mode).uppercase(), NexusUi.GREEN).apply {
                    textSize = 11f
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = NexusUi.dp(context, 6)
                },
            )
            addView(NexusUi.chevron(context))
            setOnClickListener {
                startActivity(
                    Intent(this@PluginPermissionsActivity, ActivityDisplaySettingsActivity::class.java)
                        .putExtra(ActivityDisplaySettingsActivity.EXTRA_PLUGIN_ID, key.pluginId)
                        .putExtra(ActivityDisplaySettingsActivity.EXTRA_PLUGIN_PACKAGE, key.packageName),
                )
            }
        }
    }

    /**
     * Whether this plugin's island and pin float over the glasses' home and apps. Like the rows
     * above it never goes through [applyDecision]: it only re-sends the glasses' ambient policy.
     * Only the new launcher honours it, which the note says, naming Classic when the user chose
     * it. Once the most plugins the policy can name are kept off, the others' switches stay on.
     */
    private fun floatingRow(
        key: PluginGrantKey,
        preferences: PhoneActivityPreferences,
        preference: PhoneActivityPreference,
    ): LinearLayout {
        val room = preferences.canKeepOffGlasses(key)
        val note = when {
            !room ->
                "Its island and pin over the home and your apps. ${AmbientPreferencesContract.MAX_HIDDEN_OWNERS} " +
                    "plugins already stay off the glasses, the most allowed: let one of them float again first."
            PhoneLauncherBackendStore(this).choice() == PhoneLauncherBackendChoice.LEGACY ->
                "Its island and pin over the home and your apps. The Classic launcher you chose always " +
                    "shows them; this choice applies with the new launcher."
            else ->
                "Its island and pin over the home and your apps, with the new launcher. Off hides only " +
                    "those: its card, pages and notifications stay."
        }
        return switchRow(
            title = "Float over the glasses",
            note = note,
            checked = preference.floating,
            enabled = room,
        ) { checked ->
            if (preferences.setFloating(key, checked)) onKeptOffGlassesChanged()
        }
    }

    private fun switchRow(
        title: String,
        note: String,
        checked: Boolean,
        enabled: Boolean = true,
        onChanged: (Boolean) -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            LinearLayout(this@PluginPermissionsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    TextView(this@PluginPermissionsActivity).apply {
                        text = title
                        textSize = 13f
                        setTextColor(NexusUi.INK)
                    },
                )
                addView(
                    TextView(this@PluginPermissionsActivity).apply {
                        text = note
                        textSize = 10f
                        setTextColor(NexusUi.INK3)
                    },
                )
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            NexusUi.switch(this@PluginPermissionsActivity).apply {
                isChecked = checked
                isEnabled = enabled
                setOnCheckedChangeListener { _, value ->
                    onChanged(value)
                    render()
                }
            },
        )
    }

    /**
     * The provider's operations, one switch per operation and approved skills client. Nothing
     * here is on by default: the ordinary grants above never enable a skill, and the disclosure
     * is the hub's own wording, not the provider's.
     */
    private fun skillsSection(card: LinearLayout, provider: PhonePluginPrincipal, live: Boolean) {
        card.addView(NexusUi.metaLabel(this, "SKILLS", NexusUi.INK2), NexusUi.block())
        card.addView(BusTheme.gap(this, 6))
        val catalog = when (val skills = provider.skills) {
            is PluginSkillsState.Valid -> skills.catalog
            is PluginSkillsState.Invalid -> {
                card.addView(
                    NexusUi.cardBody(this, "This plugin's skills are turned off: Nexus cannot read their declaration."),
                    NexusUi.block(),
                )
                if (developerDetails) card.addView(developerText("Skills catalog: ${skills.reason}"))
                card.addView(BusTheme.gap(this, 8))
                return
            }
            PluginSkillsState.Absent -> return
        }
        val providerGrants = (grantStore.stateFor(provider) as? PluginGrantState.Approved)?.capabilities.orEmpty()
        if (!live || PluginCapability.SKILLS_PROVIDER !in providerGrants) {
            card.addView(
                NexusUi.cardBody(this, "Allow \"Offer skills\" above to choose which operations an assistant may use."),
                NexusUi.block(),
            )
            card.addView(BusTheme.gap(this, 8))
            return
        }
        val clients = installedPrincipals.filter { candidate ->
            candidate.grantKey() != provider.grantKey() &&
                (grantStore.stateFor(candidate) as? PluginGrantState.Approved)
                    ?.capabilities
                    ?.contains(PluginCapability.SKILLS_CLIENT) == true
        }
        card.addView(
            NexusUi.cardBody(
                this,
                "An assistant you allow here can ask ${provider.descriptor.displayName} for these operations " +
                    "while you talk to it. What they return may be sent to the AI provider chosen in that " +
                    "assistant. Exact coordinates and other private records are not included unless an " +
                    "operation lists them below.",
            ),
            NexusUi.block(),
        )
        card.addView(BusTheme.gap(this, 8))
        if (clients.isEmpty()) {
            card.addView(
                NexusUi.cardBody(this, "No assistant may use skills yet. Allow \"Use skills from other plugins\" on it first."),
                NexusUi.block(),
            )
            card.addView(BusTheme.gap(this, 8))
            return
        }
        clients.forEach { client ->
            card.addView(NexusUi.metaLabel(this, "Used by ${client.descriptor.displayName}", NexusUi.INK3), NexusUi.block())
            card.addView(BusTheme.gap(this, 4))
            catalog.operations.forEach { operation ->
                card.addView(skillRow(client, provider, operation, providerGrants), NexusUi.block())
                card.addView(BusTheme.gap(this, 8))
            }
        }
    }

    /**
     * Like the launcher's activity rows, a skill switch never goes through [applyDecision]: it
     * writes only the digest-bound approval and tells the hub, with no plugin teardown.
     */
    private fun skillRow(
        client: PhonePluginPrincipal,
        provider: PhonePluginPrincipal,
        operation: SkillOperation,
        providerGrants: Set<PluginCapability>,
    ): LinearLayout {
        val missing = operation.requires - providerGrants
        val note = buildList {
            add(if (operation.effect == SkillEffect.READ) "Reads" else "Acts")
            add("returns " + operation.dataCategories.joinToString(", ") { it.label.lowercase() })
            if (operation.prerequisites.isNotEmpty()) {
                add("uses " + operation.prerequisites.joinToString(", ") { it.label.lowercase() })
            }
            if (operation.requires.isNotEmpty()) add("can show a live activity on your glasses")
            if (missing.isNotEmpty()) add("needs \"Show on your glasses\" above")
        }.joinToString(" · ")
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                LinearLayout(this@PluginPermissionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = operation.label
                            textSize = 13f
                            setTextColor(NexusUi.INK)
                        },
                    )
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = note
                            textSize = 10f
                            setTextColor(NexusUi.INK3)
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                NexusUi.switch(this@PluginPermissionsActivity).apply {
                    isChecked = skillGrantStore.isApproved(client, provider, operation)
                    setOnCheckedChangeListener { _, checked ->
                        skillGrantStore.setApproved(client, provider, operation, checked)
                        BusHubService.onSkillGrantsChanged()
                    }
                },
            )
        }
    }

    private fun applyDecision(principal: PhonePluginPrincipal, decision: () -> Unit) {
        decision()
        BusHubService.onPluginAuthorizationChanged(applicationContext, principal.grantKey())
        render()
    }

    /**
     * The everyday switch under the `assistant` grant. The grant above says the plugin may
     * replace Rokid's assistant; this says whether the assist button does so right now. The
     * plugin flips the same switch from the glasses, so this row reads the store each render
     * rather than keeping a copy.
     */
    private fun assistantTakeoverRow(): LinearLayout {
        val store = AssistantTakeoverStore(applicationContext)
        val enabled = store.isEnabled()
        val note = if (enabled) {
            "Turn off to keep Rokid's assistant on the button. Nexus stays in the glasses launcher."
        } else {
            "Rokid's assistant has the button. Nexus is still in the glasses launcher, where a swipe brings this switch too."
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                LinearLayout(this@PluginPermissionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = "Assist button opens Nexus"
                            textSize = 13f
                            setTextColor(NexusUi.INK)
                        },
                    )
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = note
                            textSize = 10f
                            setTextColor(NexusUi.INK3)
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                NexusUi.switch(this@PluginPermissionsActivity).apply {
                    isChecked = enabled
                    setOnCheckedChangeListener { _, checked ->
                        store.setEnabled(checked)
                        render()
                    }
                },
            )
        }
    }

    private fun capabilityRow(
        capability: PluginCapability,
        selected: MutableSet<PluginCapability>,
        live: Boolean,
        principal: PhonePluginPrincipal,
    ): LinearLayout {
        val unavailable = false
        val title = when (capability) {
            PluginCapability.SURFACES -> "Show on your glasses"
            PluginCapability.MICROPHONE -> "Glasses microphone"
            PluginCapability.STT -> "Speech to text"
            PluginCapability.TTS -> "Text to speech"
            PluginCapability.HTTP_PROXY -> "Nexus HTTP proxy"
            PluginCapability.CAMERA -> "Glasses camera"
            PluginCapability.MEDIA_SYNC -> "Photo sync (retired)"
            PluginCapability.ASSISTANT -> "Replace the glasses assistant"
            PluginCapability.WIRELESS_DEBUGGING -> "Wireless debugging"
            PluginCapability.INK_SURFACE -> "Ink pages on your glasses"
            PluginCapability.SKILLS_PROVIDER -> "Offer skills"
            PluginCapability.SKILLS_CLIENT -> "Use skills from other plugins"
        }
        val note = when (capability) {
            PluginCapability.SURFACES -> "Render cards and images on the HUD"
            PluginCapability.MICROPHONE -> "Listen through the glasses microphone"
            PluginCapability.STT -> "Turn speech from the glasses microphone into text"
            PluginCapability.TTS -> "Speak text aloud on the glasses"
            PluginCapability.HTTP_PROXY -> "Fetch through the phone connection"
            PluginCapability.CAMERA -> "Only while the camera view is open"
            PluginCapability.MEDIA_SYNC -> "Use Hi Rokid to sync captures. This permission no longer grants access."
            PluginCapability.ASSISTANT -> "Close Rokid's assistant while this plugin is open"
            PluginCapability.WIRELESS_DEBUGGING -> "Enable ADB and create temporary pairing codes"
            PluginCapability.INK_SURFACE -> "Render compiled interactive Ink pages on the HUD"
            PluginCapability.SKILLS_PROVIDER -> "Let an approved assistant run the operations you allow below"
            PluginCapability.SKILLS_CLIENT -> "Run the plugin operations you allow on each provider"
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                LinearLayout(this@PluginPermissionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = title
                            textSize = 13f
                            setTextColor(if (unavailable) NexusUi.INK3 else NexusUi.INK)
                        },
                    )
                    addView(
                        TextView(this@PluginPermissionsActivity).apply {
                            text = note
                            textSize = 10f
                            setTextColor(NexusUi.INK3)
                        },
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                NexusUi.switch(this@PluginPermissionsActivity).apply {
                    isChecked = capability in selected && !unavailable
                    isEnabled = !unavailable
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected += capability else selected -= capability
                        if (live) applyDecision(principal) { grantStore.approve(principal, selected.toSet()) }
                    }
                },
            )
        }
    }

    private fun pluginHeaderRow(
        icon: Drawable,
        title: String,
        provenance: String,
        state: String,
        stateColor: Int,
    ): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                NexusUi.iconTileDrawable(
                    this@PluginPermissionsActivity,
                    icon,
                    sizeDp = 30,
                ),
                LinearLayout.LayoutParams(
                    NexusUi.dp(this@PluginPermissionsActivity, 30),
                    NexusUi.dp(this@PluginPermissionsActivity, 30),
                ),
            )
            addView(
                LinearLayout(this@PluginPermissionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(NexusUi.cardTitle(this@PluginPermissionsActivity, title))
                    addView(BusTheme.gap(this@PluginPermissionsActivity, 2))
                    addView(NexusUi.metaLabel(this@PluginPermissionsActivity, provenance, NexusUi.INK3))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = NexusUi.dp(this@PluginPermissionsActivity, 11)
                },
            )
            addView(statePill(state, stateColor))
        }

    private fun statePill(label: String, color: Int): TextView =
        TextView(this).apply {
            text = label
            textSize = 10f
            letterSpacing = 0.06f
            setTextColor(color)
            background = NexusUi.bordered(
                this@PluginPermissionsActivity,
                NexusUi.alpha(color, 22),
                NexusUi.alpha(color, 80),
                9,
            )
            setPadding(
                NexusUi.dp(this@PluginPermissionsActivity, 8),
                NexusUi.dp(this@PluginPermissionsActivity, 3),
                NexusUi.dp(this@PluginPermissionsActivity, 8),
                NexusUi.dp(this@PluginPermissionsActivity, 3),
            )
        }

    private fun developerToggle(): CheckBox = CheckBox(this).apply {
        text = "Developer details"
        textSize = 13f
        setTextColor(NexusUi.INK2)
        buttonTintList = android.content.res.ColorStateList.valueOf(NexusUi.GREEN)
        isChecked = developerDetails
        setOnCheckedChangeListener { _, enabled ->
            developerDetails = enabled
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                .putBoolean(KEY_DEVELOPER_DETAILS, enabled)
                .apply()
            render()
        }
    }

    private fun developerText(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTextColor(NexusUi.INK3)
        setTextIsSelectable(true)
    }

    private fun header(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(NexusUi.dp(this@PluginPermissionsActivity, 14), NexusUi.dp(this@PluginPermissionsActivity, 12), NexusUi.dp(this@PluginPermissionsActivity, 22), NexusUi.dp(this@PluginPermissionsActivity, 12))
        addView(NexusUi.metaLabel(this@PluginPermissionsActivity, "‹", NexusUi.INK).apply {
            textSize = 26f
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
            setPadding(0, 0, NexusUi.dp(this@PluginPermissionsActivity, 18), 0)
        })
        addView(NexusUi.metaLabel(this@PluginPermissionsActivity, "Plugin access", NexusUi.INK).apply {
            textSize = 12f
            letterSpacing = 0.16f
        })
    }

    companion object {
        private const val EXTRA_PACKAGE_NAME = "plugin_package_name"
        private const val EXTRA_PLUGIN_ID = "plugin_id"
        private const val PREFERENCES = "plugin_access_ui"
        private const val KEY_DEVELOPER_DETAILS = "developer_details"
        /** Re-sends the glasses' ambient policy after a Float over the glasses change; tests watch it. */
        @Volatile internal var onKeptOffGlassesChanged: () -> Unit = { BusHubService.onAmbientPolicyChanged() }

        fun intent(context: Context, target: PluginGrantTarget): Intent =
            Intent(context, PluginPermissionsActivity::class.java)
                .putExtra(EXTRA_PACKAGE_NAME, target.packageName)
                .putExtra(EXTRA_PLUGIN_ID, target.pluginId)

        private fun targetFromIntent(intent: Intent): PluginGrantTarget? {
            val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
            val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
            return if (packageName.isBlank() || pluginId.isBlank()) null else PluginGrantTarget(packageName, pluginId)
        }
    }
}
