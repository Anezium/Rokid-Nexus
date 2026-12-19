package com.anezium.rokidbus.plugin.assistant

import org.json.JSONObject
import java.net.HttpURLConnection

internal sealed interface OpenAiChatSseEvent {
    data class Delta(
        val content: String? = null,
        val toolCalls: List<OpenAiChatToolCallDelta> = emptyList(),
        val finishReason: String? = null,
        val responseItem: JSONObject? = null,
        val reasoningContent: String? = null,
    ) : OpenAiChatSseEvent
    data class Error(val message: String) : OpenAiChatSseEvent
    data object Done : OpenAiChatSseEvent
    data object Ignored : OpenAiChatSseEvent
}

internal data class OpenAiChatToolCallDelta(
    val index: Int,
    val id: String? = null,
    val nameFragment: String? = null,
    val argumentsFragment: String? = null,
)

internal object OpenAiChatSseParser {
    fun parseData(payload: String): OpenAiChatSseEvent {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return OpenAiChatSseEvent.Ignored
        if (trimmed == "[DONE]") return OpenAiChatSseEvent.Done

        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return OpenAiChatSseEvent.Ignored
        json.optJSONObject("error")?.let { error ->
            return OpenAiChatSseEvent.Error(
                error.optString("message").ifBlank { "OpenAI stream error." },
            )
        }
        val choices = json.optJSONArray("choices") ?: return OpenAiChatSseEvent.Ignored
        val choice = choices.optJSONObject(0) ?: return OpenAiChatSseEvent.Ignored
        val delta = choice.optJSONObject("delta")
        val content = delta
            ?.optionalString("content")
            ?.takeIf(String::isNotEmpty)
        val toolCalls = delta
            ?.optJSONArray("tool_calls")
            ?.let { calls ->
                buildList {
                    for (index in 0 until calls.length()) {
                        val call = calls.optJSONObject(index) ?: continue
                        if (!call.has("index") || call.isNull("index")) continue
                        val callIndex = call.optInt("index", -1)
                        if (callIndex < 0) continue
                        val function = call.optJSONObject("function")
                        add(
                            OpenAiChatToolCallDelta(
                                index = callIndex,
                                id = call.optionalString("id"),
                                nameFragment = function?.optionalString("name"),
                                argumentsFragment = function?.optionalString("arguments"),
                            ),
                        )
                    }
                }
            }
            .orEmpty()
        val finishReason = choice.optionalString("finish_reason")
            ?.takeIf(String::isNotEmpty)
        val reasoningContent = delta?.optionalString("reasoning_content")?.takeIf(String::isNotEmpty)
        return if (content == null && toolCalls.isEmpty() && finishReason == null && reasoningContent == null) {
            OpenAiChatSseEvent.Ignored
        } else {
            OpenAiChatSseEvent.Delta(
                content = content,
                toolCalls = toolCalls,
                finishReason = finishReason,
                reasoningContent = reasoningContent,
            )
        }
    }

    fun parseLine(line: String): OpenAiChatSseEvent {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return OpenAiChatSseEvent.Ignored
        return parseData(trimmed.removePrefix("data:").trim())
    }

    private fun JSONObject.optionalString(name: String): String? =
        if (has(name) && !isNull(name)) optString(name) else null
}

internal fun HttpURLConnection.safeErrorBody(): String = runCatching {
    (errorStream ?: inputStream)
        .bufferedReader(Charsets.UTF_8)
        .use { it.readText() }
        .redactProviderSecrets()
        .take(480)
}.getOrDefault("no error body")

private val PROVIDER_WHITESPACE = Regex("\\s+")
private val BEARER_SECRET = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
private val API_KEY_SECRET = Regex("""\b(sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,})\b""")
private val QUERY_TOKEN_SECRET = Regex("""(?i)(access_token|refresh_token|id_token|token)=([^&\s]+)""")

internal fun Throwable.conciseProviderMessage(fallback: String): String =
    message
        ?.redactProviderSecrets()
        ?.replace(PROVIDER_WHITESPACE, " ")
        ?.trim()
        ?.take(240)
        ?.takeIf(String::isNotBlank)
        ?: fallback

internal fun String.redactProviderSecrets(): String {
    var output = replace(BEARER_SECRET, "Bearer [redacted]")
    output = output.replace(API_KEY_SECRET, "[api-key]")
    output = output.replace(QUERY_TOKEN_SECRET, "$1=[redacted]")
    return output
}
