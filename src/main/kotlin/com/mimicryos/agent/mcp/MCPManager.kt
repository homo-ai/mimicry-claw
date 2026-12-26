package com.mimicryos.agent.mcp

import com.mimicryos.agent.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages MCP server processes and exposes their real tools and resources.
 *
 * Connection means a completed MCP `initialize` handshake over stdio JSON-RPC 2.0
 * plus a successful `tools/list` response — never process spawn alone. When a
 * server cannot start, fails the handshake, or exits, `connect` returns false and
 * `getServerStatus` reports `status = "error"` with the failure reason.
 */
class MCPManager {
    private val servers = ConcurrentHashMap<String, MCPServerConfig>()
    private val clients = ConcurrentHashMap<String, MCPClient>()
    private val lastErrors = ConcurrentHashMap<String, String>()
    private val tools = CopyOnWriteToolList()
    private val resources = ConcurrentHashMap<String, List<ServerResource>>()

    fun addServer(config: MCPServerConfig) {
        require(config.transport == "stdio") {
            "Unsupported MCP transport '${config.transport}'; only stdio is implemented"
        }
        servers[config.name] = config
    }

    /** Load standard `{"mcpServers": {"name": {"command": ..., "args": [...], "env": {...}}}}` config. */
    fun loadServersFromFile(file: File): Int {
        if (!file.isFile) return 0
        val root = runCatching { mcpJson.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return 0
        val entries = (root["mcpServers"] ?: root["servers"]) as? JsonObject ?: return 0
        var count = 0
        entries.forEach { (name, value) ->
            val obj = value as? JsonObject ?: return@forEach
            val command = (obj["command"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val args = (obj["args"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            val env = (obj["env"] as? JsonObject)?.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
            }?.toMap() ?: emptyMap()
            val transport = (obj["transport"] as? JsonPrimitive)?.contentOrNull ?: "stdio"
            if (transport == "stdio") {
                addServer(MCPServerConfig(name, command, args, env, transport))
                count++
            }
        }
        return count
    }

    /** Connect all configured servers; returns names that completed the handshake. */
    suspend fun connectAll(): List<String> {
        val connected = mutableListOf<String>()
        for (name in servers.keys.sorted()) {
            if (connect(name)) connected += name
        }
        return connected
    }

    suspend fun connect(serverName: String): Boolean = withContext(Dispatchers.IO) {
        val config = servers[serverName] ?: run {
            lastErrors[serverName] = "MCP server '$serverName' is not configured"
            return@withContext false
        }
        if (clients.containsKey(serverName)) return@withContext true

        val client = MCPClient(config)
        try {
            client.connect()
            val serverTools = client.listTools()
            val serverResources = try {
                client.listResources().map { res ->
                    if (res.text != null) res
                    else res.copy(text = runCatching { client.readResource(res.uri) }.getOrNull())
                }
            } catch (e: Exception) { emptyList() }
            clients[serverName] = client
            lastErrors.remove(serverName)
            tools.replaceForServer(serverName, serverTools.map { MCPTool(serverName, client, it) })
            resources[serverName] = serverResources
            true
        } catch (e: Exception) {
            client.disconnect()
            lastErrors[serverName] = e.message ?: e.toString()
            false
        }
    }

    suspend fun disconnect(serverName: String) {
        clients.remove(serverName)?.disconnect()
        tools.removeForServer(serverName)
        resources.remove(serverName)
    }

    fun getTools(): List<Tool<*, *>> = tools.snapshot()

    fun getClients(): List<MCPServerConnection> = clients.values.map { it.connection }

    fun getResources(): Map<String, List<ServerResource>> = resources.toMap()

    suspend fun readResource(serverName: String, uri: String): String? {
        val client = clients[serverName] ?: return null
        return client.readResource(uri)
    }

    fun getServerStatus(serverName: String): MCPServerStatus {
        val client = clients[serverName]
        if (client != null) return MCPServerStatus(serverName, "connected")
        val err = lastErrors[serverName]
        return if (err != null) MCPServerStatus(serverName, "error", err) else MCPServerStatus(serverName, "disconnected")
    }

    fun getConfiguredServers(): List<String> = servers.keys.sorted()

    fun shutdown() {
        clients.values.forEach { it.disconnect() }
        clients.clear()
        tools.clear()
        resources.clear()
    }

    data class MCPServerConfig(
        val name: String,
        val command: String,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        val transport: String = "stdio",
    )

    data class MCPServerStatus(val name: String, val status: String, val error: String? = null)

    data class RemoteToolSpec(val name: String, val description: String, val schema: JsonObject, val readOnly: Boolean = false)

    private class MCPClient(private val config: MCPServerConfig) {
        private var process: Process? = null
        private var writer: BufferedWriter? = null
        @Volatile private var connected = false
        private val nextId = AtomicLong(1)
        private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()

        val connection: MCPServerConnection
            get() = MCPServerConnection(config.name, config.command, config.args, config.env, config.transport)

        fun connect() {
            val pb = ProcessBuilder(listOf(config.command) + config.args)
            pb.environment().putAll(config.env)
            pb.redirectErrorStream(false)
            val proc = try {
                pb.start()
            } catch (e: Exception) {
                throw IllegalStateException("Failed to start MCP server '${config.name}': ${e.message}", e)
            }
            process = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))

            // Drain stderr so a chatty server never blocks on a full stderr pipe.
            Thread({
                runCatching {
                    proc.errorStream.bufferedReader().use { reader -> while (reader.readLine() != null) { /* drain */ } }
                }
            }, "mcp-stderr-${config.name}").apply { isDaemon = true; start() }

            Thread({ readLoop(proc) }, "mcp-stdout-${config.name}").apply { isDaemon = true; start() }

            try {
                val initResult = request(
                    "initialize",
                    buildJsonObject {
                        put("protocolVersion", JsonPrimitive("2024-11-05"))
                        put("capabilities", buildJsonObject {})
                        put("clientInfo", buildJsonObject {
                            put("name", JsonPrimitive("mimicry-claw"))
                            put("version", JsonPrimitive("1.0.0"))
                        })
                    },
                    timeoutMs = 10_000,
                )
                initResult["serverInfo"] // handshake verified by presence of a result object
                notify("notifications/initialized", buildJsonObject {})
                connected = true
            } catch (e: Exception) {
                disconnect()
                throw IllegalStateException("MCP handshake failed for '${config.name}': ${e.message}", e)
            }
        }

        private fun readLoop(proc: Process) {
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = runCatching { mcpJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: continue
                        val future = pending.remove(id) ?: continue
                        if (obj.containsKey("error")) {
                            future.completeExceptionally(RuntimeException("MCP error response: ${obj["error"]}"))
                        } else {
                            future.complete(obj)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                val error = IllegalStateException("MCP server '${config.name}' closed its stdout")
                pending.values.forEach { it.completeExceptionally(error) }
                pending.clear()
            }
        }

        private fun writeMessage(obj: JsonObject) {
            val w = writer ?: throw IllegalStateException("MCP server '${config.name}' is not connected")
            synchronized(w) {
                w.write(mcpJson.encodeToString(JsonObject.serializer(), obj))
                w.newLine()
                w.flush()
            }
        }

        private fun request(method: String, params: JsonObject, timeoutMs: Long = 10_000): JsonObject {
            val proc = process ?: throw IllegalStateException("MCP server '${config.name}' is not running")
            if (!proc.isAlive) throw IllegalStateException("MCP server '${config.name}' exited unexpectedly")
            val id = nextId.getAndIncrement()
            val future = CompletableFuture<JsonObject>()
            pending[id] = future
            try {
                writeMessage(buildJsonObject {
                    put("jsonrpc", JsonPrimitive("2.0"))
                    put("id", JsonPrimitive(id))
                    put("method", JsonPrimitive(method))
                    put("params", params)
                })
                val response = future.get(timeoutMs, TimeUnit.MILLISECONDS)
                return response["result"]?.let { it as? JsonObject } ?: buildJsonObject {}
            } catch (e: Exception) {
                pending.remove(id)
                throw RuntimeException("MCP '$method' failed on '${config.name}': ${e.message}", e)
            }
        }

        private fun notify(method: String, params: JsonObject) {
            writeMessage(buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("method", JsonPrimitive(method))
                put("params", params)
            })
        }

        fun listTools(): List<RemoteToolSpec> {
            val result = request("tools/list", buildJsonObject {}, timeoutMs = 15_000)
            val list = result["tools"] as? JsonArray ?: return emptyList()
            return list.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val desc = (obj["description"] as? JsonPrimitive)?.contentOrNull ?: ""
                val schema = (obj["inputSchema"] as? JsonObject) ?: buildJsonObject { put("type", JsonPrimitive("object")) }
                val readOnly = ((obj["annotations"] as? JsonObject)?.get("readOnlyHint") as? JsonPrimitive)?.booleanOrNull ?: false
                RemoteToolSpec(name, desc, schema, readOnly)
            }
        }

        fun callTool(remoteToolName: String, arguments: JsonObject): Pair<String, Boolean> {
            if (!connected) throw IllegalStateException("MCP server '${config.name}' is disconnected")
            val result = request(
                "tools/call",
                buildJsonObject {
                    put("name", JsonPrimitive(remoteToolName))
                    put("arguments", arguments)
                },
                timeoutMs = 60_000,
            )
            val isError = (result["isError"] as? JsonPrimitive)?.booleanOrNull ?: false
            val content = result["content"] as? JsonArray
            val text = content?.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                (obj["text"] as? JsonPrimitive)?.contentOrNull ?: obj.toString()
            }?.joinToString("\n") ?: result.toString()
            return text to isError
        }

        fun listResources(): List<ServerResource> {
            val result = request("resources/list", buildJsonObject {}, timeoutMs = 5_000)
            val list = result["resources"] as? JsonArray ?: return emptyList()
            return list.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val uri = (obj["uri"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: uri
                val mime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull
                ServerResource(uri, name, mime)
            }
        }

        fun readResource(uri: String): String {
            val result = request("resources/read", buildJsonObject { put("uri", JsonPrimitive(uri)) }, timeoutMs = 15_000)
            val contents = result["contents"] as? JsonArray ?: return ""
            return contents.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                (obj["text"] as? JsonPrimitive)?.contentOrNull ?: (obj["blob"] as? JsonPrimitive)?.contentOrNull
            }.joinToString("\n")
        }

        fun disconnect() {
            connected = false
            runCatching { writer?.close() }
            process?.let { proc ->
                runCatching { proc.destroy() }
                if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly()
            }
            process = null
            pending.clear()
        }
    }

    private class CopyOnWriteToolList {
        private val lock = Any()
        private val items = mutableListOf<Tool<*, *>>()
        private val toolServer = mutableMapOf<String, String>()

        fun replaceForServer(server: String, newTools: List<Tool<*, *>>) = synchronized(lock) {
            removeForServer(server)
            newTools.forEach { tool ->
                items.removeAll { it.name == tool.name }
                items.add(tool)
                toolServer[tool.name] = server
            }
        }
        fun removeForServer(server: String) = synchronized(lock) {
            items.removeAll { toolServer[it.name] == server }
            toolServer.entries.removeAll { it.value == server }
        }
        fun snapshot(): List<Tool<*, *>> = synchronized(lock) { items.toList() }
        fun clear() = synchronized(lock) { items.clear(); toolServer.clear() }
    }

    private class MCPTool(
        private val serverName: String,
        private val client: MCPClient,
        private val spec: RemoteToolSpec,
    ) : Tool<MCPToolInput, MCPToolOutput> {
        override val name: String = "mcp__${sanitize(serverName)}__${sanitize(spec.name)}"
        override val isMcp: Boolean = true
        override val isImplemented: Boolean = true
        override fun isReadOnly(input: MCPToolInput): Boolean = spec.readOnly
        override fun isDestructive(input: MCPToolInput): Boolean = !spec.readOnly
        override val inputSchema = object : ToolInputSchema {}
        override val inputJSONSchema: ToolInputJSONSchema = run {
            val props = (spec.schema["properties"] as? JsonObject)?.mapValues { (_, v) -> jsonElementToAny(v) } ?: emptyMap()
            val required = (spec.schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            ToolInputJSONSchema(type = (spec.schema["type"] as? JsonPrimitive)?.contentOrNull ?: "object", properties = props, required = required)
        }

        override fun parseInput(input: Map<String, String>): MCPToolInput {
            val args = linkedMapOf<String, JsonElement>()
            input.forEach { (key, raw) ->
                val declaredType = ((inputJSONSchema.properties?.get(key) as? Map<*, *>)?.get("type") as? String)
                val element = if (declaredType in setOf("object", "array", "integer", "number", "boolean")) {
                    runCatching { mcpJson.parseToJsonElement(raw) }.getOrElse { JsonPrimitive(raw) }
                } else {
                    JsonPrimitive(raw)
                }
                args[key] = element
            }
            return MCPToolInput(args)
        }

        override suspend fun call(
            args: MCPToolInput,
            context: ToolUseContext,
            canUseTool: CanUseToolFn,
            parentMessage: Message.Assistant,
            onProgress: ToolCallProgress<ToolProgressData>?,
        ): ToolResult<MCPToolOutput> = try {
            val (text, isError) = client.callTool(spec.name, buildJsonObject { args.values.forEach { (k, v) -> put(k, v) } })
            ToolResult(MCPToolOutput(text, error = if (isError) text else null))
        } catch (e: Exception) {
            ToolResult(MCPToolOutput("", error = e.message ?: e.toString()))
        }

        override suspend fun description(input: MCPToolInput, options: DescriptionOptions): String =
            spec.description.ifBlank { "MCP tool ${spec.name} on $serverName" }

        override fun mapToolResultToToolResultBlockParam(content: MCPToolOutput, toolUseID: String): ToolResultBlockParam =
            ToolResultBlockParam(
                listOf(ResultContent.Text(content.error ?: content.text.ifBlank { "(empty result)" })),
                isError = content.error != null,
            )

        override fun prompt(options: PromptOptions): String = spec.description
        override fun userFacingName(input: MCPToolInput): String = "$serverName · ${spec.name}"
        override fun getToolUseSummary(input: MCPToolInput): String = "mcp $serverName:${spec.name}"

        private fun sanitize(raw: String): String = raw.replace(Regex("[^A-Za-z0-9_-]"), "_")

        private fun jsonElementToAny(el: JsonElement): Any = when (el) {
            is JsonNull -> ""
            is JsonObject -> el.entries.associate { (k, v) -> k to jsonElementToAny(v) }
            is JsonArray -> el.map { jsonElementToAny(it) }
            is JsonPrimitive -> when {
                el.isString -> el.content
                el.booleanOrNull != null -> el.booleanOrNull!!
                else -> el.doubleOrNull ?: el.content
            }
        }
    }

    data class MCPToolInput(val values: Map<String, JsonElement>)
    data class MCPToolOutput(val text: String, val error: String? = null)

    companion object {
        val mcpJson = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
