package com.anezium.rokidbus.plugin.assistant

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusActivityCommand
import com.anezium.rokidbus.client.plugin.NexusActivityCommandResult
import com.anezium.rokidbus.client.plugin.NexusAudioCallbacks
import com.anezium.rokidbus.client.plugin.NexusAudioFormat
import com.anezium.rokidbus.client.plugin.NexusAudioSession
import com.anezium.rokidbus.client.plugin.NexusAudioStopReason
import com.anezium.rokidbus.client.plugin.NexusCard
import com.anezium.rokidbus.client.plugin.NexusInkCloseReason
import com.anezium.rokidbus.client.plugin.NexusInkProblem
import com.anezium.rokidbus.client.plugin.NexusInkSurfaceSession
import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusNoticeAction
import com.anezium.rokidbus.client.plugin.NexusNoticeUpdate
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageAction
import com.anezium.rokidbus.client.plugin.NexusPageActionMode
import com.anezium.rokidbus.client.plugin.NexusPageRequestReason
import com.anezium.rokidbus.plugin.assistant.AssistantPageState.Frame
import com.anezium.rokidbus.plugin.assistant.AssistantPageState.Key
import com.anezium.rokidbus.client.plugin.NexusPageVisibility
import com.anezium.rokidbus.client.plugin.NexusPageClosed
import com.anezium.rokidbus.client.plugin.NexusPageRequest
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.client.plugin.NexusPin
import com.anezium.rokidbus.client.plugin.NexusVisionStopReason
import com.anezium.rokidbus.client.plugin.NexusVisionStreamCallbacks
import com.anezium.rokidbus.client.plugin.nexusVisionStreamSession
import com.anezium.rokidbus.shared.VisionStreamContract
import com.anezium.rokidbus.client.plugin.NexusPluginService
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSnapshotCallbacks
import com.anezium.rokidbus.client.plugin.NexusSnapshotError
import com.anezium.rokidbus.client.plugin.NexusSnapshotSession
import com.anezium.rokidbus.client.plugin.NexusSpeechCallbacks
import com.anezium.rokidbus.client.plugin.NexusSpeechError
import com.anezium.rokidbus.client.plugin.NexusSpeechSession
import com.anezium.rokidbus.client.plugin.NexusSpeechState
import com.anezium.rokidbus.client.plugin.NexusSpeechStopReason
import com.anezium.rokidbus.client.plugin.NexusSurfaceSession
import com.anezium.rokidbus.client.plugin.NexusTtsCallbacks
import com.anezium.rokidbus.client.plugin.NexusTtsDoneReason
import com.anezium.rokidbus.client.plugin.NexusTtsSession
import com.anezium.rokidbus.client.plugin.ttsSession
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.EditableSurfaceField
import com.anezium.rokidbus.shared.LinkStateBits
import com.anezium.rokidbus.shared.NoticeSurfaceContract
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import com.anezium.rokidbus.shared.plugin.PluginCapability
import com.anezium.rokidbus.shared.plugin.PluginOpenTypes
import com.anezium.rokidbus.shared.skills.SkillCatalogEntry
import com.anezium.rokidbus.shared.skills.SkillInvokeRequest
import com.anezium.rokidbus.shared.skills.SkillResultEnvelope
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.coroutines.resume

// Opening the task manager's session can release its own foreground hold. Live must
// already own the shared hold at that point, and a failed acquisition leaves Tap intact.
internal inline fun <T : Any> beginLiveSession(
    hold: () -> Boolean,
    attach: () -> T,
    opened: () -> Unit,
): T? {
    if (!hold()) return null
    val controller = attach()
    opened()
    return controller
}

// A delivered open can reacquire foreground ownership after the audio lease detached our surface.
internal inline fun <T : Any> endLiveSession(
    open: Boolean,
    surface: T?,
    reacquire: () -> T?,
    hide: (T) -> Unit,
    closed: () -> Unit,
) {
    if (open) (surface ?: reacquire())?.let(hide)
    closed()
}

internal fun AssistantSkillMemory.routeChoice(
    id: String,
    fromPage: Boolean,
    threadId: String?,
    admit: (String?) -> Boolean,
    busy: () -> Unit,
    tap: (String) -> Unit,
    page: (String, String) -> Unit,
) {
    val parts = id.removePrefix(AssistantSkillMemory.CHOICE_ACTION_PREFIX).split(':')
    if (parts.size != 2) return
    val token = parts.first()
    val index = parts.last().toIntOrNull() ?: return
    val choices = hudChoices() ?: return
    if (choices.token != token || index !in choices.labels.indices) return
    val origin = threadId.takeIf { fromPage }
    if (!admit(origin)) return busy()
    val label = select(token, index) ?: return
    if (origin == null) tap(label) else page(origin, label)
}

class AssistantPluginService : NexusPluginService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val authStore by lazy { CodexAuthStore(applicationContext) }
    private val accountContextSync by lazy { AccountContextSync(applicationContext) }
    private val workspaceOwner = Any()
    private var workspaceController: WorkspaceController? = null
    private var workspaceOpenJob: Job? = null
    private val threadStore by lazy { AssistantThreadStore(applicationContext) }
    private val noteStore by lazy { AssistantNoteStore(applicationContext) }
    private val reminderStore by lazy { AssistantReminderStore(applicationContext) }
    private val reminderScheduler by lazy { androidReminderScheduler(applicationContext) }
    private val calendarGateway by lazy { AndroidCalendarGateway(applicationContext) }
    private val agentTaskStore by lazy { AgentTaskStore(applicationContext) }
    private val subAgentRunner by lazy { createSubAgentRunner() }
    private val agentTaskManagerLazy = lazy {
        AgentTaskManager(
            scope = serviceScope,
            authStore = authStore,
            taskStore = agentTaskStore,
            backend = subAgentRunner,
            fallbackMainProviderId = ::selectedProviderId,
            host = agentTaskHost,
        )
    }
    private val agentTaskManager: AgentTaskManager by agentTaskManagerLazy
    private val hermesCapabilitiesClient by lazy { HermesCapabilitiesClient() }
    private val conversationThreading by lazy { AssistantConversationThreading(threadStore) }
    private val inkPageToolCapabilities by lazy { createInkPageToolCapabilities() }
    private val inkPageToolRuntime by lazy {
        InkPageToolRuntime(inkPageToolCapabilities, visualAnswers = authStore::visualAnswers)
    }
    private val inkTemplateLoader by lazy {
        InkTemplateLoader { template ->
            assets.open("$INK_TEMPLATE_ASSET_DIR/${template.wireValue}.ink")
                .bufferedReader()
                .use { it.readText() }
        }
    }
    private val skillMemory = AssistantSkillMemory()
    private val confirmationGate = AssistantConfirmationGate()
    private val confirmationFlow: AssistantConfirmationFlow by lazy {
        AssistantConfirmationFlow(
            scope = serviceScope,
            gate = confirmationGate,
            gateway = skillGateway,
            ui = uiController,
            speak = { text -> answerSpeaker.speakCompletedAnswer(text) },
            stopSpeech = ::stopAnswerSpeech,
            bandBusy = {
                captureActive || pipelineJob?.isActive == true || confirmationGate.isPresented ||
                    uiController.isTyping
            },
            record = ::recordConfirmationOutcome,
            onCommitFinished = ::releaseTaskAlertsIfIdle,
        )
    }
    private val skillGateway by lazy {
        AssistantSkillGateway(
            object : AssistantSkillTransport {
                override val supportsSkills: Boolean
                    get() = nexusClient?.let { client ->
                        client.supportsSkills && client.hasCapability(PluginCapability.SKILLS_CLIENT)
                    } == true

                override fun requestCatalog(): Boolean =
                    nexusClient?.requestSkillCatalog() == NexusSdkResult.SENT

                override fun invoke(request: SkillInvokeRequest): Boolean =
                    nexusClient?.invokeSkill(request) == NexusSdkResult.SENT

                override fun cancel(session: String, requestKey: String): Boolean =
                    nexusClient?.cancelSkill(session, requestKey) == NexusSdkResult.SENT

                override fun closeSession(session: String): Boolean =
                    nexusClient?.closeSkillSession(session) == NexusSdkResult.SENT
            },
        )
    }

    // Plugin operations exist only for the turn that looked them up.
    @Volatile private var turnSkillTools: List<AssistantToolDefinition> = emptyList()
    private var skillSession: String? = null
    private val fallbackSkillSession by lazy { skillSessionFor(null) }

    @Volatile private var tapEscalation: TapEscalation? = null

    private fun canGoLive() = authStore.voiceMode == VoiceMode.TAP && liveLinked(currentLinkState) &&
        !authStore.liveKey().isNullOrBlank()

    private val assistantToolRegistry by lazy {
        AssistantToolRegistry(
            definitions = listOf(
                startLiveTool(::canGoLive) { tapEscalation },
                TakePhotoTool(createTakePhotoToolCapabilities()),
                RenderTemplateTool(inkPageToolRuntime, inkTemplateLoader),
                RenderInkPageTool(inkPageToolRuntime),
                SearchWorkspaceTool { hasActiveTurn },
                ViewWorkspacePageTool { hasActiveTurn },
            ) +
                assistantProductivityTools(
                    noteStore = noteStore,
                    reminderStore = reminderStore,
                    reminderScheduler = reminderScheduler,
                ) + assistantCalendarTools(calendarGateway) + assistantAgentTaskTools(
                    managerProvider = { agentTaskManager },
                    store = agentTaskStore,
                    enabled = authStore::subAgentEnabled,
                    webAccess = ::subAgentWebAccess,
                ),
            sessionContext = ::assistantToolSessionContext,
            progressReporter = { label ->
                // Tool labels name the step only, never its arguments or result.
                Log.i(TAG, "tool step: $label")
                uiController.showTransient(label)
            },
            observeTool = { tapEscalation?.observeTool(it) },
            dynamicDefinitions = { turnSkillTools },
        )
    }
    private val openAiCompatClients by lazy {
        ProviderCatalog.presets.associate { preset ->
            preset.id to OpenAiCompatApiClient(
                preset = preset,
                apiKeyProvider = { authStore.providerApiKey(preset.id) },
                baseUrlProvider = { authStore.providerBaseUrl(preset.id) },
                effortProvider = { authStore.providerEffort(preset.id) },
                backendProvider = { authStore.providerBackend(preset.id) },
                modelInfoProvider = { model -> authStore.availableModels(preset.id).firstOrNull { it.id == model } },
            )
        }
    }
    private val openAiCompatProviders by lazy {
        ProviderCatalog.presets.map { preset ->
            OpenAiCompatProvider(
                preset = preset,
                apiClient = checkNotNull(openAiCompatClients[preset.id]),
                apiKeyConfigured = { !authStore.providerApiKey(preset.id).isNullOrBlank() },
                toolRegistry = assistantToolRegistry,
                modelProvider = { authStore.providerModel(preset.id) },
                supportsVision = { providerSupportsPhotos(preset.id) },
                backendProvider = { authStore.providerBackend(preset.id) },
            )
        }
    }
    private val chatGptCodexClient by lazy {
        ChatGptCodexApiClient(
            tokenProvider = authStore::oauthTokens,
            refreshTokens = {
                CodexChatGptOAuth.refreshStoredTokens(applicationContext)
            },
            modelsProvider = { authStore.cachedModelCatalog(CodexAuthStore.CHATGPT_PROVIDER_ID)?.models.orEmpty() },
        )
    }
    private val chatGptCodexProvider by lazy {
        ChatGptCodexProvider(
            apiClient = chatGptCodexClient,
            oauthConfigured = { authStore.oauthTokens() != null },
            toolRegistry = assistantToolRegistry,
            modelProvider = authStore::chatGptModel,
            reasoningEffortProvider = authStore::chatGptReasoningEffort,
        )
    }
    private val providerRouter by lazy {
        ProviderRouter(
            providers = listOf(chatGptCodexProvider) + openAiCompatProviders,
            defaultProviderId = ProviderCatalog.openAi.id,
        )
    }
    private val transcriber by lazy { OpenAiTranscriber(authStore::apiKey) }

    private var surface: NexusSurfaceSession? = null
    private var pendingNoteEntry = false
    private var inkSurface: NexusInkSurfaceSession? = null
    private var pendingInkShow: PendingInkShow? = null
    private var inkSurfaceActive = false
    private var inkShownRequestId: String? = null
    private var speechSession: NexusSpeechSession? = null
    private var audioSession: NexusAudioCallbacks? = null
    private var sdkAudio: NexusAudioSession? = null
    private val microphoneLease = AssistantAudioLease(
        acquire = { callbacks ->
            sdkAudio = nexusAudioSession(callbacks)
            sdkAudio?.start() ?: NexusSdkResult.CAPABILITY_NOT_AVAILABLE
        },
        release = { sdkAudio?.stop() },
    )
    private var snapshotSession: NexusSnapshotSession? = null
    private var ttsSession: NexusTtsSession? = null
    private var activeTtsUtteranceId: String? = null
    private var captureGeneration = 0L
    private var customBackendProbeAttempted = false
    private var captureActive = false
    private var fallbackTranscribePending = false

    /** The recorded fallback audio is at the transcription service, not yet a question. */
    private var fallbackTranscriptionInFlight = false
    private var fallbackStopJob: Job? = null
    private var audioFormat: NexusAudioFormat? = null
    private var pcmBuffer = ByteArrayOutputStream()
    private var pipelineJob: Job? = null
    private var currentRequestId: String? = null
    private var currentAssistantGeneration: Long? = null
    private var photoCapturedRequestId: String? = null
    private var photoJpegForCompletedTurn: ByteArray? = null
    private var currentLinkState = 0
    private val captureTriggerGate = AssistantCaptureTriggerGate()
    private val answerSpeaker = AssistantAnswerSpeaker(
        // A bound reference here would read authStore while the service is still
        // being constructed, before it has a base context to build one from.
        enabled = { authStore.speakAnswers() },
        speak = ::speakAnswer,
    )
    private val ttsCallbacks = object : NexusTtsCallbacks {
        // The band outlives the voice, never the other way round: only this utterance may hold it,
        // so a stale one finishing cannot extend the answer that replaced it.
        override fun onTtsStarted(utteranceId: String) {
            if (utteranceId != activeTtsUtteranceId) return
            uiController.onAnswerSpeechStarted()
        }

        override fun onTtsDone(utteranceId: String, reason: NexusTtsDoneReason) {
            if (utteranceId != activeTtsUtteranceId) return
            activeTtsUtteranceId = null
            pages.speechPage = null
            uiController.onAnswerSpeechFinished()
        }
    }
    private val uiController = AssistantUiController(
        scope = serviceScope,
        renderer = object : AssistantUiRenderer {
            override val supportsNoticeSurface: Boolean
                get() = nexusClient?.supportsNoticeSurface == true

            override fun showNotice(notice: NexusNotice): NexusSdkResult =
                nexusClient?.showNotice(notice) ?: NexusSdkResult.NOT_REGISTERED

            override fun updateNotice(update: NexusNoticeUpdate): NexusSdkResult =
                nexusClient?.updateNotice(update) ?: NexusSdkResult.NOT_REGISTERED

            override fun hideNotice(): NexusSdkResult =
                nexusClient?.hideNotice() ?: NexusSdkResult.NOT_REGISTERED

            override fun showCard(
                lines: List<String>,
                forceShow: Boolean,
                footer: String?,
                contentKey: String?,
            ): NexusSdkResult = renderCard(lines, forceShow, footer, contentKey)

            override val supportsQuestionField: Boolean
                get() = nexusClient?.supportsEditableSurface == true

            override val chosenInputMode: AssistantInputMode
                get() = authStore.inputMode()

            override fun showQuestionField(
                field: EditableSurfaceField,
                footer: String,
                onRejected: (code: String) -> Unit,
            ): NexusSdkResult = renderQuestionField(field, footer, onRejected)

            override fun hideCard(): NexusSdkResult =
                surface?.hide() ?: NexusSdkResult.NOT_REGISTERED
        },
        cancelPipeline = { pages.closeTapSession(::cancelPipeline) },
        resetCapture = { pages.closeTapSession(::resetCapture) },
        canGoLive = ::canGoLive,
        sessionBusy = {
            captureActive || pipelineJob?.isActive == true || snapshotSession != null ||
                confirmationFlow.commitInFlight
        },
        answerSpeaking = { activeTtsUtteranceId != null },
        stopSpeech = { stopAnswerSpeech() },
        onConfirmationLost = { confirmationFlow.onBandLost() },
        onNoticeExpired = ::releaseTaskAlertsIfIdle,
    )

    override fun onCreate() {
        super.onCreate()
        debugInstance = this
        unwatchThreads = threadStore.addListener { refreshPages() }
        unwatchTasks = agentTaskStore.addListener { refreshPages() }
        unwatchAccount = authStore.watchChatGptAuthChanges(::refreshPages)
        serviceScope.launch { loadPages() }
        scheduleAccountContextSyncIfStale()
    }

    private val agentTaskHost = object : AgentTaskManager.Host {
        override val isApproved: Boolean
            get() = nexusClient?.isApproved == true

        override val isSessionOpen: Boolean
            get() = hasActiveTurn || live != null

        override val hasActiveBand: Boolean
            get() = confirmationGate.isPresented || confirmationFlow.commitInFlight || uiController.hasActiveNotice()

        override val supportsNoticeSurface: Boolean
            get() = nexusClient?.supportsNoticeSurface == true

        override val supportsLauncherInteractive: Boolean
            get() = nexusClient?.supportsLauncherInteractive() == true

        override fun holdOngoingWork(): Boolean =
            (isNexusOngoingWorkHeld || holdNexusOngoingWork()).also { agentHold = it }

        override fun releaseOngoingWork() {
            agentHold = false
            if (live == null && pageTurn == null) releaseNexusOngoingWork()
        }

        override fun startActivity(activity: NexusActivity): NexusSdkResult =
            if (live != null) NexusSdkResult.CAPABILITY_NOT_AVAILABLE
            else nexusClient?.startActivity(activity) ?: NexusSdkResult.NOT_REGISTERED

        override fun updateActivity(activity: NexusActivity, significant: Boolean): NexusSdkResult =
            if (live != null) NexusSdkResult.CAPABILITY_NOT_AVAILABLE
            else nexusClient?.updateActivity(activity, significant = significant) ?: NexusSdkResult.NOT_REGISTERED

        override fun endActivity(): NexusSdkResult =
            if (live != null) NexusSdkResult.CAPABILITY_NOT_AVAILABLE
            else nexusClient?.endActivity() ?: NexusSdkResult.NOT_REGISTERED

        override fun showNotice(notice: NexusNotice): NexusSdkResult =
            nexusClient?.showNotice(notice) ?: NexusSdkResult.NOT_REGISTERED

        override fun hideNotice(): NexusSdkResult =
            nexusClient?.hideNotice() ?: NexusSdkResult.NOT_REGISTERED
    }

    private fun subAgentWebAccess(): SubAgentWebAccess =
        SubAgentWebAccess.of(authStore, authStore.subAgentProviderId() ?: selectedProviderId())

    private fun createSubAgentRunner(): LocalProviderSubAgentRunner = LocalProviderSubAgentRunner(
        authStore = authStore,
        fallbackMainProviderId = ::selectedProviderId,
        providerFactory = { target, toolRegistry ->
            if (target.providerId == CodexAuthStore.CHATGPT_PROVIDER_ID) {
                val expectedAccount = target.accountScope
                val apiClient = ChatGptCodexApiClient(
                    tokenProvider = authStore::oauthTokens,
                    refreshTokens = {
                        if (expectedAccount != null && authStore.chatGptAccountId() != expectedAccount) {
                            throw IllegalStateException("ChatGPT account changed.")
                        }
                        CodexChatGptOAuth.refreshStoredTokens(applicationContext)
                    },
                    modelsProvider = {
                        authStore.cachedModelCatalog(CodexAuthStore.CHATGPT_PROVIDER_ID)?.models.orEmpty()
                    },
                )
                ChatGptCodexProvider(
                    apiClient = apiClient,
                    oauthConfigured = { authStore.oauthTokens() != null },
                    toolRegistry = toolRegistry,
                    modelProvider = { target.modelId },
                    reasoningEffortProvider = { target.reasoningEffort },
                    maxToolRounds = LocalProviderSubAgentRunner.SUBAGENT_MAX_TOOL_ROUNDS,
                    toolBudgetMs = LocalProviderSubAgentRunner.SUBAGENT_TOOL_BUDGET_MS,
                    maxExecutedCalls = LocalProviderSubAgentRunner.SUBAGENT_MAX_EXECUTED_CALLS,
                )
            } else {
                val preset = ProviderCatalog.requirePreset(target.providerId)
                val apiClient = OpenAiCompatApiClient(
                    preset = preset,
                    apiKeyProvider = { authStore.providerApiKey(preset.id) },
                    baseUrlProvider = { authStore.providerBaseUrl(preset.id) },
                    effortProvider = { target.reasoningEffort },
                    backendProvider = { authStore.providerBackend(preset.id) },
                    modelInfoProvider = { model ->
                        authStore.availableModels(preset.id).firstOrNull { it.id == model }
                    },
                )
                OpenAiCompatProvider(
                    preset = preset,
                    apiClient = apiClient,
                    apiKeyConfigured = { !authStore.providerApiKey(preset.id).isNullOrBlank() },
                    toolRegistry = toolRegistry,
                    modelProvider = { target.modelId },
                    supportsVision = { false },
                    backendProvider = { authStore.providerBackend(preset.id) },
                    maxToolRounds = LocalProviderSubAgentRunner.SUBAGENT_MAX_TOOL_ROUNDS,
                    toolBudgetMs = LocalProviderSubAgentRunner.SUBAGENT_TOOL_BUDGET_MS,
                    maxExecutedCalls = LocalProviderSubAgentRunner.SUBAGENT_MAX_EXECUTED_CALLS,
                )
            }
        },
        readOnlyBaseTools = {
            listOf(
                ListNotesTool(noteStore),
                SearchNotesTool(noteStore),
                ListRemindersTool(reminderStore),
                ListCalendarEventsTool(calendarGateway),
            )
        },
        openWorkspace = { SubAgentWorkspace(WorkspaceRuntime.get(applicationContext)) },
        skillGateway = skillGateway,
    )

    private var live: AssistantLiveController? = null
    private val pages = AssistantPageState<NexusPageRequest>(SystemClock::elapsedRealtime)
    private val pageTurn get() = pages.turn
    private val hasActiveTurn get() = isNexusSessionOpen || pageTurn != null
    private var unwatchThreads: (() -> Unit)? = null
    private var unwatchTasks: (() -> Unit)? = null
    private var unwatchAccount: (() -> Unit)? = null
    private val pageChanges = Channel<Unit>(Channel.CONFLATED)
    private var followUpThread: String? = null
    private var followUpFromPage = false
    private var livePublish: Job? = null
    private var goLiveId: String? = null
    private var agentHold = false
    private val liveWrites = Dispatchers.IO.limitedParallelism(1)

    private fun releaseTaskAlertsIfIdle() {
        if (agentTaskManagerLazy.isInitialized() && !agentTaskHost.isSessionOpen && !agentTaskHost.hasActiveBand) {
            agentTaskManager.onSessionClosed()
        }
    }

    private fun updateLiveConnection() {
        liveConnected.value = nexusClient?.isApproved == true && liveLinked(currentLinkState)
    }

    private fun startLive(fromTapTurn: Boolean = false, threadId: String? = null): Boolean {
        if (live != null) return true
        if (pageTurn != null && !fromTapTurn) return false
        val engine = authStore.liveEngine
        val key = authStore.liveKey(engine)
        if (key.isNullOrBlank() || !liveLinked(currentLinkState) || nexusClient?.isApproved != true) {
            val reason = if (key.isNullOrBlank()) "Add a ${engine.title} key in Live settings" else "Connect your glasses for Live"
            if (!fromTapTurn) nexusClient?.showNotice(NexusNotice(title = "Live unavailable", body = reason))
            return false
        }
        if (confirmationFlow.commitInFlight || confirmationGate.isPresented || pendingNoteEntry) return false
        val controller = beginLiveSession(
            hold = ::holdAssistantWork,
            attach = { attachLive(engine, key, threadId) },
            opened = { agentTaskManager.onSessionOpened() },
        ) ?: return false
        controller.start(currentLinkState)
        if (live === controller) pages.update({ it.threadId != null }, ::publishFrame)
        // Once Tap has been torn down, Live owns any startup error.
        return fromTapTurn || live === controller
    }

    private fun attachLive(engine: LiveEngine, key: String, threadId: String?): AssistantLiveController {
        goLiveId = null
        uiController.onClose()
        resetCapture()
        cancelPipeline()
        closeAnswerSpeechSession()
        clearInkSurface(hide = true)
        agentTaskManager.onActivityClosed()
        val host = LiveSessionHost(engine, key, authStore.liveModel, threadId)
        val transport = when (engine) {
            LiveEngine.GEMINI_LIVE -> GeminiLiveTransport()
            LiveEngine.OPENAI_REALTIME -> OpenAiRealtimeTransport()
        }
        val output = LiveAudioBridge(applicationContext) { if (live === host.controller) live?.routeChanged() }
        val controller = AssistantLiveController(serviceScope, host, transport, output, SystemClock::elapsedRealtime)
        host.controller = controller
        live = controller
        return controller
    }

    private inner class LiveSessionHost(
        val engine: LiveEngine,
        val key: String,
        val model: String,
        val requestedThread: String?,
    ) : LiveHost {
        lateinit var controller: AssistantLiveController
        private var lease: NexusAudioCallbacks? = null
        private var started = false
        // PluginSkillTool keeps the first 24 characters of the turn key.
        private val session = skillSessionFor(null).take(16)
        private var turnNumber = 1L
        private val owner = Any()
        private var workspace: WorkspaceController? = null
        private val enabled = authStore.liveVisionPolicy == LiveVisionPolicy.ON_REQUEST

        override fun interactive() = nexusClient?.supportsLauncherInteractive() == true
        override fun supportsTools() = nexusClient?.supportsComposerTools() == true

        override fun microphone(): Boolean {
            val callbacks = object : NexusAudioCallbacks {
                override fun onAudioStarted(format: NexusAudioFormat) {
                    if (live !== controller) {
                        microphoneLease.stop(this)
                        return
                    }
                    if (format.sampleRate != 16000 || format.channels != 1 || !format.encoding.equals("pcm16le", true)) {
                        controller.stop("Unsupported microphone format")
                        return
                    }
                    controller.microphoneStarted()
                    detachLiveSurface()
                }

                override fun onAudioFrame(pcm: ByteArray, seq: Long, elapsedRealtimeMs: Long) {
                    if (live === controller) controller.microphoneFrame(pcm)
                }

                override fun onAudioStopped(reason: NexusAudioStopReason) {
                    if (live === controller) controller.stop(liveMicrophoneError(reason))
                }
            }
            lease = callbacks
            return microphoneLease.start(callbacks) == NexusSdkResult.SENT
        }

        override fun activity(model: NexusActivity, significant: Boolean): Boolean {
            if (started) return nexusClient?.updateActivity(model, significant = significant) == NexusSdkResult.SENT
            started = nexusClient?.startActivity(model) == NexusSdkResult.SENT
            return started
        }

        private val privacy = LivePrivacyCue(SystemClock::elapsedRealtime, { model ->
            (if (model == null) nexusClient?.hidePin() else nexusClient?.showPin(model)) == NexusSdkResult.SENT
        })

        override fun pin(model: NexusPin?) = privacy.camera(model)
        override fun microphoneCue(active: Boolean) = privacy.microphone(active)

        override fun notice(model: NexusNotice) =
            nexusClient?.showNotice(model) ?: NexusSdkResult.NOT_REGISTERED

        override fun updateNotice(update: NexusNoticeUpdate) =
            nexusClient?.updateNotice(update) ?: NexusSdkResult.NOT_REGISTERED

        override fun hideNotice() = nexusClient?.hideNotice() ?: NexusSdkResult.NOT_REGISTERED

        override fun statusChanged(status: LiveStatus) {
            liveStatus.value = status
        }

        override fun publish(status: LiveStatus) {
            liveStatus.value = status
            if (livePublish?.isActive == true) return
            livePublish = serviceScope.launch {
                delay(500)
                if (live === controller) pages.update({ it.isLiveRelated() }, ::publishFrame)
            }
        }

        override fun cameraAllowed() = enabled && authStore.liveVisionPolicy == LiveVisionPolicy.ON_REQUEST &&
            nexusClient?.hasCapability(PluginCapability.CAMERA) == true

        override fun supportsStream() = nexusClient?.supportsVisionStream() == true

        override fun openStream(frame: (ByteArray) -> Unit, state: (NexusVisionStopReason?) -> Unit): LiveStream? {
            val client = nexusClient ?: return null
            val forward = frame
            val stream = client.nexusVisionStreamSession(object : NexusVisionStreamCallbacks {
                override fun onStarted() {
                    serviceScope.launch { if (live === controller) state(null) }
                }

                override fun onFrame(frame: VisionStreamContract.Frame, jpeg: ByteArray) {
                    serviceScope.launch { if (live === controller) forward(jpeg) }
                }

                override fun onStopped(reason: NexusVisionStopReason) {
                    serviceScope.launch { if (live === controller) state(reason) }
                }
            })
            when (stream.start()) {
                NexusSdkResult.SENT -> Unit
                NexusSdkResult.SURFACE_BUSY -> state(NexusVisionStopReason.BUSY)
                NexusSdkResult.CAPABILITY_NOT_AVAILABLE -> state(NexusVisionStopReason.UNSUPPORTED)
                else -> return null
            }
            return LiveStream { stream.stop() }
        }

        override suspend fun capture(): ByteArray? {
            if (snapshotSession != null || !privacy.beforeCapture()) return null
            val photo = captureSnapshotJpeg() as? TakePhotoCaptureResult.Captured ?: return null
            return liveJpeg(photo.jpeg)
        }

        override suspend fun prepare(vision: LiveVisionController, fullDuplex: Boolean): LiveSetup {
            val keep = authStore.keepConversation()
            val thread = if (keep) withContext(liveWrites) {
                conversationThreading.selectedThread(requestedThread, authStore.conversationIdleWindowMinutes())
            } else null
            val threadId = requestedThread ?: thread?.id ?: threadStore.newThreadId()
            val memory = AssistantSkillMemory().apply { beginTurn(threadId) }
            val catalog = GatedSkillOperations.modelOffer(skillGateway.catalog(), confirmable = false)
            val operations = catalog.map { (entry, _) ->
                PluginSkillTool(entry, skillGateway, { session }, { "$session:$turnNumber" }, memory)
            }
            val local = WorkspaceRuntime.get(applicationContext)
            currentCoroutineContext().ensureActive()
            workspace = local
            local.attach(owner)
            val context = local.contextForQuestion("", "")
            val search = if (context.enabled) LiveWorkspace(context.turn, local::nextLiveTurn) else null
            val registry = AssistantToolRegistry(
                definitions = assistantProductivityTools(noteStore, reminderStore, reminderScheduler) +
                    assistantCalendarTools(calendarGateway) + listOfNotNull(search, endLiveTool) +
                    if (cameraAllowed()) liveCameraTools(vision) else emptyList(),
                sessionContext = { AssistantToolSessionContext(active = live === controller) },
                dynamicDefinitions = { operations },
            )
            val tools = LiveToolAdapter(registry, memory, search) { turnNumber++ }
            val prompt = NexusAgentPolicy.buildSystemPrompt(
                customPrompt = authStore.customSystemPrompt(), currentDateTime = ZonedDateTime.now(),
                memory = authStore.combinedAssistantContextForPrompt(),
                availableToolNames = tools.names, workspaceEnabled = SEARCH_WORKSPACE_TOOL_NAME in tools.names,
            )
            val config = LiveConfig(key, model, liveInstructions(prompt, thread?.messages.orEmpty(), "start_vision" in tools.names),
                fullDuplex, tools.declarations(engine), voice = authStore.liveVoice(engine))
            return LiveSetup(config, tools, tools::valid) { user, answer, image ->
                if (keep && authStore.keepConversation()) serviceScope.launch(liveWrites) {
                    runCatching { threadStore.appendTurn(threadId, user, answer, hadPhoto = image) }
                }
            }
        }

        override fun ended(error: String?) {
            if (live !== controller) return
            live = null
            liveStatus.value = null
            livePublish?.cancel()
            pages.update({ frame ->
                if (frame.key.page == LIVE_PAGE) frame.ended = controller.page()
                frame.isLiveRelated() || frame.threadId != null
            }, ::publishFrame)
            nexusClient?.hideNotice()
            if (started) nexusClient?.endActivity()
            if (error != null) notice(NexusNotice(title = "Live ended", body = error))
            lease?.let(microphoneLease::stop)
            endLiveSession(isNexusSessionOpen, surface, { nexusSurfaceSession(SURFACE_ID) }, { it.hide() }) {
                surface = null
                workspace?.detach(owner)
                skillGateway.closeSession(session)
                if (!agentHold) {
                    releaseNexusOngoingWork()
                    if (isNexusSessionOpen) stopNexusSessionForeground()
                }
                agentTaskManager.restoreActivity()
                releaseTaskAlertsIfIdle()
            }
        }
    }

    private fun detachLiveSurface() {
        if (surface?.detach() == NexusSdkResult.SENT) surface = null
    }

    override fun onNexusBackground() {
        surface = null
        inkSurface = null
    }

    private fun refreshPages() {
        pageChanges.trySend(Unit)
    }

    private suspend fun loadPages() {
        withContext(Dispatchers.IO) {
            agentTaskStore.recoverOrphanedLocalTasks()
            agentTaskStore.purgeStaleChatGptTasks(authStore)
        }
        refreshPages()
        for (change in pageChanges) {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    val account = authStore.chatGptAccountId()
                    val tasks = agentTaskStore.tasks().filter {
                        it.providerId != CodexAuthStore.CHATGPT_PROVIDER_ID || (account != null && account == it.accountScope)
                    }
                    AssistantPageState.Snapshot(threadStore.threads(), tasks, !authStore.liveKey().isNullOrBlank(), authStore.voiceMode)
                }
                pages.loaded(snapshot, ::publishFrame)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Assistant page refresh failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun page(frame: Frame<NexusPageRequest>, floor: Long = 0): NexusPage.Content {
        val revision = pages.next(floor)
        val interactive = nexusClient?.supportsLauncherInteractive() == true
        val pageId = frame.key.page
        val id = frame.threadId
        return when {
            pageId == ASSISTANT_MAIN_PAGE && !interactive -> live?.page(pageId = pageId)?.copy(revision = revision)
                ?: assistantEntryPage(revision - 1, pages.snapshot?.mode ?: VoiceMode.TAP, pages.configured).copy(live = true)
            pageId == ASSISTANT_MAIN_PAGE -> AssistantPages.main(revision, pages.threads, pages.tasks.orEmpty(), liveStatus.value, pages.configured)
            pageId == LIVE_PAGE -> live?.page()?.copy(revision = revision) ?: frame.ended?.copy(revision = revision)
                ?: AssistantPages.live(revision, "ended", null, emptyList(), interactive, false)
            pageId == AssistantPages.THREADS -> AssistantPages.threads(revision, pages.threads)
            id != null -> {
                val thread = frame.local ?: pages.thread(id)
                if (thread == null && pageId != AssistantPages.NEW) AssistantPages.placeholder(revision, pages.threads == null)
                else AssistantPages.thread(revision, id, thread,
                    pages.configured && nexusClient?.supportsComposerTools() == true, interactive,
                    liveActive = live != null, keepConversation = pageId != AssistantPages.NEW || authStore.keepConversation())
            }
            pageId == AssistantPages.TASKS -> AssistantPages.tasks(revision, pages.tasks)
            else -> {
                val task = pages.tasks?.find { AssistantPages.TASK + it.id == pageId }
                if (task == null) AssistantPages.placeholder(revision, pages.tasks == null)
                else AssistantPages.task(revision, task)
            }
        }
    }

    private fun readTask(frame: Frame<NexusPageRequest>) {
        val task = pages.tasks?.find { AssistantPages.TASK + it.id == frame.key.page } ?: return
        if (task.unread && task.status.isTerminal) serviceScope.launch(Dispatchers.IO) { agentTaskStore.markRead(task.id) }
    }

    private fun publishFrame(frame: Frame<NexusPageRequest>) {
        val content = page(frame)
        frame.publishIfChanged(content) {
            nexusClient?.publishPage(frame.request, content) == NexusSdkResult.SENT
        }
        if (!frame.dirty) readTask(frame)
    }

    override fun onNexusPageRequest(request: NexusPageRequest): NexusPage {
        val id = request.pageId
        if (id !in setOf(ASSISTANT_MAIN_PAGE, LIVE_PAGE, AssistantPages.NEW, AssistantPages.THREADS, AssistantPages.TASKS) &&
            !id.startsWith(AssistantPages.THREAD) && !id.startsWith(AssistantPages.TASK)
        ) return NexusPage.Unavailable
        val key = Key(request.sessionGeneration, request.frameIndex, id)
        val frame = pages.open(key, request, request.reason != NexusPageRequestReason.OPEN)
        if (id == ASSISTANT_MAIN_PAGE) refreshPages()
        return page(frame, request.minimumRevision ?: 0).also(frame::published)
    }

    override fun onNexusPageAction(action: NexusPageAction): NexusPageResult {
        val key = Key(action.sessionGeneration, action.frameIndex, action.pageId)
        return pages.action(key, action.invocationId) { frame -> handleAction(frame, action) }
    }

    private fun handleAction(frame: Frame<NexusPageRequest>, action: NexusPageAction): NexusPageResult {
        val key = frame.key
        val id = frame.threadId
        val command = action.actionId
        if (id != null && key.page != AssistantPages.NEW && pages.thread(id) == null) return NexusPageResult.stale()
        when {
            command == "send" || command == "live-send" -> {
                val text = action.text?.trim()?.takeIf(String::isNotEmpty)
                if (action.mode != NexusPageActionMode.COMPOSE || text == null) return NexusPageResult.rejected()
                val accepted = if (command == "send") id != null && sendQuestion(id, text)
                    else key.page == LIVE_PAGE && live?.ask(text) == true
                if (!accepted) return NexusPageResult.rejected("Assistant busy", NexusPageResult.CODE_NOT_SENT)
            }
            command == "go-live" -> {
                if (live != null || pipelineJob?.isActive == true || !startLive(threadId = id)) return NexusPageResult.rejected()
                if (id != null) pages.consume(id)
            }
            command.startsWith(AssistantPages.STOP) -> {
                val taskId = command.removePrefix(AssistantPages.STOP)
                val running = pages.tasks?.any { it.id == taskId && it.status.isRunning } == true
                if (key.page != AssistantPages.TASK + taskId || !running) return NexusPageResult.stale()
                if (agentTaskManager.cancel(taskId) !is AgentTaskCancelResult.Cancelled) return NexusPageResult.stale()
                return NexusPageResult.done("Stopped")
            }
            else -> if (live?.command(command) != true) return NexusPageResult.rejected()
        }
        return NexusPageResult.done(replacement = page(frame, action.revision))
    }

    override fun onNexusPageVisibility(visibility: NexusPageVisibility) {
        val key = Key(visibility.sessionGeneration, visibility.frameIndex, visibility.pageId)
        val frame = pages.visibility(key, visibility.visible, visibility.leaseDurationMs) ?: return
        if (frame.dirty) publishFrame(frame) else readTask(frame)
    }

    override fun onNexusPageClosed(closed: NexusPageClosed) {
        val key = Key(closed.sessionGeneration, closed.frameIndex, closed.pageId)
        if (closed.reason == "link_lost") {
            pages.expireFrame(key)
            return
        }
        pages.close(key, uiController.hasActiveNotice(), ::stopAnswerSpeech)
    }

    override fun onNexusRegistrationState(result: Int) {
        updateLiveConnection()
        if (result != PluginRegistrationResult.APPROVED) {
            if (pageTurn != null) {
                cancelPipeline()
                if (!isNexusSessionOpen) workspaceController?.detach(workspaceOwner)
                if (!agentHold) releaseNexusOngoingWork()
            }
            pages.clear()
            live?.stop()
        }
        if (result != PluginRegistrationResult.APPROVED && agentTaskManagerLazy.isInitialized()) {
            agentTaskManager.onRegistrationLost()
        }
    }

    override fun onNexusActivityCommand(command: NexusActivityCommand): NexusActivityCommandResult? =
        if (command.actionId.startsWith("live-")) {
            if (live?.command(command.actionId) == true) NexusActivityCommandResult.done()
            else NexusActivityCommandResult.rejected()
        } else {
            agentTaskManagerLazy.takeIf(Lazy<*>::isInitialized)?.value?.onActivityCommand(command)
                ?: super.onNexusActivityCommand(command)
        }

    override fun onNexusActivityAction(id: String) {
        if (live?.command(id) == true) return
        if (agentTaskManagerLazy.isInitialized() && agentTaskManager.onActivityAction(id)) return
        super.onNexusActivityAction(id)
    }

    override fun onNexusActivityClosed(reason: String) {
        if (live != null) {
            if (reason == "max-duration" || reason == "disconnect") live?.stop()
            return
        }
        if (agentTaskManagerLazy.isInitialized()) agentTaskManager.onActivityClosed()
    }

    override fun onNexusOpen() = onNexusOpen(PluginOpenTypes.OPEN)

    /**
     * A launcher pick listens at once: the wearer came here to ask, not to be told to press a
     * button — which, with the takeover paused, would open Rokid's assistant anyway. The assist
     * button path keeps its hint: its follow-up message carries the gesture and starts capture.
     */
    override fun onNexusOpen(openType: String) {
        live?.let { controller ->
            // Re-acknowledge opens without detaching a second time: BACKGROUND releases snapshots.
            if (controller.awaitingMicrophone && surface == null) surface = nexusSurfaceSession(SURFACE_ID)
            controller.reopened()
            return
        }
        surface = nexusSurfaceSession(SURFACE_ID)
        inkSurface = nexusInkSurfaceSession(INK_SURFACE_ID)
        if (authStore.voiceMode == VoiceMode.LIVE &&
            (openType == PluginOpenTypes.OPEN || openType == PluginOpenTypes.AI_ASSIST)
        ) {
            if (pageTurn != null) {
                showBusy()
                surface?.hide()
                return
            }
            if (startLive()) return
        }
        agentTaskManager.onSessionOpened()
        val anchored = openType == PluginOpenTypes.OPEN && uiController.onLauncherOpen()
        if (!anchored) uiController.onOpen()
        // A re-delivered open can land mid-question. The mic keeps what the wearer is saying —
        // stopping it would drop the utterance for nothing — so the band it had comes back,
        // instead of the reset leaving a stale one to expire over work still under way.
        uiController.resumeInFlight(
            capturing = captureActive,
            transcribing = fallbackTranscribePending || fallbackTranscriptionInFlight,
        )
        scheduleAccountContextSyncIfStale()
        if (anchored) startLauncherCapture()
        scheduleWorkspaceCheck()
    }

    override fun onNexusClose() {
        goLiveId = null
        live?.stop()
        workspaceOpenJob?.cancel()
        captureTriggerGate.resetSession()
        pages.closeTapSession {
            resetCapture()
            workspaceController?.detach(workspaceOwner)
            uiController.onClose()
            confirmationGate.drop()
            cancelPipeline()
            clearInkSurface(hide = true)
            closeAnswerSpeechSession()
            // The SDK still reports the session open inside this callback.
            if (agentTaskManagerLazy.isInitialized()) agentTaskManager.onSessionClosed()
        }
        inkSurface = null
        surface = null
    }

    override fun onNexusInput(event: NexusInputEvent) {
        if (live != null) return
        if (event.action != KeyEvent.ACTION_DOWN) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> when {
                // Only reaches here when no band of ours is up to take Back first.
                uiController.isTyping -> uiController.endTyping(AssistantTypingEnd.CANCELLED)
                else -> closeSurface()
            }
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER,
            -> if (uiController.isAnchored && !captureActive && pipelineJob?.isActive != true) {
                startLauncherCapture()
            }
        }
    }

    private fun closeSurface() {
        pages.closeTapSession(::cancelPipeline)
        resetCapture()
        pendingNoteEntry = false
        surface?.hide()
        uiController.onSurfaceHidden()
    }

    /** A launcher pick, or a tap on the anchor card: one capture, ended by the voice detector. */
    private fun startLauncherCapture() {
        if (!captureTriggerGate.claimGestureOpen(UUID.randomUUID().toString())) return
        startCaptureOnce()
        captureTriggerGate.onButtonStop()
    }

    override fun onNexusLinkState(state: Int) {
        currentLinkState = state
        updateLiveConnection()
        if (state and (LinkStateBits.CXR_CONTROL_UP or LinkStateBits.SPP_DATA_UP) == 0) {
            pages.expireVisibility()
            uiController.retireConfirmation()
            releaseTaskAlertsIfIdle()
        }
        live?.link(state)
    }

    /**
     * The wearer typed a note directly — no model call, no STT, works even
     * without an AI provider configured. Triggered from [requestNewNote];
     * [pendingNoteEntry] disambiguates this from the typed question, which
     * uses the same [SURFACE_ID] card.
     */
    override fun onNexusSurfaceTextCommitted(surfaceId: String, text: String, cancelled: Boolean) {
        if (uiController.isTyping) {
            // The wire id round-trips as "pluginId:localSurfaceId".
            if (surfaceId.substringAfter(':', surfaceId) != SURFACE_ID) return
            onQuestionTyped(text, cancelled)
            return
        }
        if (!pendingNoteEntry) return
        pendingNoteEntry = false
        surface?.hide()
        uiController.onSurfaceHidden()
        if (cancelled) return
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val result = runCatching { noteStore.save(text = trimmed) }.getOrNull()
        // Never log `result` itself: AssistantNoteSaveResult.Saved's generated toString()
        // serializes the wearer's private note title and full text into logcat.
        val status = when (result) {
            is AssistantNoteSaveResult.Saved -> if (result.textTruncated) "saved_truncated" else "saved"
            AssistantNoteSaveResult.Full -> "rejected_full"
            null -> "failed"
        }
        Log.i(TAG, "typed note save status=$status")
    }

    override fun onNexusNoticeClosed(reason: NexusNoticeCloseReason) {
        if (live != null) {
            live?.noticeClosed(reason)
            return
        }
        goLiveId = null
        if (reason == NexusNoticeCloseReason.USER) stopAnswerSpeech()
        if (agentTaskManagerLazy.isInitialized()) agentTaskManager.onNoticeClosed(reason)
        uiController.onNoticeClosed(reason)
        releaseTaskAlertsIfIdle()
    }

    override fun onNexusNoticeInput(event: NexusInputEvent) {
        live?.noticeTapped()
    }

    /**
     * The Type chip the listening band offers once the wearer is past the tap that started it.
     * Ignored unless the band is still listening: a spoken question that finished a moment
     * before the tap landed has already gone to the model and wins.
     */
    override fun onNexusNoticeAction(id: String) {
        if (id.startsWith(AssistantSkillMemory.CHOICE_ACTION_PREFIX)) {
            onChoiceSelected(id)
            return
        }
        if (live != null) {
            live?.choose(id)
            return
        }
        if (id.startsWith("go-live:")) {
            if (captureActive && uiController.offersGoLive(id)) {
                // startLive closes the band and invalidates the capture before opening the Live mic.
                startLive()
            } else if (id == goLiveId && !captureActive && !uiController.isTyping) {
                goLiveId = null
                if (!startLive(threadId = followUpThread) && isNexusSessionOpen) surface?.hide()
            }
            return
        }
        if (agentTaskManagerLazy.isInitialized() && agentTaskManager.onNoticeAction(id)) return
        if (confirmationFlow.onAction(id)) {
            releaseTaskAlertsIfIdle()
            return
        }
        if (id != AssistantUiController.ACTION_TYPE) return
        if (!uiController.offersTyping || !captureActive) return
        // The generation bump inside drops a final transcript still in flight.
        resetCapture()
        uiController.beginTyping()
    }

    /**
     * A choice chip on the answer band. The selection travels as the chip's own action, bound to
     * the choices it was offered for, so no text, the model's included, can stand in for it; a
     * stale or replayed pick is dropped. It starts a new bounded turn like a spoken answer.
     */
    private fun onChoiceSelected(id: String) {
        skillMemory.routeChoice(id, followUpFromPage, followUpThread,
            admit = { origin -> !questionBusy() && (origin == null || holdAssistantWork()) },
            busy = { showBusy(rearmChoices = true) }, tap = ::launchAssistantPipeline, page = ::startPageQuestion)
    }

    private fun showBusy(rearmChoices: Boolean = false) {
        if (live != null || uiController.hasActiveNotice()) {
            val actions = if (rearmChoices) uiController.activeChoiceActions() else emptyList()
            nexusClient?.updateNotice(NexusNoticeUpdate(footer = "Assistant busy", actions = actions))
        } else {
            nexusClient?.showNotice(NexusNotice(body = "Assistant busy", ttlMs = 2_000, transient = true))
        }
    }

    override fun onNexusSkillCatalog(entries: List<SkillCatalogEntry>, errorCode: String?) {
        skillGateway.onCatalog(entries, errorCode)
    }

    override fun onNexusSkillResult(result: SkillResultEnvelope) {
        skillGateway.onResult(result)
    }

    /** Lands where a final transcript does: the typed question takes the same pipeline. */
    private fun onQuestionTyped(text: String, cancelled: Boolean) {
        if (cancelled) {
            uiController.endTyping(AssistantTypingEnd.CANCELLED)
            return
        }
        val question = normalizeTranscript(text)
        // Enter on an empty field — the Type tap's own bounce landing in the field it just
        // opened, or a stray temple tap — sends nothing, and the field stays open for typing.
        if (question.isEmpty()) return
        uiController.endTyping(AssistantTypingEnd.SUBMITTED)
        launchAssistantPipeline(question)
    }

    override fun onNexusInkReady(surfaceId: String) {
        if (surfaceId != INK_SURFACE_ID) return
        val pending = pendingInkShow
        if (pending == null || !isRenderInkSessionActive(pending.session)) {
            clearInkSurface(hide = true)
            return
        }
        pendingInkShow = null
        if (pending.continuation.isActive) {
            pending.continuation.resume(InkPageShowResult.Shown)
        }
    }

    override fun onNexusInkAction(surfaceId: String, actionId: String, dataset: JSONObject) {
        if (surfaceId != INK_SURFACE_ID) return
        Log.i(TAG, "ink action id=$actionId datasetFields=${dataset.length()}")
    }

    override fun onNexusInkClosed(surfaceId: String, reason: NexusInkCloseReason) {
        if (surfaceId != INK_SURFACE_ID) return
        Log.i(TAG, "ink closed reason=$reason")
        clearInkSurface(hide = false)
    }

    override fun onNexusInkError(surfaceId: String, problems: List<NexusInkProblem>) {
        if (surfaceId != INK_SURFACE_ID) return
        Log.w(TAG, "ink rejected codes=${problems.joinToString { it.code }}")
        inkSurfaceActive = false
        inkShownRequestId = null
        uiController.onSurfaceHidden()
        val pending = pendingInkShow
        pendingInkShow = null
        if (pending?.continuation?.isActive == true) {
            pending.continuation.resume(InkPageShowResult.Rejected(problems))
        }
    }

    override fun onNexusGlassesAiButton(active: Boolean) {
        if (live != null) return
        if (!isNexusSessionOpen) return
        if (active) {
            if (captureTriggerGate.claimButtonStart()) startCaptureOnce()
        } else {
            captureTriggerGate.onButtonStop()
        }
    }

    override fun onNexusMessage(path: String, id: String, payload: JSONObject) {
        if (live != null) {
            if (path == BusPaths.ERROR) live?.hubError(payload.optString("code"))
            return
        }
        if (path == BusPaths.ERROR) {
            val code = payload.optString("code")
            if (code == NoticeSurfaceContract.ERROR_NOTICE_RATE_LIMITED) {
                Log.w(TAG, "notice message rejected code=$code")
                uiController.onNoticeRejected()
            }
            return
        }
        if (path != AI_ASSIST_OPEN_PATH ||
            payload.optString("type") != AI_ASSIST_OPEN_TYPE ||
            !isNexusSessionOpen
        ) {
            return
        }
        val gestureId = payload.optString("gestureId")
        if (!captureTriggerGate.claimGestureOpen(gestureId)) return
        uiController.cancelLauncherHint()
        startCaptureOnce()
        if (!payload.optBoolean("buttonActive", true)) {
            captureTriggerGate.onButtonStop()
        }
    }

    override fun onDestroy() {
        unwatchTasks?.invoke()
        unwatchThreads?.invoke()
        unwatchAccount?.invoke()
        pages.clear()
        live?.stop()
        liveConnected.value = false
        if (agentTaskManagerLazy.isInitialized()) agentTaskManager.dispose()
        workspaceOpenJob?.cancel()
        workspaceController?.detach(workspaceOwner)
        if (debugInstance === this) debugInstance = null
        uiController.onClose()
        resetCapture()
        cancelPipeline()
        clearInkSurface(hide = true)
        closeAnswerSpeechSession()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startCaptureOnce() {
        // AI Assist also delivers a gesture after the open callback.
        if (pages.blocksLiveOpen(authStore.voiceMode)) {
            showBusy()
            if (isNexusSessionOpen) surface?.hide()
            return
        }
        goLiveId = null
        stopAnswerSpeech()
        uiController.retireConfirmation()
        when (askAction(captureActive, uiController.inputMode)) {
            AssistantAskAction.KEEP_LISTENING -> return
            // Type first was chosen while this capture listened: this ask means type, now.
            AssistantAskAction.STOP_AND_TYPE -> resetCapture()
            AssistantAskAction.START -> Unit
        }
        beginCapture()
    }

    private fun beginCapture() {
        // The assist button can land while a typed question is up; the spoken question wins.
        uiController.endTyping(AssistantTypingEnd.SUPERSEDED)
        uiController.beginGestureFlow()
        clearInkSurface(hide = true)
        if (captureActive) return
        if (!authStore.hasUsableAuth()) {
            resetCapture()
            uiController.showError(
                body = "Connect your ChatGPT account in settings",
                legacyForceShow = true,
            )
            return
        }

        if (pageTurn != null) {
            pages.answer("Cancelled", System.currentTimeMillis(), ::publishFrame)
            pages.finishTurn()
            if (!isNexusSessionOpen) workspaceController?.detach(workspaceOwner)
            if (live == null && !agentHold) releaseNexusOngoingWork()
        }
        cancelPipeline()
        // Type first: the question opens as a field and the microphone is never asked for.
        if (uiController.startQuestion()) return
        captureGeneration += 1
        val generation = captureGeneration
        captureActive = true
        fallbackTranscribePending = false
        fallbackStopJob?.cancel()
        fallbackStopJob = null
        audioFormat = null
        pcmBuffer = ByteArrayOutputStream()
        uiController.showListening(legacyForceShow = true)
        startSpeechCapture(generation)
    }

    private fun startSpeechCapture(generation: Long) {
        var createdSpeech: NexusSpeechSession? = null
        var finalDelivered = false
        val callbacks = object : NexusSpeechCallbacks {
            override fun onSpeechStarted(realtime: Boolean) {
                if (generation != captureGeneration || !captureActive) {
                    createdSpeech?.stop()
                    return
                }
                uiController.showListening()
            }

            override fun onSpeechState(state: NexusSpeechState) = Unit

            override fun onSpeechPartial(text: String) {
                if (generation != captureGeneration || !captureActive || finalDelivered) return
                uiController.showTranscript(text)
            }

            override fun onSpeechFinal(text: String) {
                if (generation != captureGeneration || !captureActive || finalDelivered) return
                val transcript = normalizeTranscript(text)
                if (transcript.isEmpty()) return
                finalDelivered = true
                launchAssistantPipeline(transcript)
            }

            override fun onSpeechStopped(
                reason: NexusSpeechStopReason,
                error: NexusSpeechError?,
            ) {
                if (speechSession === createdSpeech) speechSession = null
                if (generation != captureGeneration) return
                captureActive = false
                if (finalDelivered) return
                if (shouldUseRawCaptureFallback(reason)) {
                    startFallbackCapture(generation)
                    return
                }
                handleSpeechFailure(reason, error)
            }
        }
        val session = nexusSpeechSession(callbacks)
        createdSpeech = session
        speechSession = session
        val result = session?.start() ?: NexusSdkResult.CAPABILITY_NOT_AVAILABLE
        if (result != NexusSdkResult.SENT) {
            if (speechSession === session) speechSession = null
            if (generation != captureGeneration) return
            captureActive = false
            if (shouldUseRawCaptureFallback(result)) {
                startFallbackCapture(generation)
            } else {
                Log.w(TAG, "Hub speech start rejected: $result")
                uiController.showError("Speech unavailable. Try again.")
            }
        }
    }

    private fun startFallbackCapture(generation: Long) {
        if (generation != captureGeneration || captureActive) return
        captureActive = true
        fallbackTranscribePending = false
        audioFormat = null
        pcmBuffer = ByteArrayOutputStream()
        uiController.showListening()

        val callbacks = object : NexusAudioCallbacks {
            override fun onAudioStarted(format: NexusAudioFormat) {
                if (generation != captureGeneration || !captureActive) {
                    microphoneLease.stop(this)
                    return
                }
                val owner = this
                audioFormat = format
                fallbackStopJob?.cancel()
                fallbackStopJob = serviceScope.launch {
                    delay(FALLBACK_CAPTURE_DURATION_MS)
                    if (generation != captureGeneration ||
                        !captureActive ||
                        audioSession !== owner
                    ) {
                        return@launch
                    }
                    fallbackTranscribePending = true
                    uiController.showTransient(AssistantUiController.TRANSCRIBING_BODY)
                    microphoneLease.stop(owner)
                }
            }

            override fun onAudioFrame(
                pcm: ByteArray,
                seq: Long,
                elapsedRealtimeMs: Long,
            ) {
                if (generation != captureGeneration ||
                    !captureActive ||
                    fallbackTranscribePending
                ) {
                    return
                }
                pcmBuffer.write(pcm)
            }

            override fun onAudioStopped(reason: NexusAudioStopReason) {
                if (audioSession === this) audioSession = null
                if (generation != captureGeneration) return
                fallbackStopJob?.cancel()
                fallbackStopJob = null
                val shouldTranscribe =
                    fallbackTranscribePending && reason == NexusAudioStopReason.RELEASED
                fallbackTranscribePending = false
                captureActive = false
                if (shouldTranscribe) {
                    launchFallbackAssistantPipeline(
                        pcm = pcmBuffer.toByteArray(),
                        format = audioFormat,
                    )
                } else if (reason != NexusAudioStopReason.RELEASED) {
                    Log.w(TAG, "Fallback microphone stopped: $reason")
                    uiController.showError("Speech unavailable. Try again.")
                }
            }
        }
        audioSession = callbacks
        val result = microphoneLease.start(callbacks)
        if (result != NexusSdkResult.SENT) {
            if (audioSession === callbacks) audioSession = null
            if (generation != captureGeneration) return
            captureActive = false
            Log.w(TAG, "Fallback microphone start rejected: $result")
            uiController.showError(
                body = if (result == NexusSdkResult.CAPABILITY_NOT_GRANTED) {
                    "Grant Speech to text in Nexus settings."
                } else {
                    "Speech unavailable. Try again."
                },
            )
        }
    }

    private fun launchFallbackAssistantPipeline(
        pcm: ByteArray,
        format: NexusAudioFormat?,
    ) {
        if (pcm.isEmpty() || format == null) {
            uiController.showError("Didn't catch that")
            return
        }
        launchPipeline {
            fallbackTranscriptionInFlight = true
            val transcript = try {
                transcriber.transcribe(pcm, format).trim()
            } finally {
                fallbackTranscriptionInFlight = false
            }
            if (transcript.isEmpty()) {
                uiController.showError("Didn't catch that")
                return@launchPipeline TapTurnResult()
            }
            streamAssistantAnswer(transcript)
        }
    }

    private fun launchAssistantPipeline(transcript: String) {
        val normalized = normalizeTranscript(transcript)
        if (normalized.isEmpty()) {
            uiController.showError("Didn't catch that")
            return
        }
        launchPipeline {
            streamAssistantAnswer(normalized)
        }
    }

    private fun questionBusy() =
        pageTurn != null || pipelineJob?.isActive == true || live != null || captureActive || uiController.isTyping ||
            confirmationGate.isPresented || confirmationFlow.commitInFlight || pendingNoteEntry

    private fun holdAssistantWork(): Boolean {
        if (!isNexusOngoingWorkHeld && !holdNexusOngoingWork()) {
            releaseNexusOngoingWork()
            return false
        }
        return true
    }

    private fun sendQuestion(id: String, text: String): Boolean {
        if (questionBusy() || !holdAssistantWork()) return false
        startPageQuestion(id, text)
        return true
    }

    private fun startPageQuestion(id: String, text: String) {
        pages.beginTurn(id, text, System.currentTimeMillis())
        agentTaskManager.onSessionOpened()
        launchPipeline(id) {
            // Let the action result clear the draft before starting provider or workspace work.
            yield()
            stopAnswerSpeech()
            uiController.beginGestureFlow()
            val controller = WorkspaceRuntime.get(applicationContext)
            workspaceController = controller
            controller.attach(workspaceOwner)
            controller.refresh()
            streamAssistantAnswer(text, id)
        }
    }

    private fun launchPipeline(origin: String? = null, block: suspend () -> TapTurnResult) {
        goLiveId = null
        followUpThread = null
        followUpFromPage = false
        val turn = pageTurn
        pipelineJob?.cancel()
        uiController.retireConfirmation()
        val launched = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = block()
                if (pipelineJob !== currentCoroutineContext()[Job]) return@launch
                result.finish(
                    start = {
                        if (canGoLive() && !captureActive && !uiController.isTyping && hasActiveTurn) {
                            pipelineJob = null
                            startLive(fromTapTurn = true, threadId = origin)
                        } else false
                    },
                    answer = { text ->
                        if (origin != null && turn != null) {
                            pages.answer(text, System.currentTimeMillis(), ::publishFrame)
                            if (pages.reading(origin)) uiController.finishOnPage()
                            else showAnswer(text, event = result.pageEvent)
                        } else showAnswer(text)
                    },
                    error = ::showError,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Assistant pipeline failed: ${error.javaClass.simpleName}")
                showError(error.conciseProviderMessage("Request failed. Try again."))
            } finally {
                if (pipelineJob === currentCoroutineContext()[Job]) {
                    pipelineJob = null
                }
                if (origin != null && pageTurn === turn) {
                    pages.finishTurn()
                    if (!isNexusSessionOpen) workspaceController?.detach(workspaceOwner)
                    if (live == null) {
                        releaseTaskAlertsIfIdle()
                        if (!agentHold) releaseNexusOngoingWork()
                    }
                }
                uiController.onPipelineFinished()
            }
        }
        pipelineJob = launched
        launched.start()
    }

    private fun scheduleAccountContextSyncIfStale() {
        serviceScope.launch {
            try {
                when (val result = accountContextSync.syncIfStale()) {
                    is SyncResult.Success -> Log.i(
                        TAG,
                        "Account context sync succeeded: memories=${result.memoryCount}, " +
                            "chars=${result.chars}",
                    )
                    is SyncResult.Unavailable -> Log.w(
                        TAG,
                        "Account context sync unavailable: ${result.reason.name}",
                    )
                    SyncResult.Disabled -> Log.i(TAG, "Account context sync disabled")
                    SyncResult.NotSignedIn -> Log.i(TAG, "Account context sync not signed in")
                    null -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Account context sync failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun scheduleWorkspaceCheck() {
        workspaceOpenJob?.cancel()
        workspaceOpenJob = serviceScope.launch {
            val controller = WorkspaceRuntime.get(applicationContext)
            workspaceController = controller
            if (isNexusSessionOpen) {
                controller.attach(workspaceOwner)
                controller.refresh()
            }
        }
    }

    private suspend fun streamAssistantAnswer(transcript: String, origin: String? = null): TapTurnResult {
        val noticeBandMode = uiController.isNoticeBandMode
        val providerId = selectedProviderId()
        if (origin == null) uiController.showTransient("Thinking…")
        ensureProviderBackendDetected(providerId)
        val keepConversation = authStore.keepConversation()
        val keepPhotosInConversations = authStore.keepPhotosInConversations()
        val personalContext = authStore.combinedAssistantContextForPrompt()
        val workspaceContext = workspaceController?.contextForQuestion(transcript, personalContext)
        val workspaceVersion = workspaceContext?.let { it.generation to it.revision }
        val workspaceTurn = workspaceContext?.turn
        val conversationContext = withContext(Dispatchers.IO) {
            if (!keepPhotosInConversations && threadStore.hasStoredPhotos()) {
                threadStore.deleteAllPhotos()
            }
            conversationThreading.prepare(
                keepConversation = keepConversation,
                idleWindowMinutes = authStore.conversationIdleWindowMinutes(),
                threadId = origin,
            )
        }
        // Hermes consumes structured calls server-side, so Nexus advertises its phone tools in text.
        val hermesTextToolBackend = providerId != ChatGptCodexProvider.ID &&
            authStore.providerBackend(providerId) == ProviderBackend.HERMES
        val requestId = UUID.randomUUID().toString()
        val session = conversationContext.threadId?.let(::skillSessionFor) ?: fallbackSkillSession
        skillSession?.takeIf { it != session }?.let(skillGateway::closeSession)
        skillSession = session
        skillMemory.beginTurn(conversationContext.threadId)
        // The text bridge cannot carry plugin operations through the shared validation and
        // limits, so it is gated off rather than given a weaker path.
        turnSkillTools = if (hermesTextToolBackend) {
            emptyList()
        } else {
            val turn = ConfirmationTurn(requestId, session, conversationContext) {
                workspaceTurn?.finalEffectsAllowed() != false
            }
            GatedSkillOperations.modelOffer(skillGateway.catalog(), confirmable = noticeBandMode).map { (entry, commit) ->
                val staging = commit?.let { ConfirmationStaging(confirmationGate, it, turn) }
                PluginSkillTool(entry, skillGateway, { session }, { requestId }, skillMemory, staging)
            }
        }
        val confirmedSendAvailable = turnSkillTools.any { (it as? PluginSkillTool)?.staging != null }
        val availableToolDefinitions = assistantToolRegistry
            .availableDefinitions(assistantProviderFeatures(providerId), workspaceVersion, workspaceTurn)
        val promptToolDefinitions = if (hermesTextToolBackend) {
            availableToolDefinitions.filter { definition ->
                definition.name in HERMES_TEXT_TOOL_NAMES
            }
        } else {
            availableToolDefinitions
        }
        val agentTasksSummary = if (authStore.subAgentEnabled()) {
            withContext(Dispatchers.IO) { agentTaskManager.promptSummary() }
        } else {
            null
        }
        fun prompt(includeWorkspace: Boolean): String {
            val definitions = if (includeWorkspace) promptToolDefinitions
            else promptToolDefinitions.filterNot { it.name in WORKSPACE_TOOL_NAMES }
            return NexusAgentPolicy.buildSystemPrompt(
                customPrompt = authStore.customSystemPrompt(),
                noticeBand = noticeBandMode,
                memory = personalContext,
                workspace = if (includeWorkspace) workspaceContext?.excerpts.orEmpty() else "",
                workspaceEnabled = if (includeWorkspace) workspaceContext?.enabled == true
                    else workspaceController?.state?.value?.workspace?.settings?.enabled == true,
                currentDateTime = ZonedDateTime.now(),
                availableToolNames = definitions.map(AssistantToolDefinition::name),
                textToolDefinitions = definitions,
                allowTextToolFallback = hermesTextToolBackend,
                pluginContext = skillMemory.promptContext(),
                confirmedSendAvailable = confirmedSendAvailable,
                agentTasksSummary = agentTasksSummary,
                agentWebAccess = subAgentWebAccess(),
            )
        }
        val request = ChatRequest(
            userText = transcript,
            systemPrompt = prompt(includeWorkspace = true),
            workspaceVersion = workspaceVersion.takeIf {
                workspaceContext?.excerpts?.isNotEmpty() == true ||
                    promptToolDefinitions.any { it.name in WORKSPACE_TOOL_NAMES }
            },
            workspaceTurn = workspaceTurn,
            history = conversationContext.history,
            model = when (providerId) {
                ChatGptCodexProvider.ID -> authStore.chatGptModel()
                else -> authStore.providerModel(providerId)
            },
            conversationId = conversationContext.threadId,
            requestId = requestId,
        )
        val escalation = TapEscalation(
            workspaceEvidence = workspaceContext?.carriesEvidence == true,
            untrustedProvider = hermesTextToolBackend,
        )
        tapEscalation = escalation
        fun tapAnswer(text: String) = escalation.answer(text, skillMemory.hudChoices() != null, canGoLive = ::canGoLive)
        var startAfterTurn = false
        currentRequestId = request.requestId
        currentAssistantGeneration = captureGeneration
        photoCapturedRequestId = null
        photoJpegForCompletedTurn = null
        val answer = StringBuilder()
        var lastHudUpdateMs = 0L
        var completed = false
        var failed = false
        var finalAnswer: String? = null
        var withheld = false
        // Withdrawn Workspace access suppresses what this answer would publish only when the turn
        // already supplied Workspace text or pixels; an unrelated answer still publishes.
        fun workspaceEffectsAllowed(): Boolean = (workspaceTurn?.finalEffectsAllowed() != false).also {
            if (!it) withheld = true
        }
        try {
            val dispatchRequest = request.forCurrentWorkspace(workspaceContext?.carriesEvidence == true) {
                prompt(includeWorkspace = false)
            }
            providerRouter.providerFor(providerId).streamEvents(dispatchRequest).collect { event ->
                when (event) {
                    is AiProviderEvent.Started -> Unit
                    is AiProviderEvent.Progress -> {
                        escalation.observeProviderProgress()
                        if (origin == null) uiController.showTransient(event.message)
                    }
                    is AiProviderEvent.TextReset -> {
                        answer.clear()
                        lastHudUpdateMs = 0L
                    }
                    is AiProviderEvent.TextDelta -> {
                        answer.append(event.delta)
                        val now = SystemClock.elapsedRealtime()
                        // Once a draft is staged the wearer reads the provider's words, not these.
                        if (origin == null && now - lastHudUpdateMs >= HUD_UPDATE_INTERVAL_MS &&
                            confirmationFlow.stagedFor(requestId) == null &&
                            workspaceEffectsAllowed()
                        ) {
                            showAnswer(answer.toString(), streaming = true)
                            lastHudUpdateMs = now
                        }
                    }
                    is AiProviderEvent.MessageDone -> {
                        completed = true
                        val finalText = tapAnswer(event.message.content.ifBlank { answer.toString() })
                        if (confirmationFlow.stagedFor(requestId) != null) {
                            // The confirmation below is this turn's answer, whatever the model wrote.
                        } else if (finalText.isBlank()) {
                            uiController.showError("No answer received. Try again.")
                        } else if (!workspaceEffectsAllowed()) {
                            failed = true
                        } else {
                            finalAnswer = stripCitationMarkup(finalText)
                        }
                    }
                    is AiProviderEvent.Failed -> {
                        completed = true
                        failed = true
                        // The status alone: provider messages can quote the request.
                        val status = HTTP_STATUS.find(event.message)?.groupValues?.get(1) ?: "none"
                        Log.w(TAG, "Assistant answer failed: provider=$providerId status=$status")
                        showError(event.message)
                    }
                }
            }
            if (!completed && confirmationFlow.stagedFor(requestId) == null) {
                val finalText = tapAnswer(answer.toString())
                if (finalText.isBlank()) {
                    uiController.showError("No answer received. Try again.")
                } else if (!workspaceEffectsAllowed()) {
                    failed = true
                } else {
                    finalAnswer = stripCitationMarkup(finalText)
                }
            }
            if (!failed && !workspaceEffectsAllowed()) failed = true
            if (withheld) {
                Log.w(TAG, "Assistant answer withheld: reason=workspace_source_changed")
                showError(WORKSPACE_CHANGED_MESSAGE)
            }
            if (!failed) {
                currentCoroutineContext().ensureActive()
                val staged = confirmationFlow.stagedFor(request.requestId)
                if (staged != null) {
                    finalAnswer = staged.conversationNote.takeIf { confirmationFlow.present(staged) }
                }
                val choices = skillMemory.hudChoices().takeIf { staged == null }
                startAfterTurn = escalation.canStart(staged != null, choices != null) && canGoLive()
                if (!startAfterTurn && staged == null && !finalAnswer.isNullOrBlank() && workspaceEffectsAllowed()) {
                    val actions = choices?.labels?.mapIndexed { index, label ->
                        NexusNoticeAction("${AssistantSkillMemory.CHOICE_ACTION_PREFIX}${choices.token}:$index", "send", label)
                    } ?: if (noticeBandMode && !inkAnswerOwnsPresentation(inkShownRequestId, currentRequestId)) {
                        listOfNotNull(goLiveAction(authStore.voiceMode, !authStore.liveKey().isNullOrBlank(), false, requestId)
                            ?.also { goLiveId = it.id })
                    } else emptyList()
                    val answer = finalAnswer.orEmpty()
                    val id = origin ?: conversationContext.threadId
                    followUpThread = id
                    followUpFromPage = origin != null
                    if (origin != null) pages.answer(answer, System.currentTimeMillis(), ::publishFrame)
                    if (choices == null && pages.reading(id)) {
                        uiController.finishOnPage()
                    } else {
                        val event = AnswerEvent(transcript, requestId, conversationContext.threadId,
                            conversationContext.keepConversation && authStore.keepConversation())
                        showAnswer(answer, actions, event = event)
                    }
                }
                if (!startAfterTurn && staged == null && workspaceEffectsAllowed()) {
                    answerSpeaker.speakCompletedAnswer(finalAnswer.orEmpty())
                    if (activeTtsUtteranceId != null && !uiController.hasActiveNotice()) {
                        pages.speechPage = pages.readingFrame(origin ?: conversationContext.threadId)?.key
                    }
                }
                if (conversationContext.keepConversation && authStore.keepConversation() && workspaceEffectsAllowed()) try {
                    val keepPhotosAtCompletion = authStore.keepPhotosInConversations()
                    withContext(Dispatchers.IO) {
                        if (!keepPhotosAtCompletion && threadStore.hasStoredPhotos()) {
                            threadStore.deleteAllPhotos()
                        }
                        conversationThreading.recordCompletedTurn(
                            context = conversationContext,
                            userText = transcript,
                            assistantText = finalAnswer,
                            hadPhoto = photoCapturedRequestId == request.requestId,
                            photoJpeg = photoJpegForCompletedTurn
                                ?.takeIf { keepPhotosAtCompletion },
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w(TAG, "Conversation persistence failed: ${error.javaClass.simpleName}")
                }
            }
        } finally {
            if (tapEscalation === escalation) tapEscalation = null
            confirmationGate.dropUnpresented(request.requestId)
            skillMemory.endTurn()
            turnSkillTools = emptyList()
            if (currentRequestId == request.requestId) {
                currentRequestId = null
                currentAssistantGeneration = null
                photoJpegForCompletedTurn = null
            }
        }
        if (startAfterTurn && !workspaceEffectsAllowed()) {
            showError(WORKSPACE_CHANGED_MESSAGE)
            return TapTurnResult()
        }
        val pageEvent = if (startAfterTurn && origin != null) {
            AnswerEvent(transcript, requestId, origin, conversationContext.keepConversation && authStore.keepConversation())
        } else null
        return TapTurnResult(startAfterTurn, finalAnswer, pageEvent)
    }

    /** What became of a send, kept beside the draft so a later turn never has to guess. */
    private suspend fun recordConfirmationOutcome(
        conversation: AssistantConversationContext,
        userText: String,
        assistantText: String,
    ) {
        try {
            withContext(Dispatchers.IO) {
                conversationThreading.recordCompletedTurn(conversation, userText, assistantText, hadPhoto = false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.w(TAG, "Conversation persistence failed: ${error.javaClass.simpleName}")
        }
    }

    private fun createTakePhotoToolCapabilities(): TakePhotoToolCapabilities =
        object : TakePhotoToolCapabilities {
            override fun currentSession(): TakePhotoToolSession? {
                val requestId = currentRequestId ?: return null
                val generation = currentAssistantGeneration ?: return null
                return TakePhotoToolSession(requestId, generation)
            }

            override fun isSessionActive(session: TakePhotoToolSession): Boolean =
                currentRequestId == session.requestId &&
                    currentAssistantGeneration == session.generation &&
                    captureGeneration == session.generation &&
                    pipelineJob?.isActive == true &&
                    hasActiveTurn

            override fun hasCameraGrant(): Boolean =
                nexusClient?.hasCapability(PluginCapability.CAMERA) == true

            override fun isGlassesConnected(): Boolean =
                currentLinkState and LinkStateBits.SPP_DATA_UP != 0

            override fun isCameraBusy(): Boolean = snapshotSession != null

            override fun showTransient(message: String) {
                uiController.showTransient(message)
            }

            override suspend fun captureSnapshotJpeg(): TakePhotoCaptureResult =
                this@AssistantPluginService.captureSnapshotJpeg()

            override fun markPhotoCaptured(session: TakePhotoToolSession) {
                if (
                    currentRequestId == session.requestId &&
                    currentAssistantGeneration == session.generation
                ) {
                    photoCapturedRequestId = session.requestId
                }
            }

            override fun retainPhoto(session: TakePhotoToolSession, jpeg: ByteArray) {
                if (
                    currentRequestId == session.requestId &&
                    currentAssistantGeneration == session.generation
                ) {
                    photoJpegForCompletedTurn = jpeg
                }
            }

            override fun logOutcome(outcome: TakePhotoToolOutcome) {
                logToolOutcome(
                    requestId = outcome.requestId,
                    toolName = outcome.toolName,
                    outcome = outcome.outcome,
                    byteCount = outcome.byteCount,
                    width = outcome.width,
                    height = outcome.height,
                    captureMs = outcome.captureMs,
                    processMs = outcome.processMs,
                    totalMs = outcome.totalMs,
                )
            }
        }

    private fun createInkPageToolCapabilities(): InkPageToolCapabilities =
        object : InkPageToolCapabilities {
            override fun currentSession(): InkPageToolSession? {
                val requestId = currentRequestId ?: return null
                val generation = currentAssistantGeneration ?: return null
                return InkPageToolSession(requestId, generation)
            }

            override fun isSessionActive(session: InkPageToolSession): Boolean =
                isRenderInkSessionActive(session)

            override fun supportsInkSurface(): Boolean =
                nexusClient?.supportsInkSurface == true

            override suspend fun showInkPage(
                session: InkPageToolSession,
                page: String,
                data: JSONObject?,
            ): InkPageShowResult = awaitInkPageShow(session, page, data)

            override fun markInkShown(session: InkPageToolSession): Boolean {
                if (!isRenderInkSessionActive(session) || !inkSurfaceActive) {
                    clearInkSurface(hide = true)
                    return false
                }
                inkShownRequestId = session.requestId
                uiController.onInkAnswerShown()
                Log.i(TAG, "Ink answer shown; redundant notice stream dismissed")
                return true
            }
        }

    private suspend fun awaitInkPageShow(
        session: InkPageToolSession,
        page: String,
        data: JSONObject?,
    ): InkPageShowResult = suspendCancellableCoroutine { continuation ->
        if (!isRenderInkSessionActive(session)) {
            continuation.resume(InkPageShowResult.Failed(TOOL_ERROR_CANCELLED))
            return@suspendCancellableCoroutine
        }
        val sessionSurface = inkSurface
            ?: nexusInkSurfaceSession(INK_SURFACE_ID)?.also { inkSurface = it }
        if (sessionSurface == null) {
            continuation.resume(InkPageShowResult.Failed(TOOL_ERROR_INK_RENDER_FAILED))
            return@suspendCancellableCoroutine
        }
        if (pendingInkShow != null) {
            continuation.resume(InkPageShowResult.Failed(TOOL_ERROR_SURFACE_BUSY))
            return@suspendCancellableCoroutine
        }

        val pending = PendingInkShow(session, continuation)
        pendingInkShow = pending
        continuation.invokeOnCancellation {
            if (pendingInkShow === pending) {
                pendingInkShow = null
                val shouldHide = inkSurfaceActive
                inkSurfaceActive = false
                inkShownRequestId = null
                if (shouldHide) inkSurface?.hide()
            }
        }

        val result = sessionSurface.show(page = page, data = data, handlesBack = false)
        if (result == NexusSdkResult.SENT) {
            inkSurfaceActive = true
        } else if (pendingInkShow === pending) {
            pendingInkShow = null
            if (continuation.isActive) {
                continuation.resume(
                    InkPageShowResult.Failed(inkShowStartToolErrorCode(result)),
                )
            }
        }
    }

    private fun isRenderInkSessionActive(session: InkPageToolSession): Boolean =
        !confirmationGate.hasStaged(session.requestId) &&
            currentRequestId == session.requestId &&
            currentAssistantGeneration == session.generation &&
            captureGeneration == session.generation &&
            pipelineJob?.isActive == true &&
            hasActiveTurn

    private fun clearInkSurface(hide: Boolean) {
        val hadInk = inkSurfaceActive || inkShownRequestId != null
        val shouldHide = hide && inkSurfaceActive
        inkSurfaceActive = false
        inkShownRequestId = null
        val pending = pendingInkShow
        pendingInkShow = null
        if (pending?.continuation?.isActive == true) {
            pending.continuation.resume(InkPageShowResult.Failed(TOOL_ERROR_CANCELLED))
        }
        if (shouldHide) inkSurface?.hide()
        if (hadInk || pending != null) uiController.onSurfaceHidden()
    }

    private suspend fun captureSnapshotJpeg(): TakePhotoCaptureResult =
        suspendCancellableCoroutine { continuation ->
            var createdSession: NexusSnapshotSession? = null
            val callbacks = object : NexusSnapshotCallbacks {
                override fun onSnapshotCaptured(jpeg: ByteArray) {
                    if (snapshotSession === createdSession) snapshotSession = null
                    if (!continuation.isActive) return
                    continuation.resume(TakePhotoCaptureResult.Captured(jpeg))
                }

                override fun onSnapshotError(error: NexusSnapshotError) {
                    if (snapshotSession === createdSession) snapshotSession = null
                    if (!continuation.isActive) return
                    continuation.resume(
                        TakePhotoCaptureResult.Failed(snapshotToolErrorCode(error)),
                    )
                }
            }
            val session = nexusSnapshotSession(callbacks)
            createdSession = session
            if (session == null) {
                continuation.resume(
                    TakePhotoCaptureResult.Failed(TOOL_ERROR_CAPTURE_FAILED),
                )
                return@suspendCancellableCoroutine
            }
            snapshotSession = session
            continuation.invokeOnCancellation {
                if (snapshotSession === session) snapshotSession = null
                session.cancel()
            }
            val result = session.capture()
            if (result != NexusSdkResult.SENT && continuation.isActive) {
                if (snapshotSession === session) snapshotSession = null
                session.cancel()
                continuation.resume(
                    TakePhotoCaptureResult.Failed(snapshotStartToolErrorCode(result)),
                )
            }
        }

    private fun logToolOutcome(
        requestId: String?,
        toolName: String,
        outcome: String,
        byteCount: Int,
        width: Int,
        height: Int,
        captureMs: Long,
        processMs: Long,
        totalMs: Long,
    ) {
        Log.i(
            TAG,
            "tool requestId=${requestId ?: "none"} name=$toolName outcome=$outcome " +
                "bytes=$byteCount dimensions=${width}x$height " +
                "captureMs=$captureMs processMs=$processMs totalMs=$totalMs",
        )
    }

    private fun handleSpeechFailure(
        reason: NexusSpeechStopReason,
        error: NexusSpeechError?,
    ) {
        when (reason) {
            NexusSpeechStopReason.COMPLETED,
            NexusSpeechStopReason.NO_SPEECH,
            -> uiController.showError("Didn't catch that")
            NexusSpeechStopReason.CANCELLED -> Unit
            NexusSpeechStopReason.DENIED_BUSY ->
                uiController.showError("Speech is busy. Try again.")
            NexusSpeechStopReason.DENIED_NO_LINK,
            NexusSpeechStopReason.LINK_LOST,
            -> uiController.showError("Glasses microphone unavailable.")
            NexusSpeechStopReason.REVOKED ->
                uiController.showError("Speech access was revoked.")
            NexusSpeechStopReason.DENIED_NOT_READY,
            NexusSpeechStopReason.DENIED_START_FAILED,
            NexusSpeechStopReason.DENIED_INVALID,
            NexusSpeechStopReason.ERROR,
            -> uiController.showError("Speech recognition failed. Try again.")
        }
        if (reason != NexusSpeechStopReason.COMPLETED &&
            reason != NexusSpeechStopReason.NO_SPEECH &&
            reason != NexusSpeechStopReason.CANCELLED
        ) {
            Log.w(TAG, "Hub speech stopped: $reason (${error?.kind ?: "no detail"})")
        }
    }

    private fun showAnswer(
        text: String,
        choices: List<NexusNoticeAction> = emptyList(),
        streaming: Boolean = false,
        event: AnswerEvent? = null,
    ) {
        val plain = stripHudMarkdown(stripCitationMarkup(text))
        if (inkAnswerOwnsPresentation(inkShownRequestId, currentRequestId)) return
        uiController.showAnswer(
            body = plain,
            legacyCardLines = wrapHudText(plain),
            streaming = streaming,
            choices = choices,
            event = event,
        )
    }

    private fun showError(message: String) {
        val concise = message
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_ERROR_CHARS)
            .ifBlank { "Request failed. Try again." }
        uiController.showError(
            body = concise,
            legacyCardLines = wrapHudText(concise, maxLines = 3),
        )
    }

    private fun renderCard(
        lines: List<String>,
        forceShow: Boolean,
        footer: String? = null,
        contentKey: String? = null,
    ): NexusSdkResult {
        val session = surface ?: return NexusSdkResult.NOT_REGISTERED
        val card = NexusCard(
            title = "Assistant",
            lines = lines.take(MAX_HUD_LINES).map { it.take(MAX_CARD_LINE_CHARS) },
            footer = footer,
            contentKey = contentKey,
            handlesBack = true,
        )
        return if (forceShow) {
            session.showCard(card)
        } else {
            session.updateCard(card)
        }
    }

    /**
     * The typed-question field, on the same session as the anchor so that swapping between them
     * never leaves the plugin without a surface — which the hub would read as a close. Its own
     * content key keeps the anchor's footer off it where the field renders as a card.
     */
    private fun renderQuestionField(
        field: EditableSurfaceField,
        footer: String,
        onRejected: (code: String) -> Unit,
    ): NexusSdkResult {
        val session = surface ?: return NexusSdkResult.NOT_REGISTERED
        session.onRejected = onRejected
        return try {
            session.showCard(
                NexusCard(
                    title = "Assistant",
                    lines = emptyList(),
                    footer = footer,
                    contentKey = QUESTION_CONTENT_KEY,
                    editable = field,
                    handlesBack = true,
                ),
            )
        } finally {
            session.onRejected = null
        }
    }

    private fun cancelPipeline() {
        stopAnswerSpeech()
        pipelineJob?.cancel()
        pipelineJob = null
        val activeSnapshot = snapshotSession
        snapshotSession = null
        activeSnapshot?.cancel()
        currentRequestId?.let { requestId ->
            openAiCompatClients.values.forEach { client -> client.cancel(requestId) }
            chatGptCodexClient.cancel(requestId)
        }
        currentRequestId = null
        currentAssistantGeneration = null
        photoJpegForCompletedTurn = null
    }

    private fun speakAnswer(text: String, utteranceId: String): NexusSdkResult {
        if (captureActive || speechSession != null || audioSession != null) {
            return NexusSdkResult.CAPABILITY_NOT_AVAILABLE
        }
        val currentClient = nexusClient ?: return NexusSdkResult.NOT_REGISTERED
        val session = ttsSession ?: currentClient.ttsSession(ttsCallbacks).also { ttsSession = it }
        pages.speechPage = null
        activeTtsUtteranceId = utteranceId
        val result = session.speak(text, utteranceId)
        Log.i(TAG, "tts speak utteranceId=$utteranceId result=$result textChars=${text.length}")
        if (result != NexusSdkResult.SENT && activeTtsUtteranceId == utteranceId) {
            activeTtsUtteranceId = null
        }
        return result
    }

    private fun stopAnswerSpeech() {
        pages.speechPage = null
        val utteranceId = activeTtsUtteranceId ?: return
        activeTtsUtteranceId = null
        val result = ttsSession?.stop() ?: return
        Log.i(TAG, "tts stop utteranceId=$utteranceId result=$result")
    }

    private fun closeAnswerSpeechSession() {
        stopAnswerSpeech()
        ttsSession?.close()
        ttsSession = null
    }

    private fun resetCapture() {
        captureGeneration += 1
        captureActive = false
        fallbackTranscribePending = false
        fallbackStopJob?.cancel()
        fallbackStopJob = null
        val activeSpeech = speechSession
        speechSession = null
        activeSpeech?.stop()
        val activeAudio = audioSession
        audioSession = null
        activeAudio?.let(microphoneLease::stop)
        audioFormat = null
        pcmBuffer = ByteArrayOutputStream()
    }

    private fun selectedProviderId(): String =
        authStore.selectedProviderId() ?: when (authStore.authMode()) {
            CodexAuthStore.AUTH_MODE_CHATGPT -> ChatGptCodexProvider.ID
            else -> ProviderCatalog.openAi.id
        }

    private fun assistantToolSessionContext(): AssistantToolSessionContext =
        AssistantToolSessionContext(
            active = hasActiveTurn,
            grantedCapabilities = buildSet {
                if (nexusClient?.hasCapability(PluginCapability.CAMERA) == true) {
                    add(PluginCapability.CAMERA.wireValue)
                }
                if (nexusClient?.hasCapability(PluginCapability.INK_SURFACE) == true) {
                    add(PluginCapability.INK_SURFACE.wireValue)
                }
            },
        )

    private fun assistantProviderFeatures(providerId: String): AssistantProviderFeatures =
        AssistantProviderFeatures(
            supportsTools = true,
            supportsVision = providerSupportsPhotos(providerId),
            supportsWorkspaceSearch = providerId == ChatGptCodexProvider.ID ||
                authStore.providerBackend(providerId) != ProviderBackend.HERMES,
        )

    private fun providerSupportsPhotos(providerId: String): Boolean =
        if (providerId == ChatGptCodexProvider.ID) {
            authStore.availableModels(providerId).firstOrNull { it.id == authStore.chatGptModel() }?.vision ?: true
        } else authStore.providerModelSupportsPhotos(providerId)

    private suspend fun ensureProviderBackendDetected(providerId: String) {
        if (
            providerId != ProviderCatalog.custom.id ||
            authStore.providerDetectedBackend(providerId) != null ||
            customBackendProbeAttempted
        ) {
            return
        }
        customBackendProbeAttempted = true
        val baseUrl = authStore.providerBaseUrl(providerId)
        val apiKey = authStore.providerApiKey(providerId).orEmpty()
        if (baseUrl.isBlank() || apiKey.isBlank()) return
        when (hermesCapabilitiesClient.discover(baseUrl, apiKey)) {
            is HermesDiscoveryResult.Detected ->
                authStore.setProviderDetectedBackend(providerId, ProviderBackend.HERMES)
            HermesDiscoveryResult.NotHermes ->
                authStore.setProviderDetectedBackend(providerId, ProviderBackend.OPENAI_COMPAT)
            HermesDiscoveryResult.Unavailable -> Unit
        }
    }

    companion object {
        internal val liveConnected = MutableStateFlow(false)
        internal val liveStatus = MutableStateFlow<LiveStatus?>(null)

        internal fun liveCommand(id: String): Boolean {
            val service = debugInstance ?: return false
            return if (id == "live-start") service.startLive() else service.live?.command(id) == true
        }
        private const val TAG = "NexusAssistant"
        private const val SURFACE_ID = "assistant"
        private const val QUESTION_CONTENT_KEY = "question"
        private const val INK_SURFACE_ID = "assistant-ink"
        private const val INK_TEMPLATE_ASSET_DIR = "ink_templates"
        private const val AI_ASSIST_OPEN_PATH = "/system/plugin/ai-assist"
        private const val AI_ASSIST_OPEN_TYPE = "ai_assist"
        private const val FALLBACK_CAPTURE_DURATION_MS = 6_000L
        private const val HUD_UPDATE_INTERVAL_MS = 250L
        private const val MAX_HUD_LINES = 6
        private const val MAX_CARD_LINE_CHARS = 240
        private const val MAX_ERROR_CHARS = 180
        private val HTTP_STATUS = Regex("\\((\\d{3})\\)")

        @Volatile
        private var debugInstance: AssistantPluginService? = null

        /**
         * Test-only rendezvous for [AssistantDebugAskReceiver]: hands a typed
         * question to the live service as if speech had produced it. Returns
         * false when no service process is up; a closed session is reported in
         * logcat from the main thread, where the session flag is trustworthy.
         */
        internal fun debugAsk(question: String): Boolean {
            val service = debugInstance ?: return false
            service.serviceScope.launch {
                if (!service.isNexusSessionOpen || service.live != null) {
                    Log.i(TAG, "debug ask ignored: no open assistant session")
                    return@launch
                }
                service.stopAnswerSpeech()
                service.clearInkSurface(hide = true)
                if (service.uiController.isTyping) service.uiController.endTyping(AssistantTypingEnd.SUBMITTED)
                service.launchAssistantPipeline(question)
            }
            return true
        }

        /**
         * Opens a bare editable field on the wearer's foreground card for a
         * typed note — the [AssistantProductivityActivity] "Add note" button's
         * rendezvous with the live service, same shape as [debugAsk]. Only
         * works while the wearer already has Assistant open on the glasses,
         * same constraint [debugAsk] has: there is no surface session before
         * `onNexusOpen` has run.
         */
        internal fun cancelRunningAgentTask(taskId: String): Boolean {
            val service = debugInstance ?: return false
            service.serviceScope.launch {
                service.agentTaskManager.cancel(taskId)
            }
            return true
        }

        internal fun requestNewNote(): Boolean {
            val service = debugInstance ?: return false
            if (!service.isNexusSessionOpen || service.live != null) return false
            val currentSurface = service.surface ?: return false
            service.serviceScope.launch {
                service.cancelPipeline()
                service.resetCapture()
                service.uiController.endTyping(AssistantTypingEnd.REPLACED)
                service.pendingNoteEntry = true
                val result = currentSurface.showCard(
                    NexusCard(
                        title = "New note",
                        lines = emptyList(),
                        editable = EditableSurfaceField(
                            placeholder = "Type a note…",
                            submitLabel = "Save",
                        ),
                    ),
                )
                if (result != NexusSdkResult.SENT) service.pendingNoteEntry = false
            }
            return true
        }
    }
}

private data class PendingInkShow(
    val session: InkPageToolSession,
    val continuation: CancellableContinuation<InkPageShowResult>,
)

internal fun inkAnswerOwnsPresentation(
    inkShownRequestId: String?,
    currentRequestId: String?,
): Boolean = currentRequestId != null && inkShownRequestId == currentRequestId

internal fun inkShowStartToolErrorCode(result: NexusSdkResult): String = when (result) {
    NexusSdkResult.CAPABILITY_NOT_GRANTED -> TOOL_ERROR_NOT_AUTHORIZED
    NexusSdkResult.CAPABILITY_NOT_AVAILABLE -> TOOL_ERROR_INK_SURFACE_UNAVAILABLE
    NexusSdkResult.SURFACE_BUSY -> TOOL_ERROR_SURFACE_BUSY
    NexusSdkResult.NOT_REGISTERED -> TOOL_ERROR_CANCELLED
    else -> TOOL_ERROR_INK_RENDER_FAILED
}

internal fun shouldUseRawCaptureFallback(result: NexusSdkResult): Boolean =
    result == NexusSdkResult.CAPABILITY_NOT_GRANTED ||
        result == NexusSdkResult.CAPABILITY_NOT_AVAILABLE

internal fun shouldUseRawCaptureFallback(reason: NexusSpeechStopReason): Boolean =
    reason == NexusSpeechStopReason.DENIED_NOT_READY

internal fun snapshotErrorMessage(error: NexusSnapshotError): String = when (error) {
    NexusSnapshotError.BUSY -> "Camera is busy. Close Lens and try again."
    NexusSnapshotError.LINK_DOWN -> "Glasses camera is unavailable."
    NexusSnapshotError.TIMEOUT -> "Camera timed out. Try again."
    NexusSnapshotError.CAPTURE_FAILED -> "Camera capture failed. Try again."
    NexusSnapshotError.CANCELLED -> "Camera request was cancelled."
    NexusSnapshotError.ERROR -> "Camera request failed. Try again."
}

private fun normalizeTranscript(text: String): String =
    text.replace(HUD_WHITESPACE, " ").trim()

/**
 * The HUD renders one green monospace face, so emphasis markers arrive as literal
 * asterisks on the wearer's glasses. Models reach for them anyway — especially when
 * confirming a time a tool just returned — so the markers come off here instead of
 * being begged away in the prompt. Bullets keep their "- " and code fences their
 * content; only the decoration goes.
 */
/**
 * ChatGPT can cite with private-use tokens such as U+E200 cite U+E202 file U+E201 that render as boxes
 * on the HUD and get spelled out by speech. Keep a cited file name, drop everything else, including a
 * token still streaming.
 */
internal fun stripCitationMarkup(text: String): String {
    if (text.none { it in '\uE200'..'\uE2FF' }) return text
    return text.replace(CITATION_TOKEN) { match ->
        val parts = match.groupValues[1].split('\uE202')
        val source = parts.last().trim()
        if (parts.size > 1 && parts.first() == "cite" && '.' in source && !source.startsWith("turn")) " ($source)" else ""
    }
        .replace(PRIVATE_USE, "")
        .replace(TRAILING_HORIZONTAL_SPACE, "\n")
        .trimEnd()
}

private val CITATION_TOKEN = Regex("[ \\t]*\uE200([^\uE201]*)(?:\uE201|$)")
private val PRIVATE_USE = Regex("[\uE200-\uE2FF]")
private val TRAILING_HORIZONTAL_SPACE = Regex("[ \t]+\n")
private val HUD_WHITESPACE = Regex("\\s+")
private val MD_BOLD_STAR = Regex("(?<!\\*)\\*\\*(?!\\s)(.+?)(?<!\\s)\\*\\*(?!\\*)", RegexOption.DOT_MATCHES_ALL)
private val MD_BOLD_UNDER = Regex("__(?!\\s)(.+?)(?<!\\s)__", RegexOption.DOT_MATCHES_ALL)
private val MD_ITALIC_STAR = Regex("(?<![\\w*])\\*(?!\\s)([^*\\n]+?)(?<!\\s)\\*(?![\\w*])")
private val MD_CODE = Regex("`{1,3}([^`]+)`{1,3}", RegexOption.DOT_MATCHES_ALL)

internal fun stripHudMarkdown(text: String): String {
    if (text.indexOf('*') < 0 && text.indexOf('_') < 0 && text.indexOf('`') < 0) return text
    return text
        .replace(MD_BOLD_STAR, "$1")
        .replace(MD_BOLD_UNDER, "$1")
        .replace(MD_ITALIC_STAR, "$1")
        .replace(MD_CODE, "$1")
}

internal fun wrapHudText(
    text: String,
    maxLines: Int = 6,
    maxLineChars: Int = 42,
): List<String> {
    require(maxLines > 0)
    require(maxLineChars > 1)
    val wrapped = mutableListOf<String>()
    text.replace("\r\n", "\n")
        .replace('\r', '\n')
        .split('\n')
        .forEach { paragraph ->
            val words = paragraph.trim().split(HUD_WHITESPACE).filter(String::isNotBlank)
            if (words.isEmpty()) return@forEach
            var line = ""
            words.forEach { word ->
                val pieces = if (word.length > maxLineChars) {
                    word.chunked(maxLineChars)
                } else {
                    listOf(word)
                }
                pieces.forEach { piece ->
                    val candidate = if (line.isEmpty()) piece else "$line $piece"
                    if (candidate.length <= maxLineChars) {
                        line = candidate
                    } else {
                        if (line.isNotEmpty()) wrapped += line
                        line = piece
                    }
                }
            }
            if (line.isNotEmpty()) wrapped += line
        }
    if (wrapped.isEmpty()) return listOf("…")
    if (wrapped.size <= maxLines) return wrapped
    return wrapped.take(maxLines).toMutableList().apply {
        val lastIndex = lastIndex
        this[lastIndex] = this[lastIndex].take(maxLineChars - 1).trimEnd() + "…"
    }
}
