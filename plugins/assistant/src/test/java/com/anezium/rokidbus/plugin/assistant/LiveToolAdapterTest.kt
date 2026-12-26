package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.shared.skills.SkillChoice
import com.anezium.rokidbus.shared.skills.SkillEffect
import com.anezium.rokidbus.shared.skills.SkillInputRequest
import com.anezium.rokidbus.shared.skills.SkillStatus
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveToolAdapterTest {
    @Test fun failedStartRestoresTheAnswerOrReplacesTheSwitchingStatus() {
        val answers = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (text in listOf("It is noon.", "Switching to Live.", null)) {
            TapTurnResult(true, text).finish({ false }, answers::add, errors::add)
        }
        assertEquals(listOf("It is noon."), answers)
        assertEquals(listOf("Live unavailable", "Live unavailable"), errors)
    }

    @Test fun workspaceAndOtherToolsRequireWearerConsentInEitherOrder() = runTest {
        for (source in listOf("workspace", "before", "after", "provider_progress", "hermes")) {
            val turn = TapEscalation(
                workspaceEvidence = source == "workspace",
                untrustedProvider = source == "hermes",
            )
            val registry = AssistantToolRegistry(listOf(startLiveTool({ true }) { turn }, endLiveTool),
                observeTool = turn::observeTool)
            val phase = registry.newExecutionPhase(AssistantProviderFeatures(true, true))
            val other = AssistantToolCall("other", END_LIVE, "{}")
            if (source == "before") phase.execute(other)
            if (source == "provider_progress") turn.observeProviderProgress()
            phase.execute(AssistantToolCall("start", START_LIVE, "{}"))
            if (source == "after") phase.execute(other)
            assertFalse(turn.canStart(false, false))
            assertTrue(turn.answer("", false) { true }.contains("Tap Go Live"))
            assertEquals("Answer", turn.answer("Answer", false) { true })
        }
    }

    @Test fun tapEscalationIsBoundToOneEnabledTurnWithoutChoicesOrConfirmation() = runTest {
        var enabled = false
        var turn = TapEscalation()
        val registry = AssistantToolRegistry(listOf(startLiveTool({ enabled }) { turn }))
        val features = AssistantProviderFeatures(true, true)
        assertTrue(registry.availableDefinitions(features).isEmpty())
        enabled = true
        val stale = registry.newExecutionPhase(features)
        turn = TapEscalation()
        val call = AssistantToolCall("start", START_LIVE, "{}")
        assertTrue(stale.execute(call) is AssistantToolResult.Error)
        assertFalse(turn.canStart(false, false))
        val phase = registry.newExecutionPhase(features)
        assertTrue(phase.execute(call) is AssistantToolResult.Json)
        assertTrue(turn.canStart(false, false))
        assertEquals("Switching to Live.", turn.answer("", false) { true })
        assertEquals("Sure.", turn.answer("Sure.", false) { true })
        assertEquals("", turn.answer("", true) { true })
        assertEquals("Live unavailable", turn.answer("", false) { false })
        assertFalse(turn.canStart(true, false))
        assertFalse(turn.canStart(false, true))
        val live = LiveToolAdapter(AssistantToolRegistry(listOf(endLiveTool)), AssistantSkillMemory())
        assertEquals(listOf(END_LIVE), live.names)
    }

    @Test fun sanitizeNestedNullableFieldsWithoutStrippingPropertyNames() {
        val schema = JSONObject("""{"${'$'}schema":"x","type":"object","additionalProperties":false,"required":["type","fields"],
          "properties":{"type":{"type":["string","null"]},"fields":{"type":"array","items":{"type":"integer","foo":1}}}}""")
        LiveToolAdapter.sanitizeGemini(schema)
        assertEquals("OBJECT", schema.getString("type"))
        assertEquals("""["fields"]""", schema.getJSONArray("required").toString())
        assertFalse(schema.has("additionalProperties"))
        val props = schema.getJSONObject("properties")
        assertTrue(props.getJSONObject("type").getBoolean("nullable"))
        assertEquals("STRING", props.getJSONObject("type").getString("type"))
        assertFalse(props.getJSONObject("fields").getJSONObject("items").has("foo"))
    }

    @Test fun oncePerTurnAndDuplicateProtection() = runTest {
        var calls = 0
        val tool = object : AssistantToolDefinition {
            override val name = "count"
            override val description = "Count"
            override val sideEffecting = true
            override val parametersSchema = TAKE_PHOTO_PARAMETERS_SCHEMA
            override val progressLabel: String? = null
            override fun isAvailable(context: AssistantToolAvailabilityContext) = true
            override fun validate(argumentsJson: String) = AssistantToolValidation.Valid(JSONObject())
            override suspend fun execute(call: AssistantToolCall, arguments: JSONObject): AssistantToolResult {
                calls++
                return AssistantToolResult.Json("""{"ok":true}""")
            }
        }
        val adapter = LiveToolAdapter(AssistantToolRegistry(listOf(tool)), AssistantSkillMemory())
        assertEquals("function", adapter.declarations(LiveEngine.OPENAI_REALTIME).getJSONObject(0).getString("type"))
        assertFalse(adapter.declarations(LiveEngine.GEMINI_LIVE).getJSONObject(0).has("parameters"))
        assertFalse(adapter.declarations(LiveEngine.GEMINI_LIVE).getJSONObject(0).has("type"))
        suspend fun call(id: String) = adapter.execute(AssistantToolCall(id, "count", "{}")) {}
        assertTrue(call("a").getBoolean("ok"))
        assertFalse(call("b").getBoolean("ok"))
        adapter.nextTurn()
        assertTrue(call("a").getBoolean("ok"))
        assertFalse(call("c").getBoolean("ok"))
        assertEquals(2, calls)
    }

    @Test fun claimOnlyValidatedActionsAndRetryChoicesWithoutReplayingCanonicalDuplicates() = runTest {
        val entry = skillEntry("save", """{"type":"object","properties":{
            "ref":{"type":"string","maxLength":64},"label":{"type":"string","maxLength":40}}}""", SkillEffect.ACTION)
        val transport = FakeSkillTransport()
        val gateway = AssistantSkillGateway(transport).also { transport.gateway = it }
        val memory = AssistantSkillMemory()
        val tool = PluginSkillTool(entry, gateway, { "test-session" }, { "test-turn" }, memory)
        val adapter = LiveToolAdapter(AssistantToolRegistry(emptyList(), dynamicDefinitions = { listOf(tool) }), memory)
        var dispatched = 0
        suspend fun call(id: String, args: String) = adapter.execute(AssistantToolCall(id, entry.alias, args),
            dispatched = { dispatched++ }) {}
        assertEquals(TOOL_ERROR_INVALID_CALL, call("bad", """{"ref":42}""").getString("code"))
        assertEquals(0, dispatched)
        val ref = "r_NORTHNORTHNORTHNORTHNO"
        transport.handler = { skillResult(it, SkillStatus.NEEDS_INPUT, input = SkillInputRequest("ambiguous",
            "Which?", listOf(SkillChoice("North", null, ref)))) }
        repeat(2) { assertEquals("needs_input", call("ask$it", "{}").getString("status")) }
        val chosen = adapter.select(memory.hudChoices()!!.token, 0)!!
        assertEquals(ref, JSONObject(chosen.second).getString("ref"))
        adapter.nextTurn(preserveActions = true)
        transport.handler = { skillResult(it) }
        assertEquals("completed", call("save", """{"ref":"$ref","label":"A"}""").getString("status"))
        assertEquals("completed", call("other", """{"ref":"$ref","label":"B"}""").getString("status"))
        adapter.nextTurn(preserveActions = true)
        assertEquals(TOOL_ERROR_ALREADY_USED,
            call("retry", """{ "label": "A", "ref": "$ref" }""").getString("code"))
        assertEquals(4, dispatched)
        assertEquals(4, transport.invocations.size)
    }

    @Test fun renewWorkspaceAndRejectAChangedSource() = runTest {
        val turns = mutableListOf(FakeWorkspaceTurn())
        val workspace = LiveWorkspace(turns.first(), { FakeWorkspaceTurn().also(turns::add) })
        val adapter = LiveToolAdapter(AssistantToolRegistry(listOf(workspace)), AssistantSkillMemory(), workspace)
        repeat(3) { index ->
            if (index > 0) adapter.nextTurn()
            if (index == 2) turns.last().result = WorkspaceSearchResult("matches", 1)
            val call = AssistantToolCall("1", SEARCH_WORKSPACE_TOOL_NAME, """{"query":"term$index"}""")
            assertFalse(adapter.execute(call) {}.has("code"))
            assertTrue(adapter.valid())
        }
        assertEquals(listOf(1, 1, 1), turns.map { it.executions })
        turns.last().revision++
        assertFalse(adapter.valid())
    }

    @Test fun staleUnusedWorkspaceCanRenewDuringASearchOrAtTheNextTurn() = runTest {
        val stale = FakeWorkspaceTurn().apply { revision++ }
        var fresh: FakeWorkspaceTurn? = null
        val workspace = LiveWorkspace(stale, { fresh })
        val adapter = LiveToolAdapter(AssistantToolRegistry(listOf(workspace)), AssistantSkillMemory(), workspace)
        assertTrue(adapter.valid())
        assertTrue(SEARCH_WORKSPACE_TOOL_NAME in adapter.names)
        adapter.nextTurn()
        assertTrue(adapter.valid())
        assertNull(workspace.turn)
        val ready = FakeWorkspaceTurn()
        fresh = ready
        val call = AssistantToolCall("find", SEARCH_WORKSPACE_TOOL_NAME, """{"query":"term"}""")
        assertFalse(adapter.execute(call) {}.has("code"))
        assertEquals(1, ready.executions)
        ready.revision++
        assertTrue(adapter.valid())
        fresh = FakeWorkspaceTurn()
        adapter.nextTurn()
        assertSame(fresh, workspace.turn)
    }

    @Test fun liveExcludesSendAndPrepareForRelayAndSms() {
        val entries = listOf("relay" to "reply", "sms" to "sms").flatMap { (provider, suffix) ->
            listOf("prepare_", "send_").map { skillEntry(it + suffix).copy(providerId = provider) }
        }
        assertTrue(GatedSkillOperations.modelOffer(entries, confirmable = false).isEmpty())
    }
}
