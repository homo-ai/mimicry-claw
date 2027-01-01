package com.mimicryos.agent.provider

import com.mimicryos.agent.core.ValidationResult
import com.mimicryos.agent.protocol.AnthropicProtocol
import com.mimicryos.agent.protocol.GeminiProtocol
import com.mimicryos.agent.protocol.GoogleInteractionsProtocol
import com.mimicryos.agent.protocol.OpenAIChatProtocol
import com.mimicryos.agent.protocol.OpenAIResponsesProtocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * A user-defined provider connection: an OpenAI-compatible endpoint with its own
 * base URL, credential and model list.
 *
 * <p>Stored outside the repository (under the user's home directory) so credentials
 * never end up in version control. The file is written with owner-only permissions
 * where the platform supports it.
 */
@Serializable
data class CustomProviderConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String = "",
    val models: List<String> = emptyList(),
    val protocol: String = "openai-chat",
)

class CustomProviderStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun load(): List<CustomProviderConfig> {
        if (!file.exists()) return emptyList()
        return runCatching { json.decodeFromString(ListSerializer, file.readText()) }.getOrDefault(emptyList())
    }

    fun save(all: List<CustomProviderConfig>) {
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(ListSerializer, all))
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }

    fun upsert(config: CustomProviderConfig): List<CustomProviderConfig> {
        val current = load().filterNot { it.id == config.id }.toMutableList()
        current.add(config)
        save(current)
        return current
    }

    fun remove(id: String): List<CustomProviderConfig> {
        val current = load().filterNot { it.id == id }
        save(current)
        return current
    }

    companion object {
        private val ListSerializer = kotlinx.serialization.builtins.ListSerializer(CustomProviderConfig.serializer())

        /** Default location: ~/.mimicry/providers.json, independent of the project directory. */
        fun defaultFile(): File =
            File(System.getProperty("user.home") ?: ".", ".mimicry/providers.json")
    }
}

/** Builds a registry entry for a custom connection; the wire format follows config.protocol. */
fun customProviderToModelProvider(config: CustomProviderConfig): ModelProvider {
    val models = config.models.filter { it.isNotBlank() }.map {
        ModelInfo(
            id = it,
            name = it,
            providerId = config.id,
            supportsToolCalling = true,
        )
    }
    return CustomModelProvider(config, models)
}

/**
 * A user-defined provider connection that dispatches to the concrete protocol
 * implementation (OpenAI Chat, Anthropic Messages or Gemini) chosen in the form.
 */
class CustomModelProvider(
    private val config: CustomProviderConfig,
    private val models: List<ModelInfo>,
) : ModelProvider {
    override val id = config.id
    override val name = config.name
    override val type = ProviderType.CUSTOM
    // API_KEY so each protocol emits its own auth header: Anthropic -> x-api-key,
    // Gemini -> x-goog-api-key, OpenAI* -> Authorization: Bearer.
    override val authConfig = AuthConfig(AuthType.API_KEY, apiKey = config.apiKey.ifBlank { null })
    private val protocolName = CustomProtocols.normalize(config.protocol)

    override val supportedProtocols = listOf(protocolType())
    override val defaultProtocol = protocolType()

    override fun getProtocol(type: ProtocolType): Protocol = when (protocolName) {
        CustomProtocols.ANTHROPIC -> AnthropicProtocol(baseUrl = config.baseUrl)
        CustomProtocols.GEMINI -> GeminiProtocol(baseUrl = config.baseUrl)
        CustomProtocols.OPENAI_RESPONSES -> OpenAIResponsesProtocol(baseUrl = config.baseUrl)
        CustomProtocols.GEMINI_INTERACTIONS -> GoogleInteractionsProtocol(baseUrl = config.baseUrl)
        else -> OpenAIChatProtocol(baseUrl = config.baseUrl)
    }

    override suspend fun listModels(): List<ModelInfo> = models
    override suspend fun getModelCapabilities(modelId: String): ModelCapabilities? = null
    override fun validate(): ValidationResult = when {
        config.baseUrl.isBlank() -> ValidationResult.failure("$name Base URL is not configured")
        config.apiKey.isBlank() -> ValidationResult.failure("$name API key is not configured")
        else -> ValidationResult.SUCCESS
    }
    override suspend fun refreshAuth(): AuthResult = AuthResult(true)

    private fun protocolType(): ProtocolType = when (protocolName) {
        CustomProtocols.ANTHROPIC -> ProtocolType.ANTHROPIC_MESSAGES
        CustomProtocols.GEMINI -> ProtocolType.GOOGLE_GEMINI
        CustomProtocols.OPENAI_RESPONSES -> ProtocolType.OPENAI_RESPONSES
        CustomProtocols.GEMINI, CustomProtocols.GEMINI_INTERACTIONS -> ProtocolType.GOOGLE_GEMINI
        else -> ProtocolType.OPENAI_CHAT_COMPLETIONS
    }
}

/**
 * Quick connectivity probe used by the "test connection" button. Performs a real
 * HTTP request against the configured endpoint and reports what actually happened;
 * it never reports success just because the form looks valid.
 */
/** Normalizes a pasted endpoint URL to its base URL for the given protocol. */
fun normalizeBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return when {
        trimmed.endsWith("/chat/completions") -> trimmed.removeSuffix("/chat/completions")
        trimmed.endsWith("/responses") -> trimmed.removeSuffix("/responses")
        trimmed.endsWith("/messages") && trimmed.contains("/v1/") -> trimmed.substringBeforeLast("/messages")
        trimmed.endsWith(":generateContent") -> trimmed.substringBeforeLast(":generateContent").substringBeforeLast("/")
        trimmed.endsWith("/v1/messages") -> trimmed.removeSuffix("/v1/messages")
        else -> trimmed
    }
}

/** Protocol identifiers accepted in the custom provider form. */
object CustomProtocols {
    const val OPENAI_CHAT = "openai-chat"
    const val OPENAI_RESPONSES = "openai-responses"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val GEMINI_INTERACTIONS = "gemini-interactions"

    fun normalize(value: String): String = when (value.trim().lowercase()) {
        OPENAI_RESPONSES, "responses", "openai-responses-api" -> OPENAI_RESPONSES
        ANTHROPIC, "anthropic-messages", "claude" -> ANTHROPIC
        GEMINI, "google-generate-content", "generate-content" -> GEMINI
        GEMINI_INTERACTIONS, "google-interactions", "interactions" -> GEMINI_INTERACTIONS
        else -> OPENAI_CHAT
    }

    fun displayName(value: String): String = when (normalize(value)) {
        OPENAI_RESPONSES -> "OpenAI Responses (/responses)"
        ANTHROPIC -> "Anthropic Messages (/v1/messages)"
        GEMINI -> "Google generateContent (/models/{model}:generateContent)"
        GEMINI_INTERACTIONS -> "Google Interactions (/interactions)"
        else -> "Chat Completions (/chat/completions)"
    }

    val all = listOf(OPENAI_CHAT, OPENAI_RESPONSES, ANTHROPIC, GEMINI, GEMINI_INTERACTIONS)
}

suspend fun fetchRemoteModelIds(baseUrl: String, apiKey: String, protocol: String = CustomProtocols.OPENAI_CHAT): List<String> {
    val root = normalizeBaseUrl(baseUrl)
    if (root.isBlank()) return emptyList()
    return try {
        val connection = java.net.URI("$root/models").toURL().openConnection() as java.net.HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        when (CustomProtocols.normalize(protocol)) {
            CustomProtocols.ANTHROPIC -> {
                connection.setRequestProperty("x-api-key", apiKey)
                connection.setRequestProperty("anthropic-version", "2023-06-01")
            }
            CustomProtocols.GEMINI, CustomProtocols.GEMINI_INTERACTIONS -> connection.setRequestProperty("x-goog-api-key", apiKey)
            else -> connection.setRequestProperty("Authorization", "Bearer $apiKey")
        }
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        if (code !in 200..299) return emptyList()
        val obj = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.parseToJsonElement(text).jsonObject
        // OpenAI/Anthropic: {"data":[{"id":...}]}; Gemini: {"models":[{"name":"models/gemini-..."}]}
        (obj["data"]?.jsonArray ?: obj["models"]?.jsonArray)?.mapNotNull {
            val entry = it as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            (entry["id"]?.jsonPrimitive ?: entry["name"]?.jsonPrimitive)?.contentOrNull?.removePrefix("models/")
        }.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }
}

suspend fun testCustomProvider(config: CustomProviderConfig): Pair<Boolean, String> {
    val root = normalizeBaseUrl(config.baseUrl)
    if (root.isBlank()) return false to "Base URL 不能为空"
    val protocolLabel = CustomProtocols.displayName(config.protocol)
    return try {
        val connection = java.net.URI("$root/models").toURL().openConnection() as java.net.HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        when (CustomProtocols.normalize(config.protocol)) {
            CustomProtocols.ANTHROPIC -> {
                connection.setRequestProperty("x-api-key", config.apiKey)
                connection.setRequestProperty("anthropic-version", "2023-06-01")
            }
            CustomProtocols.GEMINI, CustomProtocols.GEMINI_INTERACTIONS -> connection.setRequestProperty("x-goog-api-key", config.apiKey)
            else -> if (config.apiKey.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        }
        val code = connection.responseCode
        val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        when {
            code in 200..299 -> true to "连接成功（$protocolLabel，HTTP $code）"
            code == 401 || code == 403 -> false to "凭据被拒绝（HTTP $code）"
            code == 404 -> false to "端点不存在（HTTP 404），请检查 Base URL 或协议选择"
            else -> false to "连接失败（HTTP $code）: ${body.take(160)}"
        }
    } catch (e: Exception) {
        false to "连接失败: ${e.message ?: e.javaClass.simpleName}"
    }
}
