package com.mimicryos.agent.runtime

import com.mimicryos.agent.app.AppConfig
import com.mimicryos.agent.app.AppFactory
import com.mimicryos.agent.app.CustomProviderRequest
import com.mimicryos.agent.app.MimicryApplicationService
import com.mimicryos.agent.app.TaskRequest
import com.mimicryos.agent.app.TaskRunStatus
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Protocol conformance harness. A local HTTP server implements the wire format of
 * Anthropic Messages, OpenAI Responses and Gemini and *validates* the request that
 * the runtime sends (headers, field names, JSON types). This exercises the full
 * path — provider registry -> protocol -> HTTP -> parser — without vendor API keys.
 */
class ProtocolConformanceTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class MockServer {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val headers = java.util.concurrent.ConcurrentHashMap<String, String>()
        val bodies = java.util.concurrent.ConcurrentHashMap<String, String>()
        val failures = java.util.Collections.synchronizedList(mutableListOf<String>())

        fun start() {
            server.executor = Executors.newFixedThreadPool(4)
            server.start()
        }
        fun stop() { server.stop(0) }
    }

    private fun handle(exchange: HttpExchange, mock: MockServer, responder: (String, JsonObject, HttpExchange, MockServer) -> Pair<Int, String>) {
        val path = exchange.requestURI.path
        val body = exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
        mock.paths.add(path)
        mock.bodies[path] = body
        exchange.requestHeaders.forEach { (k, v) -> mock.headers[k.lowercase()] = v.joinToString(",") }
        val (code, response) = try {
            responder(path, Json.parseToJsonElement(body).jsonObject, exchange, mock)
        } catch (e: Exception) {
            mock.failures.add("invalid JSON body for $path: ${e.message}")
            return send(exchange, 400, """{"error":{"message":"invalid request"}}""")
        }
        send(exchange, code, response)
    }

    private fun send(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun assertShape(ok: Boolean, message: String, mock: MockServer) {
        if (!ok) mock.failures.add(message)
    }

    @Test
    fun `anthropic messages protocol is spoken correctly end to end`() = runBlocking {
        val mock = MockServer()
        mock.server.createContext("/v1/messages") { ex ->
            handle(ex, mock) { _, obj, request, m ->
                assertShape(request.requestHeaders.getFirst("x-api-key") == "secret-anthropic", "x-api-key header missing", m)
                assertShape(request.requestHeaders.getFirst("anthropic-version") != null, "anthropic-version header missing", m)
                assertShape(obj["model"] is JsonPrimitive, "model must be a string", m)
                assertShape(obj["messages"] is JsonArray && (obj["messages"] as JsonArray).isNotEmpty(), "messages must be a non-empty array", m)
                assertShape(obj["max_tokens"] is JsonPrimitive, "max_tokens must be present", m)
                val text = (obj["messages"] as JsonArray).lastOrNull()?.jsonObject?.get("content")?.jsonArray
                    ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty()
                val answer = if (text.contains("tool-test")) "tool" else "ANTHROPIC_OK"
                if (answer == "tool") {
                    200 to """{"id":"msg_1","type":"message","role":"assistant","model":"claude-conformance","content":[{"type":"tool_use","id":"toolu_1","name":"Read","input":{"file_path":"a.txt"}}],"stop_reason":"tool_use","usage":{"input_tokens":5,"output_tokens":3}}"""
                } else {
                    200 to """{"id":"msg_1","type":"message","role":"assistant","model":"claude-conformance","content":[{"type":"text","text":"ANTHROPIC_OK"}],"stop_reason":"end_turn","usage":{"input_tokens":5,"output_tokens":3}}"""
                }
            }
        }
        mock.start()
        runCustomProviderFlow(mock, protocol = "anthropic", baseUrl = "http://127.0.0.1:${mock.port}", apiKey = "secret-anthropic", model = "claude-conformance", expected = "ANTHROPIC_OK")
        assertTrue(mock.paths.contains("/v1/messages"), "expected /v1/messages call, got ${mock.paths}")
        assertTrue(mock.failures.isEmpty(), "wire-format violations: ${mock.failures}")
    }

    @Test
    fun `openai responses protocol is spoken correctly end to end`() = runBlocking {
        val mock = MockServer()
        mock.server.createContext("/v1/responses") { ex ->
            handle(ex, mock) { _, obj, request, m ->
                assertShape(request.requestHeaders.getFirst("Authorization") == "Bearer secret-responses", "Bearer auth header missing", m)
                assertShape(obj["model"] is JsonPrimitive, "model must be a string", m)
                assertShape(obj["input"] is JsonArray && (obj["input"] as JsonArray).isNotEmpty(), "input must be a non-empty array", m)
                assertShape(obj["instructions"] is JsonPrimitive, "instructions (system prompt) must be present", m)
                assertShape(obj["max_output_tokens"] is JsonPrimitive, "max_output_tokens must be present", m)
                200 to """{"id":"resp_1","object":"response","status":"completed","model":"gpt-conformance","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"RESPONSES_OK"}]}],"usage":{"input_tokens":5,"output_tokens":3}}"""
            }
        }
        mock.start()
        runCustomProviderFlow(mock, protocol = "openai-responses", baseUrl = "http://127.0.0.1:${mock.port}/v1", apiKey = "secret-responses", model = "gpt-conformance", expected = "RESPONSES_OK")
        assertTrue(mock.paths.contains("/v1/responses"), "expected /v1/responses call, got ${mock.paths}")
        assertTrue(mock.failures.isEmpty(), "wire-format violations: ${mock.failures}")
    }

    @Test
    fun `gemini protocol is spoken correctly end to end`() = runBlocking {
        val mock = MockServer()
        mock.server.createContext("/v1beta/models") { ex ->
            handle(ex, mock) { path, obj, request, m ->
                assertShape(request.requestHeaders.getFirst("x-goog-api-key") == "secret-gemini", "x-goog-api-key header missing", m)
                assertShape(path.contains(":generateContent"), "path must hit :generateContent, got $path", m)
                assertShape(obj["contents"] is JsonArray && (obj["contents"] as JsonArray).isNotEmpty(), "contents must be non-empty", m)
                200 to """{"candidates":[{"content":{"role":"model","parts":[{"text":"GEMINI_OK"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3},"modelVersion":"gemini-conformance"}"""
            }
        }
        mock.start()
        runCustomProviderFlow(mock, protocol = "gemini", baseUrl = "http://127.0.0.1:${mock.port}/v1beta", apiKey = "secret-gemini", model = "gemini-conformance", expected = "GEMINI_OK")
        assertTrue(mock.paths.any { it.contains(":generateContent") }, "expected generateContent call, got ${mock.paths}")
        assertTrue(mock.failures.isEmpty(), "wire-format violations: ${mock.failures}")
    }

    @Test
    fun `openai chat protocol is spoken correctly end to end`() = runBlocking {
        val mock = MockServer()
        mock.server.createContext("/v1/chat/completions") { ex ->
            handle(ex, mock) { _, obj, request, m ->
                assertShape(request.requestHeaders.getFirst("Authorization") == "Bearer secret-chat", "Bearer auth header missing", m)
                val messages = obj["messages"] as? JsonArray
                assertShape(messages != null && messages.isNotEmpty(), "messages must be a non-empty array", m)
                val user = messages?.lastOrNull()?.jsonObject
                assertShape(user?.get("content") is JsonPrimitive, "content must be a JSON string (not array)", m)
                200 to """{"id":"cht_1","object":"chat.completion","model":"chat-conformance","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"CHAT_OK","tool_calls":null}}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}"""
            }
        }
        mock.start()
        runCustomProviderFlow(mock, protocol = "openai-chat", baseUrl = "http://127.0.0.1:${mock.port}/v1/chat/completions", apiKey = "secret-chat", model = "chat-conformance", expected = "CHAT_OK")
        assertTrue(mock.paths.contains("/v1/chat/completions"), "expected /v1/chat/completions call, got ${mock.paths}")
        assertTrue(mock.failures.isEmpty(), "wire-format violations: ${mock.failures}")
    }

    private suspend fun runCustomProviderFlow(
        mock: MockServer,
        protocol: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        expected: String,
    ) {
        val tempHome = Files.createTempDirectory("mimicry-conformance-home").toFile()
        val projectDir = Files.createTempDirectory("mimicry-conformance-proj").toFile()
        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", tempHome.path)
        val config = AppConfig(projectDir = projectDir.path, providerId = "anthropic", apiKey = "k", interactivePermissions = false)
        val service = MimicryApplicationService(AppFactory.create(config), config)
        val server = RuntimeServer(application = service, publishRuntimeInfo = false, checkExisting = false)
        val info = server.start()
        try {
            val client = RuntimeClient(info)
            val saved = client.saveCustomProvider(
                CustomProviderRequest(
                    name = "conformance-$protocol",
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    models = listOf(model),
                    protocol = protocol,
                )
            )
            assertTrue(saved.ok, "save failed: ${saved.error}")
            val stored = client.listCustomProviders().first { it.protocol == protocol }
            assertTrue(client.setProvider(stored.id), "setProvider failed")
            assertEquals(model, client.runtimeConfig().model, "first model of the custom provider must be selected")

            val task = client.submit(TaskRequest(prompt = "hello conformance"))
            val finished = client.awaitTask(task.id, 20_000)
            assertNotNull(finished)
            assertEquals(TaskRunStatus.COMPLETED, finished.status, "task error: ${finished.error}")
            assertTrue(finished.result.orEmpty().contains(expected), "expected '$expected', got: ${finished.result}")
        } finally {
            server.stop()
            service.shutdown()
            mock.stop()
            System.setProperty("user.home", oldHome)
            tempHome.deleteRecursively()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `google interactions protocol is spoken correctly end to end`() = runBlocking {
        val mock = MockServer()
        mock.server.createContext("/v1/interactions") { ex ->
            handle(ex, mock) { _, obj, request, m ->
                assertShape(request.requestHeaders.getFirst("x-goog-api-key") == "secret-interactions", "x-goog-api-key header missing", m)
                assertShape(obj["model"] is JsonPrimitive, "model must be a string", m)
                assertShape(obj["input"] is JsonArray && (obj["input"] as JsonArray).isNotEmpty(), "input must be a non-empty array", m)
                assertShape(obj["systemInstruction"] is JsonPrimitive, "systemInstruction must be present", m)
                val gen = obj["generationConfig"] as? JsonObject
                assertShape(gen?.get("maxOutputTokens") is JsonPrimitive, "generationConfig.maxOutputTokens must be present", m)
                assertShape(obj["store"] == kotlinx.serialization.json.JsonPrimitive(false), "store must be false for client-side history", m)
                200 to """{"id":"int_1","model":"gemini-conformance","steps":[{"type":"text","blocks":[{"type":"text","text":"INTERACTIONS_OK"}]}],"usage":{"inputTokens":5,"outputTokens":3}}"""
            }
        }
        mock.start()
        runCustomProviderFlow(mock, protocol = "gemini-interactions", baseUrl = "http://127.0.0.1:${mock.port}/v1", apiKey = "secret-interactions", model = "gemini-conformance", expected = "INTERACTIONS_OK")
        assertTrue(mock.paths.contains("/v1/interactions"), "expected /v1/interactions call, got ${mock.paths}")
        assertTrue(mock.failures.isEmpty(), "wire-format violations: ${mock.failures}")
    }
}
