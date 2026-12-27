package com.mimicryos.agent.provider

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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

/** Builds a registry entry for a custom OpenAI-compatible connection. */
fun customProviderToModelProvider(config: CustomProviderConfig): ModelProvider {
    val models = config.models.filter { it.isNotBlank() }.map {
        ModelInfo(
            id = it,
            name = it,
            providerId = config.id,
            supportsToolCalling = true,
        )
    }
    return OpenAICompatibleProvider(
        id = config.id,
        name = config.name,
        type = ProviderType.CUSTOM,
        baseUrl = config.baseUrl.trimEnd('/'),
        apiKey = config.apiKey.ifBlank { null },
        models = models,
    )
}

/**
 * Quick connectivity probe used by the "test connection" button. Performs a real
 * HTTP request against the configured endpoint and reports what actually happened;
 * it never reports success just because the form looks valid.
 */
/** Normalizes a pasted endpoint URL to its OpenAI-compatible base URL (without /chat/completions). */
fun normalizeBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    return if (trimmed.endsWith("/chat/completions")) trimmed.removeSuffix("/chat/completions") else trimmed
}

suspend fun fetchRemoteModelIds(baseUrl: String, apiKey: String): List<String> {
    val root = normalizeBaseUrl(baseUrl)
    if (root.isBlank()) return emptyList()
    return try {
        val connection = java.net.URI("$root/models").toURL().openConnection() as java.net.HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        if (apiKey.isNotBlank()) connection.setRequestProperty("Authorization", "Bearer $apiKey")
        val code = connection.responseCode
        val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        if (code !in 200..299) return emptyList()
        val obj = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.parseToJsonElement(text).jsonObject
        obj["data"]?.jsonArray?.mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.get("id")?.jsonPrimitive?.content } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }
}

suspend fun testCustomProvider(config: CustomProviderConfig): Pair<Boolean, String> {
    val root = normalizeBaseUrl(config.baseUrl)
    if (root.isBlank()) return false to "Base URL 不能为空"
    return try {
        val url = java.net.URI("$root/models")
        val connection = url.toURL().openConnection() as java.net.HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        if (config.apiKey.isNotBlank()) {
            connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        }
        val code = connection.responseCode
        val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        when {
            code in 200..299 -> true to "连接成功（HTTP $code）"
            code == 401 || code == 403 -> false to "凭据被拒绝（HTTP $code）"
            code == 404 -> false to "端点不存在（HTTP 404），请检查 Base URL"
            else -> false to "连接失败（HTTP $code）: ${body.take(160)}"
        }
    } catch (e: Exception) {
        false to "连接失败: ${e.message ?: e.javaClass.simpleName}"
    }
}
