package com.anezium.rokidbus.plugin.assistant

import android.content.SharedPreferences
import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusActivityCommandStatus
import com.anezium.rokidbus.client.plugin.NexusNotice
import com.anezium.rokidbus.client.plugin.NexusNoticeCloseReason
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.skills.SkillAvailability
import com.anezium.rokidbus.shared.skills.SkillCatalogEntry
import com.anezium.rokidbus.shared.skills.SkillDataCategory
import com.anezium.rokidbus.shared.skills.SkillEffect
import com.anezium.rokidbus.shared.skills.SkillInvokeRequest
import com.anezium.rokidbus.shared.skills.SkillResultEnvelope
import com.anezium.rokidbus.shared.skills.SkillSchema
import com.anezium.rokidbus.shared.skills.SkillStatus
import com.anezium.rokidbus.shared.skills.SkillsContract
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class AgentSubAgentTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newPrefs() = TestSharedPreferences()

    private fun newAuthStore(prefs: SharedPreferences = newPrefs()) = CodexAuthStore(
        prefs = prefs,
        encryptSecret = { "enc:$it" },
        decryptSecret = { it.removePrefix("enc:") },
    )

    private fun newTaskStore(
        dir: File = tempFolder.newFolder(),
        clock: () -> Long = { 1_700_000_000_000L },
        maxTasks: Int = AgentTaskStore.MAX_TASKS,
    ) = AgentTaskStore(
        filesDir = dir,
        encryptSecret = { "enc:$it" },
        decryptSecret = { it.removePrefix("enc:") },
        clock = clock,
        maxTasks = maxTasks,
    )

    private val accountA = CodexChatGptOAuthTokenBundle(
        accessToken = "access-a-1",
        idToken = "id-a",
        refreshToken = "refresh-a",
        accountId = "acct-a",
        planType = "plus",
        email = "a@example.org",
    )

    private val accountB = CodexChatGptOAuthTokenBundle(
        accessToken = "access-b-1",
        idToken = "id-b",
        refreshToken = "refresh-b",
        accountId = "acct-b",
        planType = "plus",
        email = "b@example.org",
    )

    private class FakeHost : AgentTaskManager.Host {
        override var isApproved: Boolean = true
        override var isSessionOpen: Boolean = false
        override var hasActiveBand: Boolean = false
        override var supportsNoticeSurface: Boolean = true
        override var supportsLauncherInteractive: Boolean = true

        var holdCount = 0
        var releaseCount = 0
        var holdAllowed = true
        val startedActivities = mutableListOf<NexusActivity>()
        val updatedActivities = mutableListOf<NexusActivity>()
        var endActivityCount = 0
        val shownNotices = mutableListOf<NexusNotice>()
        var hideNoticeCount = 0

        override fun holdOngoingWork(): Boolean {
            if (!holdAllowed) return false
            holdCount += 1
            return true
        }

        override fun releaseOngoingWork() {
            releaseCount += 1
        }

        override fun startActivity(activity: NexusActivity): NexusSdkResult {
            startedActivities += activity
            return NexusSdkResult.SENT
        }

        override fun updateActivity(activity: NexusActivity, significant: Boolean): NexusSdkResult {
            updatedActivities += activity
            return NexusSdkResult.SENT
        }

        override fun endActivity(): NexusSdkResult {
            endActivityCount += 1
            return NexusSdkResult.SENT
        }

        override fun showNotice(notice: NexusNotice): NexusSdkResult {
            shownNotices += notice
            return NexusSdkResult.SENT
        }

        override fun hideNotice(): NexusSdkResult {
            hideNoticeCount += 1
            return NexusSdkResult.SENT
        }
    }

    @Test
    fun parseSubAgentAnswerSplitsSectionsAndStripsHudMarkdown() {
        val raw = """
            SUMMARY:
            **Top pick**: Sony WF-1000XM5 (195 EUR) for best ANC.
            - Quietest cabin noise reduction
            - 8h battery life

            DETAILS:
            Full comparison of ANC earbuds under 200 EUR:
            1. Sony WF-1000XM5 - https://example.org/sony
            2. Bose QuietComfort - https://example.org/bose
        """.trimIndent()

        val parsed = parseSubAgentAnswer(raw)
        assertFalse(parsed.summary.contains("**"))
        assertTrue(parsed.summary.contains("Top pick: Sony WF-1000XM5"))
        assertTrue(parsed.report.contains("https://example.org/sony"))
        assertTrue(parsed.report.contains("https://example.org/bose"))
    }

    @Test
    fun parseSubAgentAnswerHandlesPlainTextWithoutHeaders() {
        val parsed = parseSubAgentAnswer("Plain **answer** without section labels.")
        assertEquals("Plain answer without section labels.", parsed.summary)
        assertEquals("Plain **answer** without section labels.", parsed.report)
    }

    @Test
    fun taskStoreEncryptsPersistsRecoversOrphansAndScopesChatGptAccount() {
        val dir = tempFolder.newFolder()
        val store = newTaskStore(dir = dir, maxTasks = 3)
        val runningLocal = AgentTask(
            id = "t-local",
            title = "Local job",
            prompt = "Check notes",
            backendId = AgentTask.LOCAL_BACKEND_ID,
            providerId = CodexAuthStore.CHATGPT_PROVIDER_ID,
            accountScope = "acct-a",
            status = AgentTaskStatus.RUNNING,
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )
        val remoteRunning = AgentTask(
            id = "t-remote",
            title = "Remote job",
            prompt = "Run on server",
            backendId = "hermes",
            providerId = ProviderCatalog.hermes.id,
            status = AgentTaskStatus.RUNNING,
            createdAtMs = 2_000L,
            updatedAtMs = 2_000L,
        )
        val otherProvider = AgentTask(
            id = "t-openrouter",
            title = "OpenRouter job",
            prompt = "Compare headphones",
            providerId = ProviderCatalog.openRouter.id,
            status = AgentTaskStatus.COMPLETED,
            summary = "Summary",
            report = "Details",
            unread = true,
            createdAtMs = 3_000L,
            updatedAtMs = 3_000L,
            completedAtMs = 3_000L,
        )
        store.upsert(runningLocal)
        store.upsert(remoteRunning)
        store.upsert(otherProvider)

        val file = File(dir, "agent_tasks_v1.enc")
        assertTrue(file.readText().startsWith("enc:"))

        // Process restart recovers local running tasks only; remote stays running for reconciliation.
        val recovered = store.recoverOrphanedLocalTasks()
        assertEquals(1, recovered)
        assertEquals(AgentTaskStatus.INTERRUPTED, store.task("t-local")?.status)
        assertEquals(AgentTaskStatus.RUNNING, store.task("t-remote")?.status)

        // Switching away from acct-a purges ChatGPT acct-a tasks but keeps other providers intact.
        val purged = store.purgeChatGptTasksOutsideAccount("acct-b")
        assertEquals(1, purged)
        assertNull(store.task("t-local"))
        assertNotNull(store.task("t-openrouter"))
        assertNotNull(store.task("t-remote"))
    }

    @Test
    fun targetResolverUsesDeeperDefaultEffortForChatGptAndRespectsOverrides() {
        val auth = newAuthStore()
        auth.saveOAuth(accountA, null)
        auth.setChatGptModel(ChatGptCodexApiClient.FAST_MODEL_ID)
        auth.setChatGptReasoningEffort("none")

        val defaultTarget = SubAgentTargetResolver.resolve(auth, CodexAuthStore.CHATGPT_PROVIDER_ID)
        assertEquals(CodexAuthStore.CHATGPT_PROVIDER_ID, defaultTarget.providerId)
        assertEquals(ChatGptCodexApiClient.FAST_MODEL_ID, defaultTarget.modelId)
        assertEquals("medium", defaultTarget.reasoningEffort)
        assertEquals("acct-a", defaultTarget.accountScope)

        auth.setSubAgentProviderId(ProviderCatalog.openRouter.id)
        auth.setSubAgentModel("anthropic/claude-sonnet")
        auth.setSubAgentReasoningEffort("high")
        val customTarget = SubAgentTargetResolver.resolve(auth, CodexAuthStore.CHATGPT_PROVIDER_ID)
        assertEquals(ProviderCatalog.openRouter.id, customTarget.providerId)
        assertEquals("anthropic/claude-sonnet", customTarget.modelId)
        assertEquals("high", customTarget.reasoningEffort)
        assertNull(customTarget.accountScope)
    }

    @Test
    fun managerRunsTaskSurvivesSessionCloseAndDeliversInteractiveReadNotice() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost().apply { isSessionOpen = true }
            val gate = CompletableDeferred<SubAgentRunResult>()
            val backend = object : SubAgentBackend {
                override val id = AgentTask.LOCAL_BACKEND_ID
                override suspend fun run(task: AgentTask, onProgress: (String) -> Unit): SubAgentRunResult {
                    onProgress("Searching web…")
                    return gate.await()
                }
                override suspend fun cancel(taskId: String) = Unit
            }

            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = backend,
                fallbackMainProviderId = { CodexAuthStore.CHATGPT_PROVIDER_ID },
                host = host,
            )

            val started = manager.start("Compare earbuds", "Compare ANC earbuds under 200 EUR")
            assertTrue(started is AgentTaskStartResult.Started)
            val task = (started as AgentTaskStartResult.Started).task
            assertEquals(1, host.holdCount)
            assertEquals(1, host.startedActivities.size)
            assertEquals("Agent", host.startedActivities.first().primary)
            assertTrue(manager.promptSummary()?.contains(task.id) == true)

            // Closing the Assistant immersion must NOT stop the background sub-agent.
            host.isSessionOpen = false
            gate.complete(
                SubAgentRunResult(
                    summary = "Sony WF-1000XM5 wins on ANC.",
                    report = "Full report with https://example.org/anc",
                    providerId = CodexAuthStore.CHATGPT_PROVIDER_ID,
                    modelId = ChatGptCodexApiClient.FAST_MODEL_ID,
                ),
            )
            while (manager.runningTasks().isNotEmpty() || host.shownNotices.isEmpty()) delay(10)

            assertEquals(AgentTaskStatus.COMPLETED, store.task(task.id)?.status)
            assertEquals(1, host.endActivityCount)
            assertEquals(1, host.shownNotices.size)
            val alert = host.shownNotices.first()
            assertEquals("assistant:task:${task.id}", alert.destination?.pageId)
            assertFalse(alert.transient)
            assertEquals(2, alert.actions.size)
            assertEquals("${AgentTaskManager.ACTION_READ_PREFIX}${task.id}", alert.actions[0].id)
            assertEquals(0, host.releaseCount) // Still held while alert awaits Read/Later.

            // Tapping Read shows the reading notice and marks the task read.
            assertTrue(manager.onNoticeAction(alert.actions[0].id))
            assertFalse(store.task(task.id)!!.unread)
            assertEquals(2, host.shownNotices.size)
            assertTrue(host.shownNotices[1].transient)
            assertTrue(host.shownNotices[1].body?.contains("Sony WF-1000XM5") == true)

            // The replaced alert close does not release early; closing the reading band releases work.
            manager.onNoticeClosed(NexusNoticeCloseReason.REPLACED)
            assertEquals(0, host.releaseCount)
            manager.onNoticeClosed(NexusNoticeCloseReason.USER)
            assertEquals(1, host.releaseCount)
            assertNull(manager.promptSummary())
            manager.dispose()
        }
    }

    @Test
    fun oauthTokenRefreshForSameAccountDoesNotCancelRunningSubAgent() = runBlocking {
        withTimeout(5_000) {
            val prefs = newPrefs()
            val auth = newAuthStore(prefs)
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost()
            val gate = CompletableDeferred<SubAgentRunResult>()
            var cancelledId: String? = null
            val backend = object : SubAgentBackend {
                override val id = AgentTask.LOCAL_BACKEND_ID
                override suspend fun run(task: AgentTask, onProgress: (String) -> Unit): SubAgentRunResult = gate.await()
                override suspend fun cancel(taskId: String) { cancelledId = taskId }
            }

            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = backend,
                fallbackMainProviderId = { CodexAuthStore.CHATGPT_PROVIDER_ID },
                host = host,
            )

            val task = (manager.start("Trip plan", "Plan Tokyo trip") as AgentTaskStartResult.Started).task

            // Routine OAuth refresh for the same account changes encrypted KEY_OAUTH_TOKENS.
            auth.saveOAuth(accountA.copy(accessToken = "access-a-refreshed"), null)
            assertNull(cancelledId)
            assertEquals(1, manager.runningTasks().size)

            gate.complete(
                SubAgentRunResult(
                    summary = "3-day Tokyo plan ready.",
                    report = "Full Tokyo plan.",
                    providerId = CodexAuthStore.CHATGPT_PROVIDER_ID,
                    modelId = ChatGptCodexApiClient.FAST_MODEL_ID,
                ),
            )
            while (manager.runningTasks().isNotEmpty() || store.task(task.id)?.status != AgentTaskStatus.COMPLETED) {
                delay(10)
            }
            assertEquals(AgentTaskStatus.COMPLETED, store.task(task.id)?.status)
            manager.dispose()
        }
    }

    @Test
    fun switchingChatGptAccountCancelsAndPurgesPreviousAccountTasks() = runBlocking {
        withTimeout(5_000) {
            val prefs = newPrefs()
            val auth = newAuthStore(prefs)
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost()
            val gate = CompletableDeferred<SubAgentRunResult>()
            val cancelled = CompletableDeferred<String>()
            val backend = object : SubAgentBackend {
                override val id = AgentTask.LOCAL_BACKEND_ID
                override suspend fun run(task: AgentTask, onProgress: (String) -> Unit): SubAgentRunResult = gate.await()
                override suspend fun cancel(taskId: String) { cancelled.complete(taskId) }
            }

            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = backend,
                fallbackMainProviderId = { CodexAuthStore.CHATGPT_PROVIDER_ID },
                host = host,
            )

            val task = (manager.start("Private job", "Analyze private notes") as AgentTaskStartResult.Started).task
            auth.saveOAuth(accountB, null)

            assertEquals(task.id, cancelled.await())
            while (store.task(task.id) != null) delay(10)
            assertTrue(manager.runningTasks().isEmpty())
            assertEquals(1, host.releaseCount)
            manager.dispose()
        }
    }

    @Test
    fun localRunnerFiltersSideEffectingToolsAndActionSkillsAndClosesSkillSession() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveProviderApiKey(ProviderCatalog.openAi.id, "sk-test")
            val closedSessions = mutableListOf<String>()
            val readEntry = SkillCatalogEntry(
                alias = "sk_transit__departures",
                providerId = "transit",
                providerName = "Transit",
                operationId = "departures",
                version = 1,
                label = "Departures",
                description = "Read next departures",
                examples = emptyList(),
                effect = SkillEffect.READ,
                cancellable = false,
                availability = SkillAvailability.READY,
                input = SkillSchema.ObjectType(properties = emptyMap(), required = emptySet()),
                dataCategories = setOf(SkillDataCategory.SCHEDULES),
            )
            val actionEntry = readEntry.copy(
                alias = "sk_relay__send_reply",
                providerId = "relay",
                operationId = "send_reply",
                effect = SkillEffect.ACTION,
            )
            lateinit var gateway: AssistantSkillGateway
            gateway = AssistantSkillGateway(
                object : AssistantSkillTransport {
                    override val supportsSkills = true
                    override fun requestCatalog(): Boolean {
                        gateway.onCatalog(listOf(readEntry, actionEntry), null)
                        return true
                    }
                    // Only what the hub's own contract accepts gets an answer.
                    override fun invoke(request: SkillInvokeRequest): Boolean {
                        val accepted = SkillsContract.parseInvokeRequest(SkillsContract.invokeRequest(request))
                            ?: return false
                        gateway.onResult(
                            SkillResultEnvelope(
                                session = accepted.session,
                                requestKey = accepted.requestKey,
                                invocationId = "invocation-1",
                                providerId = "transit",
                                operationId = "departures",
                                alias = accepted.alias,
                                contractVersion = 1,
                                status = SkillStatus.COMPLETED,
                                data = JSONObject().put("line", "T9"),
                                observedAtMs = 1L,
                            ),
                        )
                        return true
                    }
                    override fun cancel(session: String, requestKey: String): Boolean = true
                    override fun closeSession(session: String): Boolean {
                        closedSessions += session
                        return true
                    }
                },
            )

            val noteStore = AssistantNoteStore(tempFolder.newFolder())
            var offeredToolNames = emptyList<String>()
            var skillResult = ""
            val runner = LocalProviderSubAgentRunner(
                authStore = auth,
                fallbackMainProviderId = { ProviderCatalog.openAi.id },
                providerFactory = { _, registry ->
                    offeredToolNames = registry
                        .availableDefinitions(AssistantProviderFeatures(supportsTools = true, supportsVision = false))
                        .map(AssistantToolDefinition::name)
                    object : AiProvider {
                        override val id = ProviderCatalog.openAi.id
                        override val displayName = "OpenAI"
                        override fun streamEvents(request: ChatRequest): Flow<AiProviderEvent> = flow {
                            emit(AiProviderEvent.Started("m1"))
                            skillResult = registry
                                .newExecutionPhase(AssistantProviderFeatures(supportsTools = true, supportsVision = false))
                                .execute(AssistantToolCall("call-1", "sk_transit__departures", "{}"))
                                .let { (it as AssistantToolResult.Json).text }
                            emit(
                                AiProviderEvent.MessageDone(
                                    ChatMessage(
                                        role = "assistant",
                                        content = "SUMMARY:\nAll clear.\n\nDETAILS:\nDetailed check complete.",
                                    ),
                                ),
                            )
                        }
                        override suspend fun cancel(requestId: String) = Unit
                    }
                },
                readOnlyBaseTools = {
                    listOf(
                        ListNotesTool(noteStore),
                        TakeNoteTool(noteStore), // sideEffecting = true, MUST be filtered out!
                    )
                },
                skillGateway = gateway,
            )

            val task = AgentTask(
                id = UUID.randomUUID().toString(),
                title = "Filter test",
                prompt = "Check departures and notes",
                createdAtMs = 1_000L,
            )
            val outcome = runner.run(task) {}

            assertEquals("All clear.", outcome.summary)
            assertTrue(LIST_NOTES_TOOL_NAME in offeredToolNames)
            assertTrue("sk_transit__departures" in offeredToolNames)
            assertFalse(TAKE_NOTE_TOOL_NAME in offeredToolNames)
            assertFalse("sk_relay__send_reply" in offeredToolNames)
            assertEquals("completed", JSONObject(skillResult).getString("status"))
            assertEquals("T9", JSONObject(skillResult).getJSONObject("data").getString("line"))
            assertEquals(1, closedSessions.size)
            assertTrue(SkillsContract.SESSION_ID.matches(closedSessions.single()))
        }
    }

    @Test
    fun mainAssistantAgentToolsValidateExecuteAndCancel() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost().apply { isSessionOpen = true }
            val gate = CompletableDeferred<SubAgentRunResult>()
            val backend = object : SubAgentBackend {
                override val id = AgentTask.LOCAL_BACKEND_ID
                override suspend fun run(task: AgentTask, onProgress: (String) -> Unit): SubAgentRunResult = gate.await()
                override suspend fun cancel(taskId: String) = Unit
            }
            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = backend,
                fallbackMainProviderId = { CodexAuthStore.CHATGPT_PROVIDER_ID },
                host = host,
            )

            val tools = assistantAgentTaskTools(
                managerProvider = { manager },
                store = store,
                enabled = auth::subAgentEnabled,
                webAccess = { SubAgentWebAccess.NATIVE },
            )
            assertTrue(tools.all { it.parametersSchema.isStrictCompatible() })

            val delegateTool = tools.first { it.name == DELEGATE_TASK_TOOL_NAME }
            val listTool = tools.first { it.name == LIST_AGENT_TASKS_TOOL_NAME }
            val getTool = tools.first { it.name == GET_AGENT_TASK_TOOL_NAME }
            val cancelTool = tools.first { it.name == CANCEL_AGENT_TASK_TOOL_NAME }

            val startValidation = delegateTool.validate(
                """{"title":"Hotel Tokyo","task":"Find 3 hotels in Tokyo under 100 EUR","context":null}""",
            )
            assertTrue(startValidation is AssistantToolValidation.Valid)
            val startResult = delegateTool.execute(
                AssistantToolCall("c1", DELEGATE_TASK_TOOL_NAME, "{}"),
                (startValidation as AssistantToolValidation.Valid).arguments,
            )
            assertTrue(startResult is AssistantToolResult.Json)
            val taskId = JSONObject((startResult as AssistantToolResult.Json).text).getString("task_id")

            val listResult = listTool.execute(
                AssistantToolCall("c2", LIST_AGENT_TASKS_TOOL_NAME, "{}"),
                JSONObject().put("limit", 5),
            ) as AssistantToolResult.Json
            assertEquals(1, JSONObject(listResult.text).getInt("count"))

            // Cancel with null task_id cancels the single running task.
            val cancelResult = cancelTool.execute(
                AssistantToolCall("c3", CANCEL_AGENT_TASK_TOOL_NAME, "{}"),
                JSONObject().put("task_id", JSONObject.NULL),
            ) as AssistantToolResult.Json
            assertEquals("cancelled", JSONObject(cancelResult.text).getString("status"))
            assertEquals(AgentTaskStatus.CANCELLED, store.task(taskId)?.status)

            val getResult = getTool.execute(
                AssistantToolCall("c4", GET_AGENT_TASK_TOOL_NAME, "{}"),
                JSONObject().put("task_id", taskId),
            ) as AssistantToolResult.Json
            assertEquals(taskId, JSONObject(getResult.text).getString("id"))
            manager.dispose()
        }
    }

    @Test
    fun policyIncludesDelegationRulesAndSummaryOnlyWhenAvailable() {
        val withAgent = NexusAgentPolicy.buildSystemPrompt(
            availableToolNames = listOf(DELEGATE_TASK_TOOL_NAME, GET_AGENT_TASK_TOOL_NAME),
            agentTasksSummary = "- [t1] Tokyo hotels (completed, unread)",
        )
        assertTrue(withAgent.contains("delegate_task"))
        assertTrue(withAgent.contains("Tokyo hotels"))

        val withoutAgent = NexusAgentPolicy.buildSystemPrompt(
            availableToolNames = emptyList(),
            agentTasksSummary = "- [t1] Tokyo hotels (completed, unread)",
        )
        assertFalse(withoutAgent.contains("delegate_task"))
        assertFalse(withoutAgent.contains("Tokyo hotels"))
    }

    @Test
    fun localRunnerTimesOutCancelsProviderAndManagerMarksFailed() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveProviderApiKey(ProviderCatalog.openAi.id, "sk-test")
            val store = newTaskStore()
            val host = FakeHost()
            val cancelledId = CompletableDeferred<String>()
            val runner = LocalProviderSubAgentRunner(
                authStore = auth,
                fallbackMainProviderId = { ProviderCatalog.openAi.id },
                providerFactory = { _, _ ->
                    object : AiProvider {
                        override val id = ProviderCatalog.openAi.id
                        override val displayName = "OpenAI"
                        override fun streamEvents(request: ChatRequest): Flow<AiProviderEvent> = flow {
                            emit(AiProviderEvent.Started("m1"))
                            delay(60_000L)
                        }
                        override suspend fun cancel(requestId: String) {
                            cancelledId.complete(requestId)
                        }
                    }
                },
                readOnlyBaseTools = { emptyList() },
                timeoutMs = 150L,
            )
            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = runner,
                fallbackMainProviderId = { ProviderCatalog.openAi.id },
                host = host,
            )

            val task = (manager.start("Slow task", "Wait forever") as AgentTaskStartResult.Started).task
            assertEquals(task.id, cancelledId.await())
            while (manager.runningTasks().isNotEmpty() || host.shownNotices.isEmpty()) delay(10)
            assertEquals(AgentTaskStatus.FAILED, store.task(task.id)?.status)
            assertEquals("Task timed out before finishing.", store.task(task.id)?.errorMessage)
            assertEquals(1, host.shownNotices.size)
            assertTrue(manager.onNoticeAction(host.shownNotices.first().actions[1].id)) // Later
            assertEquals(1, host.hideNoticeCount)
            assertEquals(1, host.releaseCount)
            manager.dispose()
        }
    }

    private fun gatedBackend(gates: Map<String, CompletableDeferred<SubAgentRunResult>>) = object : SubAgentBackend {
        override val id = AgentTask.LOCAL_BACKEND_ID
        override suspend fun run(task: AgentTask, onProgress: (String) -> Unit) = gates.getValue(task.title).await()
        override suspend fun cancel(taskId: String) = Unit
    }

    private fun runResult(summary: String) =
        SubAgentRunResult(summary, summary, CodexAuthStore.CHATGPT_PROVIDER_ID, ChatGptCodexApiClient.FAST_MODEL_ID)

    @Test
    fun resultsArrivingWhileAssistantIsOpenAreAnnouncedWhenItCloses() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost().apply { isSessionOpen = true }
            val gates = listOf("First", "Second").associateWith { CompletableDeferred<SubAgentRunResult>() }
            val manager = AgentTaskManager(
                this, auth, store, gatedBackend(gates), { CodexAuthStore.CHATGPT_PROVIDER_ID }, host,
            )
            gates.keys.forEach { manager.start(it, "p") }
            gates.getValue("First").complete(runResult("one"))
            while (manager.runningTasks().size > 1) delay(10)
            gates.getValue("Second").complete(runResult("two"))
            while (manager.runningTasks().isNotEmpty()) delay(10)
            assertTrue(host.shownNotices.isEmpty())
            assertEquals(0, host.releaseCount)

            // The hub's client still reports the session open while it delivers the close.
            manager.onSessionClosed()
            val alert = host.shownNotices.single()
            assertTrue(alert.title!!.contains("Second"))
            assertEquals("+1 more · ask Assistant", alert.footer)

            // The hide of the answer band that closed with the session must not end the alert.
            manager.onNoticeClosed(NexusNoticeCloseReason.OWNER)
            assertEquals(0, host.releaseCount)
            manager.onNoticeClosed(NexusNoticeCloseReason.TIMEOUT)
            assertEquals(1, host.releaseCount)
            manager.onSessionClosed()
            assertEquals(1, host.shownNotices.size)
            manager.dispose()
        }
    }

    @Test
    fun pageConfirmationHoldsBothQueuedAndNewTaskAlertsUntilTheBandCloses() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val host = FakeHost().apply { isSessionOpen = true }
            val gates = listOf("During turn", "During confirmation").associateWith { CompletableDeferred<SubAgentRunResult>() }
            val manager = AgentTaskManager(
                this, auth, newTaskStore(), gatedBackend(gates), { CodexAuthStore.CHATGPT_PROVIDER_ID }, host,
            )
            gates.keys.forEach { manager.start(it, "p") }
            gates.getValue("During turn").complete(runResult("one"))
            while (manager.runningTasks().size > 1) delay(10)
            host.hasActiveBand = true
            host.isSessionOpen = false
            manager.onSessionClosed()
            gates.getValue("During confirmation").complete(runResult("two"))
            while (manager.runningTasks().isNotEmpty()) delay(10)
            assertTrue(host.shownNotices.isEmpty())
            host.hasActiveBand = false
            manager.onSessionClosed()
            assertEquals("+1 more · ask Assistant", host.shownNotices.single().footer)
            manager.dispose()
        }
    }

    @Test
    fun resultReadThroughAssistantBeforeClosingIsNotAnnouncedAgain() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost().apply { isSessionOpen = true }
            val gate = CompletableDeferred(runResult("done"))
            val manager = AgentTaskManager(
                this, auth, store, gatedBackend(mapOf("Task" to gate)), { CodexAuthStore.CHATGPT_PROVIDER_ID }, host,
            )
            val task = (manager.start("Task", "p") as AgentTaskStartResult.Started).task
            while (manager.runningTasks().isNotEmpty()) delay(10)
            store.markRead(task.id)
            manager.onSessionClosed()
            assertTrue(host.shownNotices.isEmpty())
            assertEquals(1, host.releaseCount)
            manager.dispose()
        }
    }

    @Test
    fun stalePurgeFollowsTheStoredLoginWithoutARunningManager() {
        val prefs = newPrefs()
        val auth = newAuthStore(prefs)
        val store = newTaskStore()
        fun seed() {
            store.upsert(
                AgentTask(
                    id = "chatgpt", title = "t", prompt = "p", accountScope = "acct-a",
                    providerId = CodexAuthStore.CHATGPT_PROVIDER_ID, status = AgentTaskStatus.COMPLETED, createdAtMs = 1L,
                ),
            )
            store.upsert(
                AgentTask(
                    id = "other", title = "t", prompt = "p", providerId = ProviderCatalog.openAi.id,
                    status = AgentTaskStatus.COMPLETED, createdAtMs = 1L,
                ),
            )
        }
        seed()
        auth.saveOAuth(accountA, null)
        assertEquals(0, store.purgeStaleChatGptTasks(auth))

        // A login the keystore cannot read right now is not a sign-out.
        val unreadable = CodexAuthStore(prefs, encryptSecret = { it }, decryptSecret = { error("keystore") })
        assertEquals(0, store.purgeStaleChatGptTasks(unreadable))
        assertNotNull(store.task("chatgpt"))

        auth.saveOAuth(accountB, null)
        assertEquals(1, store.purgeStaleChatGptTasks(auth))
        assertNull(store.task("chatgpt"))

        seed()
        auth.clearChatGptAuth()
        assertEquals(1, store.purgeStaleChatGptTasks(auth))
        assertNull(store.task("chatgpt"))
        assertNotNull(store.task("other"))
    }

    @Test
    fun localRunnerSearchesTheSharedWorkspaceAfterAssistantClosedAndStopsWhenItIsWithdrawn() = runBlocking {
        withTimeout(10_000) {
            val directory = tempFolder.newFolder()
            WorkspaceStore(directory).apply {
                selectTree(WorkspaceStoreTest.TREE, "Documents", enable = true)
                publish(
                    WorkspaceIndex(
                        snapshot().state.settings.generation,
                        listOf(
                            WorkspaceDocument(
                                WorkspaceEntry("notice", "notice.txt", modifiedAtMs = 10, sizeBytes = 21),
                                listOf(WorkspaceChunk(0, "Notice is two months.")),
                            ),
                        ),
                        1_000,
                    ),
                )
            }
            // As after a process start: the stored index loads, but nothing has validated it yet.
            val gateway = FakeWorkspaceGateway().apply { put("notice", "notice.txt", "Notice is two months.") }
            val workspaceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val controller = WorkspaceController(WorkspaceStore(directory), gateway, workspaceScope)
            val auth = newAuthStore()
            auth.saveProviderApiKey(ProviderCatalog.openAi.id, "sk-test")
            var output = ""
            var disableAfterSearch = false
            val runner = LocalProviderSubAgentRunner(
                authStore = auth,
                fallbackMainProviderId = { ProviderCatalog.openAi.id },
                providerFactory = { _, registry ->
                    object : AiProvider {
                        override val id = ProviderCatalog.openAi.id
                        override val displayName = "OpenAI"
                        override fun streamEvents(request: ChatRequest): Flow<AiProviderEvent> = flow {
                            request.beforeSend?.invoke()
                            val phase = registry.newExecutionPhase(
                                AssistantProviderFeatures(
                                    supportsTools = true, supportsVision = false, supportsWorkspaceSearch = true,
                                ),
                            )
                            output = (
                                phase.execute(
                                    AssistantToolCall("c1", SUBAGENT_WORKSPACE_SEARCH_TOOL_NAME, """{"query":"notice"}"""),
                                ) as AssistantToolResult.Json
                                ).text
                            if (disableAfterSearch) controller.setEnabled(false)
                            request.beforeSend?.invoke()
                            emit(AiProviderEvent.MessageDone(ChatMessage(role = "assistant", content = "Two months.")))
                        }
                        override suspend fun cancel(requestId: String) = Unit
                    }
                },
                readOnlyBaseTools = { emptyList() },
                openWorkspace = { SubAgentWorkspace(controller) },
            )
            val task = AgentTask(id = "workspace-task", title = "t", prompt = "p", createdAtMs = 1L)
            try {
                assertEquals("Two months.", runner.run(task) {}.summary)
                assertTrue(JSONObject(output).getString("excerpts").contains("two months"))
                assertEquals(0, gateway.activeObservers)

                disableAfterSearch = true
                val failure = runCatching { runner.run(task) {} }.exceptionOrNull()
                assertEquals("Workspace access changed while this task was running.", failure?.message)
                assertEquals(0, gateway.activeObservers)
            } finally {
                workspaceScope.cancel()
            }
        }
    }

    @Test
    fun webResearchIsPromisedOnlyWhenTheSubAgentProviderCanSearch() {
        val auth = newAuthStore()
        assertEquals(SubAgentWebAccess.NATIVE, SubAgentWebAccess.of(auth, CodexAuthStore.CHATGPT_PROVIDER_ID))
        assertEquals(SubAgentWebAccess.NONE, SubAgentWebAccess.of(auth, ProviderCatalog.openAi.id))

        var access = SubAgentWebAccess.NATIVE
        val tool = DelegateTaskTool({ error("unused") }, { true }, { access })
        assertTrue(tool.description.contains("web research"))
        access = SubAgentWebAccess.NONE
        assertFalse(tool.description.contains("web research"))
        assertTrue(tool.description.contains("no web access"))

        fun policy(web: SubAgentWebAccess) = NexusAgentPolicy.buildSystemPrompt(
            availableToolNames = listOf(DELEGATE_TASK_TOOL_NAME),
            agentWebAccess = web,
        )
        assertTrue(policy(SubAgentWebAccess.NATIVE).contains("multi-step web research"))
        assertFalse(policy(SubAgentWebAccess.NONE).contains("multi-step web research"))
        assertTrue(policy(SubAgentWebAccess.NONE).contains("sub-agent has no web access"))

        fun prompt(web: SubAgentWebAccess) = SubAgentPromptBuilder.buildSystemPrompt(
            availableToolNames = emptyList(),
            allowTextToolFallback = false,
            textToolDefinitions = emptyList(),
            personalMemory = "",
            webAccess = web,
        )
        assertTrue(prompt(SubAgentWebAccess.NATIVE).contains("Use web search"))
        assertFalse(prompt(SubAgentWebAccess.NONE).contains("Use web search"))
        assertTrue(prompt(SubAgentWebAccess.NONE).contains("no web access in this run"))
    }

    @Test
    fun managerEnforcesConcurrencyCapDisabledSettingAndActivityStop() = runBlocking {
        withTimeout(5_000) {
            val auth = newAuthStore()
            auth.saveOAuth(accountA, null)
            val store = newTaskStore()
            val host = FakeHost()
            val gate = CompletableDeferred<SubAgentRunResult>()
            val backend = object : SubAgentBackend {
                override val id = AgentTask.LOCAL_BACKEND_ID
                override suspend fun run(task: AgentTask, onProgress: (String) -> Unit): SubAgentRunResult = gate.await()
                override suspend fun cancel(taskId: String) = Unit
            }
            val manager = AgentTaskManager(
                scope = this,
                authStore = auth,
                taskStore = store,
                backend = backend,
                fallbackMainProviderId = { CodexAuthStore.CHATGPT_PROVIDER_ID },
                host = host,
            )

            auth.setSubAgentEnabled(false)
            val disabled = manager.start("Off", "Should fail")
            assertTrue(disabled is AgentTaskStartResult.Rejected)
            assertEquals("subagent_disabled", (disabled as AgentTaskStartResult.Rejected).code)

            auth.setSubAgentEnabled(true)
            val t1 = (manager.start("Job 1", "First") as AgentTaskStartResult.Started).task
            val t2 = (manager.start("Job 2", "Second") as AgentTaskStartResult.Started).task
            val t3 = manager.start("Job 3", "Third")
            assertTrue(t3 is AgentTaskStartResult.Rejected)
            assertEquals("subagent_busy", (t3 as AgentTaskStartResult.Rejected).code)

            // Stopping Job 1 via activity action rotates the activity to Job 2 and keeps ongoing work held.
            assertTrue(manager.onActivityAction("${AgentTaskManager.ACTION_STOP_PREFIX}${t1.id}"))
            assertEquals(AgentTaskStatus.CANCELLED, store.task(t1.id)?.status)
            assertEquals(1, manager.runningTasks().size)
            assertEquals(0, host.releaseCount)

            // Stopping Job 2 ends the activity and releases ongoing work.
            assertTrue(manager.onActivityAction("${AgentTaskManager.ACTION_STOP_PREFIX}${t2.id}"))
            assertEquals(1, host.endActivityCount)
            assertEquals(1, host.releaseCount)
            manager.dispose()
        }
    }

    @Test
    fun `phone report drops markdown symbols and keeps source urls intact`() {
        assertEquals(
            "Dreame L50S\n\nNavigation. Fast mapping; run auto mode.\nhttps://example.com/a__b__c",
            plainReportText(
                "### Dreame L50S\n\n**Navigation.** Fast mapping; run `auto` mode.\nhttps://example.com/a__b__c",
            ),
        )
        assertEquals("Issue #3 costs 2 ** 3", plainReportText("Issue #3 costs 2 ** 3"))
    }

    private class TestSharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            listener?.let(listeners::add)
        }
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            listener?.let(listeners::remove)
        }

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { clearRequested = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearRequested) values.clear()
                removals.forEach(values::remove)
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                val snapshot = listeners.toList()
                snapshot.forEach { listener ->
                    if (clearRequested) listener.onSharedPreferenceChanged(this@TestSharedPreferences, null)
                    (pending.keys + removals).forEach { key ->
                        listener.onSharedPreferenceChanged(this@TestSharedPreferences, key)
                    }
                }
            }
        }
    }
}
