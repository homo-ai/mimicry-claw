package com.mimicryos.agent.tools

import com.mimicryos.agent.provider.APIContentBlock
import com.mimicryos.agent.provider.APIResponse
import com.mimicryos.agent.provider.APIMessage
import com.mimicryos.agent.protocol.OpenAIChatProtocol
import com.mimicryos.agent.provider.ProtocolConfig
import com.mimicryos.agent.provider.ProviderType
import com.mimicryos.agent.provider.ModelProvider
import com.mimicryos.agent.provider.AuthConfig
import com.mimicryos.agent.provider.AuthType
import com.mimicryos.agent.provider.Protocol
import com.mimicryos.agent.provider.ProtocolType
import com.mimicryos.agent.provider.ModelInfo
import com.mimicryos.agent.provider.ModelCapabilities
import com.mimicryos.agent.core.ValidationResult
import com.mimicryos.agent.provider.AuthResult
import com.mimicryos.agent.provider.APIEvent
import com.mimicryos.agent.provider.normalizeBaseUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CustomProviderRegressionTest {
    private val provider = object : ModelProvider {
        override val id = "custom"
        override val name = "Custom"
        override val type = ProviderType.CUSTOM
        override val authConfig = AuthConfig(AuthType.BEARER_TOKEN, accessToken = "ak-test")
        override val supportedProtocols = listOf(ProtocolType.OPENAI_CHAT_COMPLETIONS)
        override val defaultProtocol = ProtocolType.OPENAI_CHAT_COMPLETIONS
        override fun getProtocol(type: ProtocolType): Protocol = OpenAIChatProtocol("https://example.com/v2")
        override suspend fun listModels(): List<ModelInfo> = emptyList()
        override suspend fun getModelCapabilities(modelId: String): ModelCapabilities? = null
        override fun validate(): ValidationResult = ValidationResult.SUCCESS
        override suspend fun refreshAuth(): AuthResult = AuthResult(true)
    }

    @Test
    fun `OpenAI request sends text content as string not array`() {
        val proto = OpenAIChatProtocol("https://maas-api.cn-huabei-1.xf-yun.com/v2")
        val req = proto.buildRequest(provider, "spark-x2.6", listOf(APIMessage("user", listOf(APIContentBlock.Text("Hello")))), emptyList(), "", ProtocolConfig(maxTokens = 64))
        val json = Json { ignoreUnknownKeys = true }
        val body = json.parseToJsonElement(req.body).jsonObject
        val content = body["messages"]!!.jsonArray[0].jsonObject["content"]!!
        assertTrue(content is kotlinx.serialization.json.JsonPrimitive, "content must be a string primitive, got: $content")
        assertEquals("Hello", content.jsonPrimitive.content)
    }

    @Test
    fun `Endpoint does not append chat completions twice when full URL is pasted`() {
        val proto = OpenAIChatProtocol("https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions")
        val req = proto.buildRequest(provider, "spark-x2.6", listOf(APIMessage("user", listOf(APIContentBlock.Text("hi")))), emptyList(), "", ProtocolConfig())
        assertEquals("https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions", req.url)
    }

    @Test
    fun `HTTP error surfaces server message body instead of just status code`() {
        val proto = OpenAIChatProtocol("https://maas-api.cn-huabei-1.xf-yun.com/v2")
        val payload = "{\"error\":{\"message\":\"invalid request\",\"type\":\"invalid_request_error\"}}"
        val events = proto.parseResponse(APIResponse(400, emptyMap(), payload))
        val text = events.filterIsInstance<APIEvent.Error>().firstOrNull()?.error?.message.orEmpty()
        assertTrue(text.contains("invalid request"), "server error text must be included, got: $text")
    }

    @Test
    fun `normalizeBaseUrl strips trailing chat completions path`() {
        assertEquals("https://maas-api.cn-huabei-1.xf-yun.com/v2", normalizeBaseUrl("https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions"))
        assertEquals("https://api.example.com/v1", normalizeBaseUrl("https://api.example.com/v1/"))
    }

    @Test
    fun `tool_calls null in text response does not throw`() {
        val proto = OpenAIChatProtocol("https://maas-api.cn-huabei-1.xf-yun.com/v2")
        val payload = "{\"model\":\"spark-x2.6\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"OK\",\"tool_calls\":null}}]}"
        val events = proto.parseResponse(APIResponse(200, emptyMap(), payload))
        val msg = events.filterIsInstance<APIEvent.MessageStart>().firstOrNull()?.message
        assertEquals("OK", msg?.content?.filterIsInstance<APIContentBlock.Text>()?.joinToString("") { it.text })
    }
}
