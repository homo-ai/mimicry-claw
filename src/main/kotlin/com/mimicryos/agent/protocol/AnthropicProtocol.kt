package com.mimicryos.agent.protocol

import com.mimicryos.agent.provider.*
import com.mimicryos.agent.core.*
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.*

private fun anyToJsonElement(value: Any): JsonElement = when (value) {
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject { value.forEach { (k, v) -> put(k.toString(), anyToJsonElement(v!!)) } }
    is List<*> -> buildJsonArray { value.forEach { add(anyToJsonElement(it!!)) } }
    else -> JsonPrimitive(value.toString())
}

private fun jsonValueToString(value: JsonElement): String = when (value) {
    is JsonPrimitive -> value.content
    else -> value.toString()
}

class AnthropicProtocol(
    private val baseUrl: String = "https://api.anthropic.com",
    private val apiVersion: String = "2023-06-01",
) : Protocol {
    override val type: ProtocolType = ProtocolType.ANTHROPIC_MESSAGES
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    override fun getEndpoint(provider: ModelProvider, model: String): String = "$baseUrl/v1/messages"

    override fun getHeaders(provider: ModelProvider, config: ProtocolConfig): Map<String, String> {
        val headers = mutableMapOf("Content-Type" to "application/json", "anthropic-version" to apiVersion, "anthropic-beta" to "messages-2023-12-07,tools-2023-12-07")
        when (provider.authConfig.type) {
            AuthType.API_KEY -> provider.authConfig.apiKey?.let { headers["x-api-key"] = it }
            AuthType.BEARER_TOKEN, AuthType.OAUTH2 -> provider.authConfig.accessToken?.let { headers["Authorization"] = "Bearer $it" }
            else -> {}
        }
        return headers
    }

    override fun buildRequest(provider: ModelProvider, model: String, messages: List<APIMessage>, tools: List<APITool>, systemPrompt: String, config: ProtocolConfig): APIRequest {
        val body = buildJsonObject {
            put("model", model)
            put("messages", buildJsonArray {
                messages.forEach { msg -> add(buildApiMessage(msg)) }
            })
            put("system", systemPrompt)
            put("max_tokens", config.maxTokens ?: 4096)
            // put("stream", true)  // streaming handled separately via parseStreamChunk
            config.temperature?.let { put("temperature", it) }
            config.topP?.let { put("top_p", it) }
            if (config.stopSequences.isNotEmpty()) put("stop_sequences", buildJsonArray { config.stopSequences.forEach { add(it) } })
            if (tools.isNotEmpty()) put("tools", buildJsonArray { tools.forEach { tool -> add(buildJsonObject { put("name", tool.name); put("description", tool.description); put("input_schema", buildJsonObject { tool.inputSchema.forEach { (k, v) -> put(k, anyToJsonElement(v)) } }) }) } })
            if (config.thinkingBudget != null) put("thinking", buildJsonObject { put("type", "enabled"); put("budget_tokens", config.thinkingBudget) })
        }
        return APIRequest(url = getEndpoint(provider, model), method = "POST", headers = getHeaders(provider, config), body = body.toString(), timeoutMs = config.timeoutMs)
    }

    private fun buildApiMessage(msg: APIMessage): JsonObject = buildJsonObject {
        put("role", msg.role)
        put("content", buildJsonArray {
            msg.content.forEach { block -> add(buildApiContentBlock(block)) }
        })
    }

    private fun buildApiContentBlock(block: APIContentBlock): JsonObject = when (block) {
        is APIContentBlock.Text -> buildJsonObject { put("type", "text"); put("text", block.text) }
        is APIContentBlock.Thinking -> buildJsonObject { put("type", "thinking"); put("thinking", block.thinking); block.signature?.let { put("signature", it) } }
        is APIContentBlock.ToolUse -> buildJsonObject { put("type", "tool_use"); put("id", block.id); put("name", block.name); put("input", buildJsonObject { block.input.forEach { (k, v) -> put(k, v) } }) }
        is APIContentBlock.ToolResult -> buildJsonObject { put("type", "tool_result"); put("tool_use_id", block.toolUseId); put("content", buildJsonArray { block.content.forEach { add(buildApiResultContent(it)) } }); put("is_error", block.isError) }
        is APIContentBlock.Image -> buildJsonObject { put("type", "image"); put("source", buildJsonObject { put("type", "base64"); put("media_type", block.mediaType); put("data", block.data) }) }
    }

    private fun buildApiResultContent(content: APIResultContent): JsonObject = when (content) {
        is APIResultContent.Text -> buildJsonObject { put("type", "text"); put("text", content.text) }
        is APIResultContent.Image -> buildJsonObject { put("type", "image"); put("source", buildJsonObject { put("type", "base64"); put("media_type", content.mediaType); put("data", content.data) }) }
    }

    

    override fun parseResponse(response: APIResponse): List<APIEvent> {
        if (response.statusCode != 200) return listOf(APIEvent.Error(APIError("api_error", "HTTP ${response.statusCode}: ${response.body}", response.statusCode, response.statusCode in 429..599)))
        val events = mutableListOf<APIEvent>()
        try {
            val obj = json.parseToJsonElement(response.body).jsonObject
            val contentBlocks = mutableListOf<APIContentBlock>()
            obj["content"]?.jsonArray?.forEach { block ->
                val b = block.jsonObject
                when (b["type"]?.jsonPrimitive?.content) {
                    "text" -> contentBlocks.add(APIContentBlock.Text(b["text"]?.jsonPrimitive?.content ?: ""))
                    "tool_use" -> {
                        val input = (b["input"] as? JsonObject)?.mapValues { jsonValueToString(it.value) } ?: emptyMap()
                        contentBlocks.add(APIContentBlock.ToolUse(
                            (b["id"] as? JsonPrimitive)?.content ?: "",
                            (b["name"] as? JsonPrimitive)?.content ?: "",
                            input,
                        ))
                    }
                    "thinking" -> contentBlocks.add(APIContentBlock.Thinking(b["thinking"]?.jsonPrimitive?.content ?: "", b["signature"]?.jsonPrimitive?.content))
                }
            }
            val usage = obj["usage"]?.jsonObject?.let { u ->
                APIUsage(u["input_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0, u["output_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0, u["cache_creation_input_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0, u["cache_read_input_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0)
            }
            val stopReason = obj["stop_reason"]?.jsonPrimitive?.content
            val apiMessage = APIMessage(obj["role"]?.jsonPrimitive?.content ?: "assistant", contentBlocks, usage = usage, stopReason = stopReason, model = obj["model"]?.jsonPrimitive?.content)
            events.add(APIEvent.MessageStart(apiMessage))
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStart(i, contentBlocks[i])) }
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStop(i)) }
            stopReason?.let { events.add(APIEvent.MessageDelta(APIDelta.StopReason(it), usage)) }
            usage?.let { events.add(APIEvent.Usage(it)) }
            events.add(APIEvent.MessageStop())
        } catch (e: Exception) { events.add(APIEvent.Error(APIError("parse_error", "Failed to parse: ${e.message}", null, false))) }
        return events
    }

    override fun parseStreamChunk(chunk: String): List<APIEvent> {
        val events = mutableListOf<APIEvent>()
        if (chunk.trim().isEmpty()) return events
        chunk.split("\n").forEach { line -> if (!line.startsWith("data: ")) return@forEach; val data = line.substring(6); if (data == "[DONE]") { events.add(APIEvent.MessageStop()); return@forEach }
            try { val obj = json.parseToJsonElement(data).jsonObject; when (obj["type"]?.jsonPrimitive?.content) { "message_start" -> { val m = obj["message"]?.jsonObject; events.add(APIEvent.MessageStart(APIMessage(m?.get("role")?.jsonPrimitive?.content ?: "assistant", emptyList(), model = m?.get("model")?.jsonPrimitive?.content))) }; "content_block_start" -> { val b = obj["content_block"]?.jsonObject; val idx = obj["index"]?.jsonPrimitive?.content?.toInt() ?: 0; when (b?.get("type")?.jsonPrimitive?.content) { "text" -> events.add(APIEvent.ContentBlockStart(idx, APIContentBlock.Text(""))); "tool_use" -> events.add(APIEvent.ContentBlockStart(idx, APIContentBlock.ToolUse(b["id"]?.jsonPrimitive?.content ?: "", b["name"]?.jsonPrimitive?.content ?: "", emptyMap()))); "thinking" -> events.add(APIEvent.ContentBlockStart(idx, APIContentBlock.Thinking(""))) } }; "content_block_delta" -> { val d = obj["delta"]?.jsonObject; val idx = obj["index"]?.jsonPrimitive?.content?.toInt() ?: 0; when (d?.get("type")?.jsonPrimitive?.content) { "text_delta" -> events.add(APIEvent.ContentBlockDelta(idx, APIDelta.TextDelta(d["text"]?.jsonPrimitive?.content ?: ""))); "thinking_delta" -> events.add(APIEvent.ContentBlockDelta(idx, APIDelta.ThinkingDelta(d["thinking"]?.jsonPrimitive?.content ?: ""))); "tool_use_delta" -> events.add(APIEvent.ContentBlockDelta(idx, APIDelta.ToolUseDelta(d["id"]?.jsonPrimitive?.content, d["name"]?.jsonPrimitive?.content, d["input"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }))) } }; "content_block_stop" -> { events.add(APIEvent.ContentBlockStop(obj["index"]?.jsonPrimitive?.content?.toInt() ?: 0)) }; "message_delta" -> { val d = obj["delta"]?.jsonObject; val u = obj["usage"]?.jsonObject; events.add(APIEvent.MessageDelta(if (d?.get("stop_reason") != null) APIDelta.StopReason(d["stop_reason"]!!.jsonPrimitive.content) else APIDelta.TextDelta(""), u?.let { APIUsage(it["input_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0, it["output_tokens"]?.jsonPrimitive?.content?.toLong() ?: 0) })) }; "message_stop" -> events.add(APIEvent.MessageStop()); "error" -> { val e = obj["error"]?.jsonObject; events.add(APIEvent.Error(APIError(e?.get("type")?.jsonPrimitive?.content ?: "error", e?.get("message")?.jsonPrimitive?.content ?: "Unknown error", null, true))) } } } catch (_: Exception) {}
        }
        return events
    }

    override fun formatToolResult(toolUseId: String, result: ToolResultBlockParam): APIMessage = APIMessage("user", listOf(APIContentBlock.ToolResult(toolUseId, result.content.map { when (it) { is ResultContent.Text -> APIResultContent.Text(it.text); is ResultContent.Image -> APIResultContent.Image(it.source.mediaType, it.source.data); is ResultContent.ToolUse -> APIResultContent.Text("") } }, result.isError)))

    private fun emptyProvider(): ModelProvider = object : ModelProvider {
        override val id = ""; override val name = ""; override val type = ProviderType.ANTHROPIC
        override val authConfig = AuthConfig(type = AuthType.NONE)
        override val supportedProtocols = listOf(ProtocolType.ANTHROPIC_MESSAGES)
        override val defaultProtocol: ProtocolType = ProtocolType.ANTHROPIC_MESSAGES
        override fun getProtocol(type: ProtocolType): Protocol = this@AnthropicProtocol
        override suspend fun listModels(): List<ModelInfo> = emptyList()
        override suspend fun getModelCapabilities(modelId: String): ModelCapabilities? = null
        override fun validate(): ValidationResult = ValidationResult(true)
        override suspend fun refreshAuth(): AuthResult = AuthResult(true)
    }
}

class OpenAIChatProtocol(private val baseUrl: String = "https://api.openai.com/v1") : Protocol {
    override val type: ProtocolType = ProtocolType.OPENAI_CHAT_COMPLETIONS
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    override fun getEndpoint(provider: ModelProvider, model: String): String {
        val trimmed = baseUrl.trimEnd('/')
        // Users often paste the full .../chat/completions URL into the Base URL field;
        // don't append the path a second time.
        return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
    }

    override fun getHeaders(provider: ModelProvider, config: ProtocolConfig): Map<String, String> {
        val h = mutableMapOf("Content-Type" to "application/json")
        when (provider.authConfig.type) {
            AuthType.API_KEY -> provider.authConfig.apiKey?.let { h["Authorization"] = "Bearer $it" }
            AuthType.BEARER_TOKEN, AuthType.OAUTH2 -> provider.authConfig.accessToken?.let { h["Authorization"] = "Bearer $it" }
            else -> {}
        }
        return h
    }

    override fun buildRequest(provider: ModelProvider, model: String, messages: List<APIMessage>, tools: List<APITool>, systemPrompt: String, config: ProtocolConfig): APIRequest {
        val body = buildJsonObject {
            put("model", model)
            put("messages", buildJsonArray {
                if (systemPrompt.isNotEmpty()) add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
                messages.forEach { msg -> add(buildApiMessage(msg)) }
            })
            if (tools.isNotEmpty()) put("tools", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", buildJsonObject { tool.inputSchema.forEach { (k, v) -> put(k, anyToJsonElement(v)) } })
                        })
                    })
                }
            })
            config.maxTokens?.let { put("max_tokens", it) }
            config.temperature?.let { put("temperature", it) }
            config.topP?.let { put("top_p", it) }
        }
        return APIRequest(url = getEndpoint(provider, model), method = "POST", headers = getHeaders(provider, config), body = body.toString(), timeoutMs = config.timeoutMs)
    }

    private fun buildApiMessage(msg: APIMessage): JsonObject = buildJsonObject {
        val contentBlocks = msg.content.filterIsInstance<APIContentBlock.Text>()
        val toolUseBlocks = msg.content.filterIsInstance<APIContentBlock.ToolUse>()
        val toolResultBlocks = msg.content.filterIsInstance<APIContentBlock.ToolResult>()
        put("role", if (toolResultBlocks.isNotEmpty()) "tool" else msg.role)

        // OpenAI Chat Completions requires a plain string for text content. Sending an
        // array of strings is rejected with HTTP 400 by OpenAI-compatible gateways
        // (DeepSeek, Spark/Xinghuo, Moonshot, custom proxies).
        val textContent = contentBlocks.joinToString("\n") { it.text }
        if (textContent.isNotEmpty()) {
            put("content", textContent)
        } else if (toolUseBlocks.isEmpty()) {
            put("content", "")
        }
        if (toolUseBlocks.isNotEmpty()) {
            put("tool_calls", buildJsonArray {
                toolUseBlocks.forEach { block ->
                    add(buildJsonObject {
                        put("id", block.id)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", block.name)
                            put("arguments", buildJsonObject { block.input.forEach { (k, v) -> put(k, v) } }.toString())
                        })
                    })
                }
            })
        }
        if (toolResultBlocks.isNotEmpty()) {
            put("tool_call_id", toolResultBlocks.first().toolUseId)
            val joined = toolResultBlocks.flatMap { b -> b.content.mapNotNull { (it as? APIResultContent.Text)?.text } }.joinToString("\n")
            put("content", joined)
        }
    }

    override fun parseResponse(response: APIResponse): List<APIEvent> {
        if (response.statusCode != 200) {
            val detail = runCatching {
                val o = json.parseToJsonElement(response.body).jsonObject
                (o["error"]?.let { it as? JsonObject }?.get("message")?.let { it as? JsonPrimitive }?.contentOrNull)
                    ?: (o["message"]?.let { it as? JsonPrimitive }?.contentOrNull)
                    ?: response.body.take(300)
            }.getOrDefault(response.body.take(300))
            return listOf(APIEvent.Error(APIError("http_error", "HTTP ${response.statusCode}: $detail", response.statusCode, response.statusCode in 429..599)))
        }
        return try {
            val obj = json.parseToJsonElement(response.body) as? JsonObject ?: return listOf(APIEvent.Error(APIError("parse_error", "Response root is not an object", 0, false)))
            val events = mutableListOf<APIEvent>()
            val choices = (obj["choices"] as? JsonArray) ?: return listOf(APIEvent.Error(APIError("parse_error", "Missing choices in response: " + response.body.take(200), 0, false)))
            val choice = choices.firstOrNull() as? JsonObject ?: return listOf(APIEvent.Error(APIError("parse_error", "Empty choices", 0, false)))
            val message = choice["message"] as? JsonObject
            val finishReason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull

            val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val toolCalls: MutableList<QueryEngine.ToolCall> = mutableListOf()
            // Many OpenAI-compatible providers (e.g. Spark MaaS) send "tool_calls": null.
            // In kotlinx.serialization JsonNull is non-null, so .jsonArray would throw.
            val toolArray = message?.get("tool_calls") as? JsonArray
            toolArray?.forEach { tcEl ->
                val tcObj = tcEl as? JsonObject ?: return@forEach
                val fn = tcObj["function"] as? JsonObject
                val argsStr = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull ?: "{}"
                toolCalls.add(
                    QueryEngine.ToolCall(
                        id = (tcObj["id"] as? JsonPrimitive)?.contentOrNull ?: "",
                        name = (fn?.get("name") as? JsonPrimitive)?.contentOrNull ?: "",
                        input = try {
                            (json.parseToJsonElement(argsStr) as? JsonObject)?.mapValues { if (it.value is JsonPrimitive && it.value !is JsonNull) it.value.jsonPrimitive.content else it.value.toString() } ?: emptyMap()
                        } catch (e: Exception) { emptyMap() }
                    )
                )
            }

            val usage = obj["usage"] as? JsonObject
            val inputTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.longOrNull ?: 0L
            val outputTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.longOrNull ?: 0L

            val contentBlocks = mutableListOf<APIContentBlock>()
            if (content.isNotEmpty()) contentBlocks.add(APIContentBlock.Text(content))
            toolCalls.forEach { tc ->
                contentBlocks.add(APIContentBlock.ToolUse(tc.id, tc.name, tc.input))
            }

            val apiMessage = APIMessage(
                role = (message?.get("role") as? JsonPrimitive)?.contentOrNull ?: "assistant",
                content = contentBlocks,
                usage = APIUsage(inputTokens, outputTokens, 0L, 0L),
                stopReason = finishReason,
                model = (obj["model"] as? JsonPrimitive)?.contentOrNull,
            )

            events.add(APIEvent.MessageStart(apiMessage))
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStart(i, contentBlocks[i])) }
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStop(i)) }
            events.add(APIEvent.MessageDelta(APIDelta.StopReason(finishReason ?: "stop"), APIUsage(inputTokens, outputTokens, 0L, 0L)))
            events.add(APIEvent.MessageStop())
            events
        } catch (e: Exception) {
            listOf(APIEvent.Error(APIError("parse_error", "Parse error: ${e.message}", 0, false)))
        }
    }

    override fun parseStreamChunk(chunk: String): List<APIEvent> {
        val events = mutableListOf<APIEvent>()
        val lines = chunk.split("\n")
        for (line in lines) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data == "[DONE]") {
                events.add(APIEvent.MessageStop())
                continue
            }
            try {
                val obj = json.parseToJsonElement(data) as? JsonObject ?: continue
                val choices = obj["choices"] as? JsonArray ?: continue
                val choice = choices.firstOrNull() as? JsonObject ?: continue
                val delta = choice["delta"] as? JsonObject
                val finishReason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
                val content = (delta?.get("content") as? JsonPrimitive)?.contentOrNull
                val toolCalls: MutableList<QueryEngine.ToolCall> = mutableListOf()
                (delta?.get("tool_calls") as? JsonArray)?.forEach { tc ->
                    val tcObj = tc.jsonObject
                    val fn = tcObj["function"]?.jsonObject
                    val argsStr = fn?.get("arguments")?.jsonPrimitive?.content ?: "{}"
                    val argsMap = try {
                        json.parseToJsonElement(argsStr).jsonObject?.mapValues { it.value.toString() } ?: emptyMap()
                    } catch (e: Exception) { emptyMap() }
                    toolCalls.add(QueryEngine.ToolCall(
                        id = tcObj["id"]?.jsonPrimitive?.content ?: "",
                        name = fn?.get("name")?.jsonPrimitive?.content ?: "",
                        input = argsMap
                    ))
                }

                if (content != null && content.isNotEmpty()) {
                    events.add(APIEvent.ContentBlockDelta(0, APIDelta.TextDelta(content)))
                }
                toolCalls.forEach { tc ->
                    events.add(APIEvent.ContentBlockStart(0, APIContentBlock.ToolUse(tc.id, tc.name, tc.input)))
                }
                if (finishReason != null) {
                    events.add(APIEvent.MessageDelta(APIDelta.StopReason(finishReason), null))
                }
            } catch (e: Exception) { /* skip malformed chunks */ }
        }
        return events
    }

    override fun formatToolResult(toolUseId: String, result: ToolResultBlockParam): APIMessage = APIMessage("tool", listOf(APIContentBlock.ToolResult(toolUseId, result.content.map { when (it) { is ResultContent.Text -> APIResultContent.Text(it.text); is ResultContent.Image -> APIResultContent.Image(it.source.mediaType, it.source.data); is ResultContent.ToolUse -> APIResultContent.Text("") } }, result.isError)))

    private fun emptyProvider(): ModelProvider = object : ModelProvider {
        override val id = ""; override val name = ""; override val type = ProviderType.OPENAI
        override val authConfig = AuthConfig(type = AuthType.NONE)
        override val supportedProtocols = listOf(ProtocolType.OPENAI_CHAT_COMPLETIONS)
        override val defaultProtocol: ProtocolType = ProtocolType.OPENAI_CHAT_COMPLETIONS
        override fun getProtocol(type: ProtocolType): Protocol = this@OpenAIChatProtocol
        override suspend fun listModels(): List<ModelInfo> = emptyList()
        override suspend fun getModelCapabilities(modelId: String): ModelCapabilities? = null
        override fun validate(): ValidationResult = ValidationResult(true)
        override suspend fun refreshAuth(): AuthResult = AuthResult(true)
    }
}

class GeminiProtocol(private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta") : Protocol {
    override val type: ProtocolType = ProtocolType.GOOGLE_GEMINI
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    override fun getEndpoint(provider: ModelProvider, model: String): String = "$baseUrl/models/$model:generateContent"

    override fun getHeaders(provider: ModelProvider, config: ProtocolConfig): Map<String, String> {
        val h = mutableMapOf("Content-Type" to "application/json")
        val apiKey = provider.authConfig.apiKey
        if (apiKey != null) h["x-goog-api-key"] = apiKey
        return h
    }

    override fun buildRequest(provider: ModelProvider, model: String, messages: List<APIMessage>, tools: List<APITool>, systemPrompt: String, config: ProtocolConfig): APIRequest {
        val body = buildJsonObject {
            put("contents", buildJsonArray {
                messages.forEach { msg ->
                    add(buildJsonObject {
                        put("role", if (msg.role == "assistant") "model" else "user")
                        put("parts", buildJsonArray {
                            msg.content.forEach { block ->
                                when (block) {
                                    is APIContentBlock.Text -> add(buildJsonObject { put("text", block.text) })
                                    is APIContentBlock.ToolUse -> add(buildJsonObject {
                                        put("functionCall", buildJsonObject {
                                            put("name", block.name)
                                            put("args", buildJsonObject { block.input.forEach { (k, v) -> put(k, anyToJsonElement(v)) } })
                                        })
                                    })
                                    is APIContentBlock.ToolResult -> add(buildJsonObject {
                                        put("functionResponse", buildJsonObject {
                                            put("name", block.toolUseId)
                                            put("response", buildJsonObject {
                                                block.content.forEach { rc ->
                                                    when (rc) {
                                                        is APIResultContent.Text -> put("result", buildJsonObject { put("text", rc.text) })
                                                        else -> {}
                                                    }
                                                }
                                            })
                                        })
                                    })
                                    else -> add(buildJsonObject { put("text", "") })
                                }
                            }
                        })
                    })
                }
            })
            if (systemPrompt.isNotEmpty()) put("systemInstruction", buildJsonObject { put("parts", buildJsonArray { add(buildJsonObject { put("text", systemPrompt) }) }) })
            if (tools.isNotEmpty()) put("tools", buildJsonArray {
                add(buildJsonObject {
                    put("functionDeclarations", buildJsonArray {
                        tools.forEach { tool ->
                            add(buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", buildJsonObject { tool.inputSchema.forEach { (k, v) -> put(k, anyToJsonElement(v)) } })
                            })
                        }
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                config.maxTokens?.let { put("maxOutputTokens", it) }
                config.temperature?.let { put("temperature", it) }
                config.topP?.let { put("topP", it) }
            })
        }
        val headers = mutableMapOf("Content-Type" to "application/json")
        provider.authConfig.apiKey?.let { headers["x-goog-api-key"] = it }
        return APIRequest(url = getEndpoint(provider, model), method = "POST", headers = headers, body = body.toString(), timeoutMs = config.timeoutMs)
    }

    override fun parseResponse(response: APIResponse): List<APIEvent> {
        if (response.statusCode != 200) {
            return listOf(APIEvent.Error(APIError("http_error", "HTTP ${response.statusCode}", response.statusCode, false)))
        }
        return try {
            val obj = json.parseToJsonElement(response.body).jsonObject
            val events = mutableListOf<APIEvent>()
            val candidates = obj["candidates"]?.jsonArray ?: return emptyList()
            val candidate = candidates.firstOrNull()?.jsonObject ?: return emptyList()
            val content = candidate["content"]?.jsonObject
            val parts = content?.get("parts")?.jsonArray ?: return emptyList()
            val finishReason = candidate["finishReason"]?.jsonPrimitive?.content

            val contentBlocks = mutableListOf<APIContentBlock>()
            val toolCalls = mutableListOf<QueryEngine.ToolCall>()

            parts.forEach { part ->
                val partObj = part.jsonObject
                partObj["text"]?.let { text -> contentBlocks.add(APIContentBlock.Text(text.jsonPrimitive.content)) }
                partObj["functionCall"]?.let { fc ->
                    val fcObj = fc.jsonObject
                    val name = fcObj["name"]?.jsonPrimitive?.content ?: ""
                    val args = fcObj["args"]?.jsonObject?.mapValues { if (it.value is JsonPrimitive) it.value.jsonPrimitive.content else it.value.toString() } ?: emptyMap()
                    toolCalls.add(QueryEngine.ToolCall("call_${toolCalls.size}", name, args))
                }
            }

            toolCalls.forEach { tc ->
                contentBlocks.add(APIContentBlock.ToolUse(tc.id, tc.name, tc.input))
            }

            val usage = obj["usageMetadata"]?.jsonObject
            val inputTokens = usage?.get("promptTokenCount")?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val outputTokens = usage?.get("candidatesTokenCount")?.jsonPrimitive?.content?.toLongOrNull() ?: 0L

            val apiMessage = APIMessage(
                role = "assistant",
                content = contentBlocks,
                usage = APIUsage(inputTokens, outputTokens, 0L, 0L),
                stopReason = finishReason,
                model = obj["modelVersion"]?.jsonPrimitive?.content
            )

            events.add(APIEvent.MessageStart(apiMessage))
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStart(i, contentBlocks[i])) }
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStop(i)) }
            events.add(APIEvent.MessageDelta(APIDelta.StopReason(finishReason ?: "STOP"), APIUsage(inputTokens, outputTokens, 0L, 0L)))
            events.add(APIEvent.MessageStop())
            events
        } catch (e: Exception) {
            listOf(APIEvent.Error(APIError("parse_error", "Parse error: ${e.message}", 0, false)))
        }
    }

    override fun parseStreamChunk(chunk: String): List<APIEvent> {
        val events = mutableListOf<APIEvent>()
        val lines = chunk.split("\n")
        for (line in lines) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            try {
                val obj = json.parseToJsonElement(data).jsonObject
                val candidates = obj["candidates"]?.jsonArray ?: continue
                val candidate = candidates.firstOrNull()?.jsonObject ?: continue
                val content = candidate["content"]?.jsonObject
                val parts = content?.get("parts")?.jsonArray
                val finishReason = candidate["finishReason"]?.jsonPrimitive?.content

                parts?.forEach { part ->
                    val partObj = part.jsonObject
                    partObj["text"]?.let { text ->
                        events.add(APIEvent.ContentBlockDelta(0, APIDelta.TextDelta(text.jsonPrimitive.content)))
                    }
                    partObj["functionCall"]?.let { fc ->
                        val fcObj = fc.jsonObject
                        val name = fcObj["name"]?.jsonPrimitive?.content ?: ""
                        val args = fcObj["args"]?.jsonObject?.mapValues { if (it.value is JsonPrimitive) it.value.jsonPrimitive.content else it.value.toString() } ?: emptyMap()
                        events.add(APIEvent.ContentBlockStart(0, APIContentBlock.ToolUse("call_0", name, args)))
                    }
                }
                if (finishReason != null) {
                    events.add(APIEvent.MessageDelta(APIDelta.StopReason(finishReason), null))
                }
            } catch (e: Exception) { /* skip malformed chunks */ }
        }
        return events
    }

    override fun formatToolResult(toolUseId: String, result: ToolResultBlockParam): APIMessage {
        val blocks = result.content.map { rc ->
            when (rc) {
                is ResultContent.Text -> APIResultContent.Text(rc.text)
                is ResultContent.Image -> APIResultContent.Image(rc.source.mediaType, rc.source.data)
                is ResultContent.ToolUse -> APIResultContent.Text("")
            }
        }
        return APIMessage("user", listOf(APIContentBlock.ToolResult(toolUseId, blocks, result.isError)))
    }

    private fun emptyProvider(): ModelProvider = object : ModelProvider {
        override val id = ""; override val name = ""; override val type = ProviderType.GOOGLE
        override val authConfig = AuthConfig(type = AuthType.NONE)
        override val supportedProtocols = listOf(ProtocolType.GOOGLE_GEMINI)
        override val defaultProtocol: ProtocolType = ProtocolType.GOOGLE_GEMINI
        override fun getProtocol(type: ProtocolType): Protocol = this@GeminiProtocol
        override suspend fun listModels(): List<ModelInfo> = emptyList()
        override suspend fun getModelCapabilities(modelId: String): ModelCapabilities? = null
        override fun validate(): ValidationResult = ValidationResult(true)
        override suspend fun refreshAuth(): AuthResult = AuthResult(true)
    }
}

/**
 * OpenAI Responses API (POST {base}/responses). Differs from Chat Completions:
 * system prompt goes to `instructions`, tool calls/results are top-level input
 * items (`function_call` / `function_call_output`), and output arrives in an
 * `output` array of typed items.
 */
class OpenAIResponsesProtocol(private val baseUrl: String = "https://api.openai.com/v1") : Protocol {
    override val type: ProtocolType = ProtocolType.OPENAI_RESPONSES
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    override fun getEndpoint(provider: ModelProvider, model: String): String {
        val trimmed = baseUrl.trimEnd('/')
        return if (trimmed.endsWith("/responses")) trimmed else "$trimmed/responses"
    }

    override fun getHeaders(provider: ModelProvider, config: ProtocolConfig): Map<String, String> {
        val h = mutableMapOf("Content-Type" to "application/json")
        when (provider.authConfig.type) {
            AuthType.API_KEY -> provider.authConfig.apiKey?.let { h["Authorization"] = "Bearer $it" }
            AuthType.BEARER_TOKEN, AuthType.OAUTH2 -> provider.authConfig.accessToken?.let { h["Authorization"] = "Bearer $it" }
            else -> {}
        }
        return h
    }

    override fun buildRequest(provider: ModelProvider, model: String, messages: List<APIMessage>, tools: List<APITool>, systemPrompt: String, config: ProtocolConfig): APIRequest {
        val input = mutableListOf<JsonObject>()
        messages.forEach { msg ->
            val text = msg.content.filterIsInstance<APIContentBlock.Text>().joinToString("\n") { it.text }
            if (text.isNotBlank()) {
                input.add(buildJsonObject { put("role", msg.role); put("content", text) })
            }
            msg.content.filterIsInstance<APIContentBlock.ToolResult>().forEach { tr ->
                input.add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", tr.toolUseId)
                    put("output", tr.content.mapNotNull { (it as? APIResultContent.Text)?.text }.joinToString("\n"))
                })
            }
            msg.content.filterIsInstance<APIContentBlock.ToolUse>().forEach { tu ->
                input.add(buildJsonObject {
                    put("type", "function_call")
                    put("call_id", tu.id)
                    put("name", tu.name)
                    put("arguments", buildJsonObject { tu.input.forEach { (k, v) -> put(k, anyToJsonElement(v)) } }.toString())
                })
            }
        }
        val body = buildJsonObject {
            put("model", model)
            if (systemPrompt.isNotEmpty()) put("instructions", systemPrompt)
            put("input", buildJsonArray { input.forEach { add(it) } })
            if (tools.isNotEmpty()) put("tools", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", buildJsonObject { tool.inputSchema.forEach { (k, v) -> put(k, anyToJsonElement(v)) } })
                    })
                }
            })
            put("max_output_tokens", config.maxTokens ?: 4096)
            config.temperature?.let { put("temperature", it) }
            config.topP?.let { put("top_p", it) }
        }
        return APIRequest(url = getEndpoint(provider, model), method = "POST", headers = getHeaders(provider, config), body = body.toString(), timeoutMs = config.timeoutMs)
    }

    override fun parseResponse(response: APIResponse): List<APIEvent> {
        if (response.statusCode != 200) {
            val detail = runCatching {
                val o = json.parseToJsonElement(response.body) as? JsonObject
                (o?.get("error")?.let { it as? JsonObject }?.get("message")?.let { it as? JsonPrimitive }?.contentOrNull)
                    ?: response.body.take(300)
            }.getOrDefault(response.body.take(300))
            return listOf(APIEvent.Error(APIError("http_error", "HTTP ${response.statusCode}: $detail", response.statusCode, response.statusCode in 429..599)))
        }
        return try {
            val obj = json.parseToJsonElement(response.body) as? JsonObject
                ?: return listOf(APIEvent.Error(APIError("parse_error", "Response root is not an object", 0, false)))
            val output = obj["output"] as? JsonArray
                ?: return listOf(APIEvent.Error(APIError("parse_error", "Missing output in response: " + response.body.take(200), 0, false)))

            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<QueryEngine.ToolCall>()
            output.forEach { el ->
                when (val item = el as? JsonObject) {
                    null -> {}
                    else -> when (item["type"]?.jsonPrimitive?.contentOrNull) {
                        "message" -> (item["content"] as? JsonArray)?.forEach { c ->
                            val part = c as? JsonObject ?: return@forEach
                            if (part["type"]?.jsonPrimitive?.contentOrNull == "output_text") {
                                (part["text"] as? JsonPrimitive)?.contentOrNull?.let { textParts.add(it) }
                            }
                        }
                        "function_call" -> toolCalls.add(
                            QueryEngine.ToolCall(
                                id = (item["call_id"] as? JsonPrimitive)?.contentOrNull ?: "",
                                name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: "",
                                input = try {
                                    (json.parseToJsonElement((item["arguments"] as? JsonPrimitive)?.contentOrNull ?: "{}") as? JsonObject)
                                        ?.mapValues { if (it.value is JsonPrimitive && it.value !is JsonNull) it.value.jsonPrimitive.content else it.value.toString() } ?: emptyMap()
                                } catch (e: Exception) { emptyMap() }
                            )
                        )
                        else -> {}
                    }
                }
            }
            val usage = obj["usage"] as? JsonObject
            val inputTokens = (usage?.get("input_tokens") as? JsonPrimitive)?.longOrNull ?: 0L
            val outputTokens = (usage?.get("output_tokens") as? JsonPrimitive)?.longOrNull ?: 0L
            val finishReason = when (obj["status"]?.jsonPrimitive?.contentOrNull) {
                "completed" -> "stop"
                "incomplete" -> "max_tokens"
                else -> "stop"
            }

            val contentBlocks = mutableListOf<APIContentBlock>()
            val text = textParts.joinToString("\n")
            if (text.isNotEmpty()) contentBlocks.add(APIContentBlock.Text(text))
            toolCalls.forEach { tc -> contentBlocks.add(APIContentBlock.ToolUse(tc.id, tc.name, tc.input)) }

            val apiMessage = APIMessage(
                role = "assistant",
                content = contentBlocks,
                usage = APIUsage(inputTokens, outputTokens, 0L, 0L),
                stopReason = finishReason,
                model = (obj["model"] as? JsonPrimitive)?.contentOrNull,
            )
            val events = mutableListOf<APIEvent>()
            events.add(APIEvent.MessageStart(apiMessage))
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStart(i, contentBlocks[i])) }
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStop(i)) }
            events.add(APIEvent.MessageDelta(APIDelta.StopReason(finishReason), APIUsage(inputTokens, outputTokens, 0L, 0L)))
            events.add(APIEvent.MessageStop())
            events
        } catch (e: Exception) {
            listOf(APIEvent.Error(APIError("parse_error", "Parse error: ${e.message}", 0, false)))
        }
    }

    override fun formatToolResult(toolUseId: String, result: ToolResultBlockParam): APIMessage =
        APIMessage("user", listOf(APIContentBlock.ToolResult(toolUseId, result.content.map { when (it) {
            is ResultContent.Text -> APIResultContent.Text(it.text)
            is ResultContent.Image -> APIResultContent.Image(it.source.mediaType, it.source.data)
            is ResultContent.ToolUse -> APIResultContent.Text("")
        } }, result.isError)))

    override fun parseStreamChunk(chunk: String): List<APIEvent> {
        // Streaming over the Responses API uses SSE events with typed payloads;
        // until the engine switches to streaming transport, fall back to non-stream.
        return try {
            val obj = json.parseToJsonElement(chunk) as? JsonObject ?: return emptyList()
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
            when (type) {
                "response.output_text.delta" -> {
                    val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (delta.isNotEmpty()) listOf(APIEvent.ContentBlockDelta(0, APIDelta.TextDelta(delta))) else emptyList()
                }
                "response.completed", "response.done" -> listOf(APIEvent.MessageStop())
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}

/**
 * Google Interactions API (the successor to generateContent, used by `client.interactions.create()`).
 *
 * Wire shape (from the google-genai SDK quickstart):
 * - POST {base}/interactions
 * - auth: header `x-goog-api-key`
 * - request: {"model": ..., "input": <string | steps array>, "systemInstruction": "...",
 *             "tools": [{"type":"function","name","description","parameters"}],
 *             "generationConfig": {"maxOutputTokens","temperature",...}, "store": false}
 * - tool calls come back as steps with type "function_call" (name / callId / arguments JSON string)
 * - tool results are sent as input steps: {"type":"function_result","name","callId","result"}
 * - text answers arrive as steps with type "text" (blocks with text) / outputText convenience
 */
class GoogleInteractionsProtocol(private val baseUrl: String = "https://generativelanguage.googleapis.com/v1") : Protocol {
    override val type: ProtocolType = ProtocolType.GOOGLE_GEMINI
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; prettyPrint = false }

    override fun getEndpoint(provider: ModelProvider, model: String): String {
        val trimmed = baseUrl.trimEnd('/')
        return if (trimmed.endsWith("/interactions")) trimmed else "$trimmed/interactions"
    }

    override fun getHeaders(provider: ModelProvider, config: ProtocolConfig): Map<String, String> {
        val h = mutableMapOf("Content-Type" to "application/json")
        provider.authConfig.apiKey?.let { h["x-goog-api-key"] = it }
        return h
    }

    override fun buildRequest(provider: ModelProvider, model: String, messages: List<APIMessage>, tools: List<APITool>, systemPrompt: String, config: ProtocolConfig): APIRequest {
        val input = mutableListOf<JsonObject>()
        messages.forEach { msg ->
            val text = msg.content.filterIsInstance<APIContentBlock.Text>().joinToString("\n") { it.text }
            if (text.isNotBlank()) input.add(buildJsonObject { put("type", "user_input"); put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }) })
            msg.content.filterIsInstance<APIContentBlock.ToolUse>().forEach { tu ->
                input.add(buildJsonObject {
                    put("type", "function_call")
                    put("callId", tu.id)
                    put("name", tu.name)
                    put("arguments", buildJsonObject { tu.input.forEach { (k, v) -> put(k, anyToJsonElement(v)) } }.toString())
                })
            }
            msg.content.filterIsInstance<APIContentBlock.ToolResult>().forEach { tr ->
                input.add(buildJsonObject {
                    put("type", "function_result")
                    put("name", tr.toolUseId)
                    put("callId", tr.toolUseId)
                    put("result", tr.content.mapNotNull { (it as? APIResultContent.Text)?.text }.joinToString("\n"))
                })
            }
        }
        val body = buildJsonObject {
            put("model", model)
            put("input", buildJsonArray { input.forEach { add(it) } })
            if (systemPrompt.isNotEmpty()) put("systemInstruction", systemPrompt)
            if (tools.isNotEmpty()) put("tools", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", buildJsonObject { tool.inputSchema.forEach { (k, v) -> put(k, anyToJsonElement(v)) } })
                    })
                }
            })
            put("store", false)
            put("generationConfig", buildJsonObject {
                put("maxOutputTokens", config.maxTokens ?: 4096)
                config.temperature?.let { put("temperature", it) }
                config.topP?.let { put("topP", it) }
            })
        }
        return APIRequest(url = getEndpoint(provider, model), method = "POST", headers = getHeaders(provider, config), body = body.toString(), timeoutMs = config.timeoutMs)
    }

    override fun parseResponse(response: APIResponse): List<APIEvent> {
        if (response.statusCode != 200) {
            val detail = runCatching {
                val o = json.parseToJsonElement(response.body) as? JsonObject
                (o?.get("error")?.let { it as? JsonObject }?.get("message")?.let { it as? JsonPrimitive }?.contentOrNull)
                    ?: response.body.take(300)
            }.getOrDefault(response.body.take(300))
            return listOf(APIEvent.Error(APIError("http_error", "HTTP ${response.statusCode}: $detail", response.statusCode, response.statusCode in 429..599)))
        }
        return try {
            val obj = json.parseToJsonElement(response.body) as? JsonObject
                ?: return listOf(APIEvent.Error(APIError("parse_error", "Response root is not an object", 0, false)))
            val steps = obj["steps"] as? JsonArray
                ?: return listOf(APIEvent.Error(APIError("parse_error", "Missing steps: " + response.body.take(200), 0, false)))

            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<QueryEngine.ToolCall>()
            steps.forEach { el ->
                val step = el as? JsonObject ?: return@forEach
                when (step["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> (step["blocks"] as? JsonArray ?: step["content"] as? JsonArray)?.forEach { b ->
                        val block = b as? JsonObject ?: return@forEach
                        (block["text"] as? JsonPrimitive)?.contentOrNull?.let { textParts.add(it) }
                    }
                    "function_call" -> toolCalls.add(
                        QueryEngine.ToolCall(
                            id = (step["callId"] as? JsonPrimitive)?.contentOrNull ?: (step["id"] as? JsonPrimitive)?.contentOrNull ?: "",
                            name = (step["name"] as? JsonPrimitive)?.contentOrNull ?: "",
                            input = try {
                                (json.parseToJsonElement((step["arguments"] as? JsonPrimitive)?.contentOrNull ?: "{}") as? JsonObject)
                                    ?.mapValues { if (it.value is JsonPrimitive && it.value !is JsonNull) it.value.jsonPrimitive.content else it.value.toString() } ?: emptyMap()
                            } catch (e: Exception) { emptyMap() }
                        )
                    )
                    else -> {}
                }
            }
            val usage = obj["usage"] as? JsonObject
            val inputTokens = (usage?.get("inputTokens") as? JsonPrimitive)?.longOrNull
                ?: (usage?.get("promptTokenCount") as? JsonPrimitive)?.longOrNull ?: 0L
            val outputTokens = (usage?.get("outputTokens") as? JsonPrimitive)?.longOrNull
                ?: (usage?.get("candidatesTokenCount") as? JsonPrimitive)?.longOrNull ?: 0L

            val contentBlocks = mutableListOf<APIContentBlock>()
            val text = textParts.joinToString("\n")
            if (text.isNotEmpty()) contentBlocks.add(APIContentBlock.Text(text))
            toolCalls.forEach { tc -> contentBlocks.add(APIContentBlock.ToolUse(tc.id, tc.name, tc.input)) }
            if (contentBlocks.isEmpty()) contentBlocks.add(APIContentBlock.Text(""))

            val apiMessage = APIMessage(
                role = "assistant",
                content = contentBlocks,
                usage = APIUsage(inputTokens, outputTokens, 0L, 0L),
                stopReason = if (toolCalls.isEmpty()) "stop" else "tool_use",
                model = (obj["model"] as? JsonPrimitive)?.contentOrNull,
            )
            val events = mutableListOf<APIEvent>()
            events.add(APIEvent.MessageStart(apiMessage))
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStart(i, contentBlocks[i])) }
            contentBlocks.forEachIndexed { i, _ -> events.add(APIEvent.ContentBlockStop(i)) }
            events.add(APIEvent.MessageDelta(APIDelta.StopReason(apiMessage.stopReason ?: "stop"), APIUsage(inputTokens, outputTokens, 0L, 0L)))
            events.add(APIEvent.MessageStop())
            events
        } catch (e: Exception) {
            listOf(APIEvent.Error(APIError("parse_error", "Parse error: ${e.message}", 0, false)))
        }
    }

    override fun parseStreamChunk(chunk: String): List<APIEvent> {
        return try {
            val obj = json.parseToJsonElement(chunk) as? JsonObject ?: return emptyList()
            when (obj["eventType"]?.jsonPrimitive?.contentOrNull ?: obj["event_type"]?.jsonPrimitive?.contentOrNull) {
                "step.delta" -> {
                    val delta = obj["delta"] as? JsonObject
                    val text = (delta?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (text.isNotEmpty()) listOf(APIEvent.ContentBlockDelta(0, APIDelta.TextDelta(text))) else emptyList()
                }
                "interaction.completed", "interaction.done" -> listOf(APIEvent.MessageStop())
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun formatToolResult(toolUseId: String, result: ToolResultBlockParam): APIMessage =
        APIMessage("user", listOf(APIContentBlock.ToolResult(toolUseId, result.content.map { when (it) {
            is ResultContent.Text -> APIResultContent.Text(it.text)
            is ResultContent.Image -> APIResultContent.Image(it.source.mediaType, it.source.data)
            is ResultContent.ToolUse -> APIResultContent.Text("")
        } }, result.isError)))
}
