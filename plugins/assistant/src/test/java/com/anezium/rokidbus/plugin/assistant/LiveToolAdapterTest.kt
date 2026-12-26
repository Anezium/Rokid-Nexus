package com.anezium.rokidbus.plugin.assistant

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveToolAdapterTest {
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

    @Test fun renewWorkspaceAndRejectAChangedSource() = runTest {
        val turns = mutableListOf(FakeWorkspaceTurn())
        val adapter = LiveToolAdapter(AssistantToolRegistry(listOf(SearchWorkspaceTool())), AssistantSkillMemory(),
            turns.first(), { FakeWorkspaceTurn().also(turns::add) })
        repeat(3) { index ->
            if (index > 0) adapter.nextTurn()
            val call = AssistantToolCall("1", SEARCH_WORKSPACE_TOOL_NAME, """{"query":"term$index"}""")
            assertFalse(adapter.execute(call) {}.has("code"))
            assertTrue(adapter.valid())
        }
        assertEquals(listOf(1, 1, 1), turns.map { it.executions })
        turns.last().revision++
        assertFalse(adapter.valid())
    }

    @Test fun liveExcludesSendAndPrepareForRelayAndSms() {
        val entries = listOf("relay" to "reply", "sms" to "sms").flatMap { (provider, suffix) ->
            listOf("prepare_", "send_").map { skillEntry(it + suffix).copy(providerId = provider) }
        }
        assertTrue(GatedSkillOperations.modelOffer(entries, confirmable = false).isEmpty())
    }
}
