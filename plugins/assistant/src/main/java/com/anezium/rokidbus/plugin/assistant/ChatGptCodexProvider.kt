package com.anezium.rokidbus.plugin.assistant

import com.anezium.rokidbus.shared.skills.SkillLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal sealed interface ChatGptCodexSseEvent {
    data class TextDelta(val text: String) : ChatGptCodexSseEvent
    data class OutputItemAdded(val item: JSONObject) : ChatGptCodexSseEvent
    data class OutputItemDone(val item: JSONObject) : ChatGptCodexSseEvent
    data class WebSearchStarted(val itemId: String) : ChatGptCodexSseEvent
    data class WebSearchCompleted(val itemId: String) : ChatGptCodexSseEvent
    data class StreamError(
        val message: String,
        val type: String,
        val code: String,
        val isTransient: Boolean,
    ) : ChatGptCodexSseEvent
    data object Completed : ChatGptCodexSseEvent
    data object Ignored : ChatGptCodexSseEvent
}

internal object ChatGptCodexSseParser {
    fun parseData(payload: String): ChatGptCodexSseEvent {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return ChatGptCodexSseEvent.Ignored
        if (trimmed == "[DONE]") return ChatGptCodexSseEvent.Completed

        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return ChatGptCodexSseEvent.Ignored
        return when (json.optString("type")) {
            "response.output_text.delta" -> {
                val delta = json.optString("delta")
                if (delta.isEmpty()) {
                    ChatGptCodexSseEvent.Ignored
                } else {
                    ChatGptCodexSseEvent.TextDelta(delta)
                }
            }
            "response.completed" -> ChatGptCodexSseEvent.Completed
            "response.output_item.added" ->
                json.optJSONObject("item")
                    ?.let { item -> ChatGptCodexSseEvent.OutputItemAdded(item) }
                    ?: ChatGptCodexSseEvent.Ignored
            "response.output_item.done" ->
                json.optJSONObject("item")
                    ?.let { item -> ChatGptCodexSseEvent.OutputItemDone(item) }
                    ?: ChatGptCodexSseEvent.Ignored
            "response.web_search_call.in_progress",
            "response.web_search_call.searching",
            -> json.webSearchItemId()
                ?.let { itemId -> ChatGptCodexSseEvent.WebSearchStarted(itemId) }
                ?: ChatGptCodexSseEvent.Ignored
            "response.web_search_call.completed" -> json.webSearchItemId()
                ?.let { itemId -> ChatGptCodexSseEvent.WebSearchCompleted(itemId) }
                ?: ChatGptCodexSseEvent.Ignored
            "response.failed", "error" -> streamError(json)
            else -> ChatGptCodexSseEvent.Ignored
        }
    }

    fun parseLine(line: String): ChatGptCodexSseEvent {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return ChatGptCodexSseEvent.Ignored
        return parseData(trimmed.removePrefix("data:").trim())
    }

    private fun streamError(json: JSONObject): ChatGptCodexSseEvent.StreamError {
        val responseError = json.optJSONObject("response")?.optJSONObject("error")
        val directError = json.optJSONObject("error")
        val error = responseError ?: directError
        val type = error?.optString("type").orEmpty().trim()
        val code = error?.optString("code").orEmpty().trim()
        val message = sequenceOf(
            responseError?.optString("message"),
            directError?.optString("message"),
            json.optString("message"),
        )
            .filterNotNull()
            .map(String::trim)
            .firstOrNull(String::isNotEmpty)
            ?: "ChatGPT Codex response failed."
        return ChatGptCodexSseEvent.StreamError(
            message = message,
            type = type,
            code = code,
            isTransient = type in TRANSIENT_ERROR_MARKERS ||
                code in TRANSIENT_ERROR_MARKERS,
        )
    }

    private val TRANSIENT_ERROR_MARKERS = setOf(
        "server_error",
        "service_unavailable_error",
        "server_is_overloaded",
    )

    private fun JSONObject.webSearchItemId(): String? =
        optString("item_id").takeIf(String::isNotBlank)
}

internal data class ChatGptCodexHttpRequest(
    val endpoint: String,
    val headers: Map<String, String>,
    val body: String,
)

internal data class ChatGptCodexHttpResponse(
    val statusCode: Int,
    val errorBody: String = "",
)

internal data class ChatGptCodexStreamResult(
    val textDeltas: List<String>,
    val outputItems: List<JSONObject>,
)

internal interface ChatGptCodexHttpTransport {
    suspend fun execute(
        requestId: String,
        request: ChatGptCodexHttpRequest,
        consumeData: suspend (String) -> Boolean,
    ): ChatGptCodexHttpResponse

    fun cancel(requestId: String)
}

internal class HttpUrlConnectionChatGptCodexTransport : ChatGptCodexHttpTransport {
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()

    override suspend fun execute(
        requestId: String,
        request: ChatGptCodexHttpRequest,
        consumeData: suspend (String) -> Boolean,
    ): ChatGptCodexHttpResponse {
        val connection = (URL(request.endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 120_000
            doOutput = true
            request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
        }
        activeConnections.put(requestId, connection)?.disconnect()
        try {
            connection.outputStream.use { output ->
                output.write(request.body.toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                return ChatGptCodexHttpResponse(
                    statusCode = status,
                    errorBody = connection.safeErrorBody(),
                )
            }
            readSse(connection, consumeData)
            return ChatGptCodexHttpResponse(statusCode = status)
        } finally {
            activeConnections.remove(requestId, connection)
            connection.disconnect()
        }
    }

    override fun cancel(requestId: String) {
        activeConnections.remove(requestId)?.disconnect()
    }

    private suspend fun readSse(
        connection: HttpURLConnection,
        consumeData: suspend (String) -> Boolean,
    ) {
        BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
            val data = StringBuilder()
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                when {
                    line.isBlank() -> {
                        if (data.isNotEmpty()) {
                            val keepReading = consumeData(data.toString())
                            data.clear()
                            if (!keepReading) return
                        }
                    }
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").trim())
                    }
                }
            }
            if (data.isNotEmpty()) consumeData(data.toString())
        }
    }
}

internal class ChatGptCodexApiClient(
    private val tokenProvider: () -> CodexChatGptOAuthTokenBundle?,
    private val refreshTokens: suspend () -> CodexChatGptOAuthTokenBundle,
    private val transport: ChatGptCodexHttpTransport = HttpUrlConnectionChatGptCodexTransport(),
    private val endpointProvider: () -> String = { DEFAULT_ENDPOINT },
    private val sessionId: String = UUID.randomUUID().toString(),
    private val modelsProvider: () -> List<AvailableModel> = { emptyList() },
) {
    fun streamResponses(
        request: ChatRequest,
        modelId: String,
        reasoningEffort: String = DEFAULT_REASONING_EFFORT,
        toolDefinitions: List<AssistantToolDefinition> = emptyList(),
        requestId: String = request.requestId,
    ): Flow<String> = flow {
        executeResponses(
            request = request,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            input = request.toCodexResponsesInput(),
            toolDefinitions = toolDefinitions,
            requestId = requestId,
        ).textDeltas.forEach { delta -> emit(delta) }
    }

    suspend fun executeResponses(
        request: ChatRequest,
        modelId: String,
        reasoningEffort: String = DEFAULT_REASONING_EFFORT,
        input: JSONArray,
        toolDefinitions: List<AssistantToolDefinition>,
        requestId: String = request.requestId,
        onTextDelta: suspend (String) -> Unit = {},
        onStreamRestart: suspend () -> Unit = {},
        onWebSearchStateChanged: suspend (Boolean) -> Unit = {},
    ): ChatGptCodexStreamResult {
        var tokens = tokenProvider()
            ?: throw IllegalStateException("No ChatGPT sign-in is stored. Sign in again.")
        var refreshedAfterUnauthorized = false
        var retriedTransientStreamFailure = false

        while (true) {
            currentCoroutineContext().ensureActive()
            val textDeltas = mutableListOf<String>()
            val outputItems = mutableListOf<JSONObject>()
            var streamError: ChatGptCodexSseEvent.StreamError? = null
            var completed = false
            val activeWebSearchItemIds = mutableSetOf<String>()
            var webSearchReported = false

            suspend fun reportWebSearch(searching: Boolean) {
                if (webSearchReported == searching) return
                webSearchReported = searching
                onWebSearchStateChanged(searching)
            }

            suspend fun startWebSearch(itemId: String) {
                if (activeWebSearchItemIds.add(itemId) && activeWebSearchItemIds.size == 1) {
                    reportWebSearch(true)
                }
            }

            suspend fun completeWebSearch(itemId: String) {
                if (activeWebSearchItemIds.remove(itemId) && activeWebSearchItemIds.isEmpty()) {
                    reportWebSearch(false)
                }
            }

            suspend fun clearWebSearches() {
                if (activeWebSearchItemIds.isEmpty()) return
                activeWebSearchItemIds.clear()
                reportWebSearch(false)
            }

            val httpRequest = buildHttpRequest(
                request = request,
                modelId = supportedModel(modelId),
                reasoningEffort = supportedReasoningEffort(modelId, reasoningEffort, modelsProvider()),
                input = input,
                toolDefinitions = toolDefinitions,
                tokens = tokens,
            )
            val response = try {
                withContext(Dispatchers.IO) {
                    request.beforeSend?.invoke()
                    transport.execute(requestId, httpRequest) { payload ->
                        when (val event = ChatGptCodexSseParser.parseData(payload)) {
                            is ChatGptCodexSseEvent.TextDelta -> {
                                textDeltas += event.text
                                onTextDelta(event.text)
                                true
                            }
                            is ChatGptCodexSseEvent.OutputItemAdded -> {
                                if (event.item.isWebSearchCall()) {
                                    event.item.itemId()?.let { itemId -> startWebSearch(itemId) }
                                }
                                true
                            }
                            is ChatGptCodexSseEvent.OutputItemDone -> {
                                if (event.item.isWebSearchCall()) {
                                    event.item.itemId()?.let { itemId -> completeWebSearch(itemId) }
                                }
                                outputItems += event.item
                                true
                            }
                            is ChatGptCodexSseEvent.WebSearchStarted -> {
                                startWebSearch(event.itemId)
                                true
                            }
                            is ChatGptCodexSseEvent.WebSearchCompleted -> {
                                completeWebSearch(event.itemId)
                                true
                            }
                            is ChatGptCodexSseEvent.StreamError -> {
                                streamError = event
                                false
                            }
                            ChatGptCodexSseEvent.Completed -> {
                                clearWebSearches()
                                completed = true
                                false
                            }
                            ChatGptCodexSseEvent.Ignored -> true
                        }
                    }
                }
            } finally {
                clearWebSearches()
            }

            if (
                response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED &&
                !refreshedAfterUnauthorized
            ) {
                tokens = try {
                    refreshTokens()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    throw IllegalStateException(
                        "ChatGPT session expired (401). Sign in with ChatGPT again.",
                    )
                }
                refreshedAfterUnauthorized = true
                textDeltas.clear()
                outputItems.clear()
                onStreamRestart()
                continue
            }

            if (response.statusCode !in 200..299) {
                throw ChatGptCodexHttpException(response.statusCode, httpFailureMessage(response))
            }

            streamError?.let { error ->
                if (error.isTransient && !retriedTransientStreamFailure) {
                    retriedTransientStreamFailure = true
                    textDeltas.clear()
                    outputItems.clear()
                    onStreamRestart()
                    continue
                }
                throw IllegalStateException(error.message)
            }

            if (!completed) {
                throw IllegalStateException("ChatGPT Codex response ended unexpectedly.")
            }
            return ChatGptCodexStreamResult(
                textDeltas = textDeltas,
                outputItems = outputItems,
            )
        }
    }

    fun cancel(requestId: String) {
        transport.cancel(requestId)
    }

    private fun buildHttpRequest(
        request: ChatRequest,
        modelId: String,
        reasoningEffort: String,
        input: JSONArray,
        toolDefinitions: List<AssistantToolDefinition>,
        tokens: CodexChatGptOAuthTokenBundle,
    ): ChatGptCodexHttpRequest {
        require(tokens.accessToken.isNotBlank()) { "Stored ChatGPT access token is blank." }
        require(tokens.accountId.isNotBlank()) { "Stored ChatGPT account ID is blank." }
        val body = JSONObject()
            .put("model", modelId)
            .put("instructions", request.systemPrompt?.trim().orEmpty())
            .put("input", input)
            .put("tools", codexTools(toolDefinitions))
            .put("tool_choice", "auto")
            .put("parallel_tool_calls", false)
            .put("store", false)
            .put("stream", true)
            .put("include", JSONArray())
            .put(
                "reasoning",
                JSONObject()
                    .put("effort", reasoningEffort)
                    .put("summary", "auto"),
            )
            .apply {
                if (modelsProvider().firstOrNull { it.id == modelId }?.efforts?.isEmpty() == true) remove("reasoning")
            }
        return ChatGptCodexHttpRequest(
            endpoint = endpointProvider().trim().ifBlank { DEFAULT_ENDPOINT },
            headers = linkedMapOf(
                "Authorization" to "Bearer ${tokens.accessToken}",
                "chatgpt-account-id" to tokens.accountId,
                "OpenAI-Beta" to "responses=experimental",
                "originator" to "codex_cli_rs",
                "session_id" to sessionId,
                "Content-Type" to "application/json",
                "Accept" to "text/event-stream",
            ),
            body = body.toString(),
        )
    }

    private fun httpFailureMessage(response: ChatGptCodexHttpResponse): String {
        val body = response.errorBody
            .redactProviderSecrets()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(480)
            .ifBlank { "no error body" }
        return if (response.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED) {
            "ChatGPT session expired (401). Sign in with ChatGPT again. Server: $body"
        } else {
            "ChatGPT Codex request failed (${response.statusCode}): $body"
        }
    }

    private fun codexTools(toolDefinitions: List<AssistantToolDefinition>): JSONArray =
        JSONArray()
            .put(JSONObject().put("type", "web_search"))
            .apply {
                toolDefinitions.forEach { definition ->
                    put(codexToolDeclaration(definition))
                }
            }

    private fun codexToolDeclaration(definition: AssistantToolDefinition): JSONObject =
        JSONObject()
            .put("type", "function")
            .put("name", definition.name)
            .put("description", definition.description)
            .put("parameters", definition.parametersSchema.toJsonObject())
            // Strict mode rejects the whole request over one incomplete schema; send that one loose.
            .put("strict", definition.strictSchema && definition.parametersSchema.isStrictCompatible())

    companion object {
        const val DEFAULT_ENDPOINT = "https://chatgpt.com/backend-api/codex/responses"
        const val FAST_MODEL_ID = "gpt-6-luna"
        const val BALANCED_MODEL_ID = "gpt-6.1-sol"
        const val TERRA_MODEL_ID = "gpt-6.1-terra"
        const val DEEP_MODEL_ID = "gpt-6-astra"

        // Luna leads: the glasses are a voice surface where the answer has to land
        // before the wearer gives up on it. The deeper tiers are one tap away in
        // settings when a question deserves the wait.
        const val DEFAULT_MODEL_ID = FAST_MODEL_ID

        // Offline defaults; the account catalog can advertise additional models.
        val SUPPORTED_MODEL_IDS = listOf(FAST_MODEL_ID, TERRA_MODEL_ID, BALANCED_MODEL_ID, DEEP_MODEL_ID)

        // A selection saved by an earlier release keeps its tier rather than falling
        // back to the default.
        private val LEGACY_MODEL_ALIASES = mapOf(
            "gpt-5.6-luna" to FAST_MODEL_ID,
            "gpt-5.6-terra" to BALANCED_MODEL_ID,
            "gpt-5.6-sol" to DEEP_MODEL_ID,
            "gpt-6-sol" to BALANCED_MODEL_ID,
        )

        // The catalog's listed caps differ; a live backend probe also accepts none for Luna.
        private val REASONING_EFFORTS_BY_MODEL = mapOf(
            FAST_MODEL_ID to setOf("none", "low", "medium", "high", "xhigh", "max"),
            BALANCED_MODEL_ID to setOf("low", "medium", "high", "xhigh", "ultra"),
            TERRA_MODEL_ID to setOf("low", "medium", "high", "xhigh"),
            DEEP_MODEL_ID to setOf("low", "medium", "high", "xhigh", "ultra"),
        )

        // Luna accepted none in a live Codex backend probe on 2026-10-09; deeper models clamp it to low.
        const val DEFAULT_REASONING_EFFORT = "none"

        // Stored choices are clamped against the selected model at the request boundary.
        val SUPPORTED_REASONING_EFFORTS = setOf("none", "low", "medium", "high", "xhigh")

        fun supportedModel(modelId: String): String {
            val trimmed = modelId.trim()
            return LEGACY_MODEL_ALIASES[trimmed]
                ?: trimmed.takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/+@-]{0,255}")) }
                ?: DEFAULT_MODEL_ID
        }

        fun supportedReasoningEffort(reasoningEffort: String): String =
            reasoningEffort.takeIf(SUPPORTED_REASONING_EFFORTS::contains)
                ?: DEFAULT_REASONING_EFFORT

        fun reasoningEffortsFor(modelId: String): Set<String> =
            REASONING_EFFORTS_BY_MODEL[supportedModel(modelId)] ?: setOf("none")

        /** The effort actually sent for [modelId]: always one that model accepts. */
        fun supportedReasoningEffort(
            modelId: String,
            reasoningEffort: String,
            models: List<AvailableModel> = emptyList(),
        ): String {
            models.firstOrNull { it.id == modelId.trim() }?.let { model ->
                model.effort(reasoningEffort)?.let { return it }
            }
            val allowed = reasoningEffortsFor(modelId)
            val requested = reasoningEffort.trim()
            return when {
                requested in allowed -> requested
                requested == "ultra" && "max" in allowed -> "max"
                requested == "max" && "ultra" in allowed -> "ultra"
                else -> if ("none" in allowed) "none" else "low"
            }
        }
    }
}

internal class ChatGptCodexProvider(
    private val apiClient: ChatGptCodexApiClient,
    private val oauthConfigured: () -> Boolean,
    private val toolRegistry: AssistantToolRegistry,
    private val modelProvider: () -> String = { ChatGptCodexApiClient.DEFAULT_MODEL_ID },
    private val reasoningEffortProvider: () -> String = {
        ChatGptCodexApiClient.DEFAULT_REASONING_EFFORT
    },
    private val maxToolRounds: Int = SkillLimits.ASSISTANT_MAX_TOOL_ROUNDS,
    private val toolBudgetMs: Long = SkillLimits.ASSISTANT_TURN_DEADLINE_MS,
    private val maxExecutedCalls: Int = SkillLimits.ASSISTANT_MAX_EXECUTED_CALLS,
) : AiProvider {
    override val id: String = ID
    override val displayName: String = "ChatGPT"

    override fun streamEvents(request: ChatRequest): Flow<AiProviderEvent> = channelFlow {
        val messageId = UUID.randomUUID().toString()
        send(AiProviderEvent.Started(messageId))
        if (!oauthConfigured()) {
            send(AiProviderEvent.Failed("Sign in with ChatGPT in settings."))
            return@channelFlow
        }

        try {
            val toolPhase = toolRegistry.newExecutionPhase(
                CODEX_PROVIDER_FEATURES,
                request.workspaceVersion,
                request.workspaceTurn,
                maxExecutedCalls = maxExecutedCalls,
            )
            val originalInput = request.toCodexResponsesInput()
            val modelId = request.model ?: modelProvider()
            val reasoningEffort = reasoningEffortProvider()
            val response = StringBuilder()

            suspend fun streamDelta(delta: String) {
                if (delta.isEmpty()) return
                response.append(delta)
                send(AiProviderEvent.TextDelta(messageId, delta))
            }

            suspend fun resetStreamedText() {
                response.clear()
                send(AiProviderEvent.TextReset(messageId))
            }

            suspend fun streamWebSearchState(searching: Boolean) {
                send(
                    AiProviderEvent.Progress(
                        messageId = messageId,
                        message = if (searching) SEARCHING_WEB_LABEL else THINKING_LABEL,
                    ),
                )
            }

            var input = originalInput
            val adapter = object : AssistantLoopAdapter {
                override val maxToolRounds: Int = Int.MAX_VALUE

                override suspend fun pass(tools: List<AssistantToolDefinition>, round: Int): AssistantLoopPass {
                    suspend fun execute(offered: List<AssistantToolDefinition>) = apiClient.executeResponses(
                        request = request,
                        modelId = modelId,
                        reasoningEffort = reasoningEffort,
                        input = input,
                        toolDefinitions = offered,
                        requestId = request.requestId,
                        onTextDelta = ::streamDelta,
                        onStreamRestart = ::resetStreamedText,
                        onWebSearchStateChanged = ::streamWebSearchState,
                    )
                    // A tool declaration the backend refuses must cost the tools, not the answer,
                    // as on the OpenAI-compatible providers.
                    val result = if (round == 0 && tools.isNotEmpty()) {
                        try {
                            execute(tools)
                        } catch (error: ChatGptCodexHttpException) {
                            if (error.statusCode != HTTP_BAD_REQUEST && error.statusCode != HTTP_UNPROCESSABLE) throw error
                            execute(emptyList())
                        }
                    } else {
                        execute(tools)
                    }
                    return AssistantLoopPass(
                        text = response.toString(),
                        toolCalls = result.outputItems.mapNotNull(::parseFunctionCall),
                    )
                }

                override fun appendToolResults(
                    pass: AssistantLoopPass,
                    results: List<Pair<AssistantToolCall, AssistantToolResult>>,
                ) {
                    val replayInput = JSONArray()
                    input.forEachJsonValue(replayInput::put)
                    results.forEach { (call, result) ->
                        replayInput.put(functionCallReplay(call))
                        replayInput.put(functionCallOutput(call, result))
                    }
                    input = replayInput
                }

                override suspend fun resetVisibleText() = resetStreamedText()
            }
            val finalText = AssistantToolLoop(
                phase = toolPhase,
                maxRounds = maxToolRounds,
                toolBudgetMs = toolBudgetMs,
            ).run(adapter)

            send(
                AiProviderEvent.MessageDone(
                    ChatMessage(
                        id = messageId,
                        role = "assistant",
                        content = finalText,
                    ),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            send(
                AiProviderEvent.Failed(
                    error.conciseProviderMessage("ChatGPT Codex request failed."),
                ),
            )
            return@channelFlow
        }
    }.buffer(capacity = 0)

    override suspend fun cancel(requestId: String) {
        apiClient.cancel(requestId)
    }

    companion object {
        const val ID = "chatgpt_codex"
    }
}

internal fun parseFunctionCall(item: JSONObject): AssistantToolCall? {
    if (item.optString("type") != "function_call") return null
    val callId = item.optString("call_id")
    if (callId.isBlank()) return null
    return AssistantToolCall(
        callId = callId,
        name = item.optString("name"),
        argumentsJson = item.optString("arguments"),
    )
}

internal fun functionCallReplay(call: AssistantToolCall): JSONObject =
    JSONObject()
        .put("type", "function_call")
        .put("name", call.name)
        .put("arguments", call.argumentsJson)
        .put("call_id", call.callId)

internal fun functionCallOutput(
    call: AssistantToolCall,
    result: AssistantToolResult,
): JSONObject {
    val output = when (result) {
        is AssistantToolResult.Json -> result.text
        is AssistantToolResult.Image ->
            JSONArray().apply {
                result.caption?.let { caption ->
                    put(JSONObject().put("type", "input_text").put("text", caption))
                }
                put(
                    JSONObject()
                        .put("type", "input_image")
                        .put(
                            "image_url",
                            "data:${result.mimeType};base64,${result.base64}",
                        )
                        .put("detail", "high"),
                )
            }
        is AssistantToolResult.Error ->
            assistantToolErrorJson(result)
    }
    return JSONObject()
        .put("type", "function_call_output")
        .put("call_id", call.callId)
        .put("output", output)
}

// Hand-built so the key order is stable on every org.json implementation
// (Android preserves insertion order, the JVM artifact does not). detailsJson is
// validated at construction to be a JSON object without "ok"/"code" keys, so its
// interior can be spliced verbatim.
internal fun assistantToolErrorJson(result: AssistantToolResult.Error): String =
    buildString {
        append("{\"ok\":false,\"code\":")
        append(JSONObject.quote(result.code))
        result.detailsJson?.let { detailsJson ->
            val interior = JSONObject(detailsJson).toString()
                .removePrefix("{")
                .removeSuffix("}")
            if (interior.isNotEmpty()) {
                append(',')
                append(interior)
            }
        }
        append('}')
    }

internal fun ChatRequest.toCodexResponsesInput(): JSONArray {
    val input = JSONArray()
    history
        .filter { it.role in CODEX_MESSAGE_ROLES }
        .filter { it.content.isNotBlank() || it.photos.isNotEmpty() }
        .takeLast(MAX_CODEX_HISTORY_MESSAGES)
        .forEach { message ->
            val replayedPhotos = message.photos.filterNot(
                PhotoAttachment::isOmittedHistoryPhoto,
            )
            val historyText = buildString {
                append(message.content)
                if (message.photos.isNotEmpty()) {
                    if (isNotBlank()) append('\n')
                    append(PHOTO_HISTORY_MARKER)
                }
            }
            input.put(codexMessage(message.role, historyText, replayedPhotos))
        }
    input.put(codexMessage("user", userText, photos))
    return input
}

private fun codexMessage(
    role: String,
    text: String,
    photos: List<PhotoAttachment>,
): JSONObject {
    // The Responses API types content by direction: an assistant turn replays
    // as output_text and cannot carry input_image; everything else is input.
    val isAssistant = role == "assistant"
    val content = JSONArray()
    val inputText = text.takeIf(String::isNotBlank)
        ?: if (photos.isNotEmpty() && !isAssistant) "Use the attached image." else ""
    content.put(
        JSONObject()
            .put("type", if (isAssistant) "output_text" else "input_text")
            .put("text", inputText),
    )
    if (!isAssistant) {
        photos.forEach { photo ->
            content.put(
                JSONObject()
                    .put("type", "input_image")
                    .put("image_url", "data:${photo.mimeType};base64,${photo.base64}")
                    .put("detail", "high"),
            )
        }
    }
    return JSONObject()
        .put("type", "message")
        .put("role", role)
        .put("content", content)
}

private val CODEX_MESSAGE_ROLES = setOf("system", "developer", "user", "assistant")
private const val MAX_CODEX_HISTORY_MESSAGES = 24
private const val PHOTO_HISTORY_MARKER = "[photo]"

private val CODEX_PROVIDER_FEATURES = AssistantProviderFeatures(
    supportsTools = true,
    supportsVision = true,
)

private const val SEARCHING_WEB_LABEL = "Searching the web…"
private const val THINKING_LABEL = "Thinking…"

private fun JSONObject.isWebSearchCall(): Boolean = optString("type") == "web_search_call"

private fun JSONObject.itemId(): String? = optString("id").takeIf(String::isNotBlank)

private inline fun JSONArray.forEachJsonValue(block: (Any) -> Unit) {
    for (index in 0 until length()) block(get(index))
}

internal class ChatGptCodexHttpException(
    val statusCode: Int,
    message: String,
) : IllegalStateException(message)

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNPROCESSABLE = 422
