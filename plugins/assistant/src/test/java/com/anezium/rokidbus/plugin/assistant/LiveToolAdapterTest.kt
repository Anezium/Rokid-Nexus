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
        assertFalse(call("a").getBoolean("ok"))
        assertTrue(call("c").getBoolean("ok"))
        assertEquals(2, calls)
    }
}
