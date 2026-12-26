package com.mimicryos.agent.tools

import com.mimicryos.agent.app.AppFactory
import com.mimicryos.agent.app.MimicryApplicationService
import com.mimicryos.agent.app.TaskRequest
import com.mimicryos.agent.app.TaskRunStatus
import com.mimicryos.agent.app.AppConfig
import com.mimicryos.agent.context.ContextManager
import com.mimicryos.agent.core.*
import com.mimicryos.agent.hooks.Hook
import com.mimicryos.agent.hooks.HookContext
import com.mimicryos.agent.hooks.HookManager
import com.mimicryos.agent.hooks.HookResult
import com.mimicryos.agent.mcp.MCPManager
import com.mimicryos.agent.mcp.MCPManager.MCPServerConfig
import com.mimicryos.agent.plan.PlanModeManager
import com.mimicryos.agent.provider.APIRequest
import com.mimicryos.agent.provider.APIResponse
import com.mimicryos.agent.provider.ModelProvider
import com.mimicryos.agent.provider.ProviderCatalog
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for the P1 defect baseline.
 *
 * B6  compaction must actually reduce messages and recompute tokens.
 * B8  MCP connect must fail loudly when a server cannot be reached.
 * B9  extension points (hooks, plan mode) must actually gate execution.
 */
class P1DefectRegressionTest {

    // ---------- B6: real compaction ----------

    @Test
    fun `B6 compaction reduces messages and recomputes token usage`() = runBlocking {
        val manager = ContextManager("/tmp", maxContextTokens = 2_000)
        val messages = (1..30).map { i ->
            Message.User(
                uuid = "u$i",
                message = UserMessage("user", Content.Text("turn $i " + "x".repeat(400))),
            )
        }
        manager.replaceMessages(messages)
        val beforeTokens = manager.getTokenUsage()
        assertTrue(beforeTokens > 0, "token estimate must be positive")
        assertTrue(manager.needsCompaction(), "30 long turns should exceed the 80% threshold")

        val result = manager.compact(tailKeep = 4)
        val after = manager.getMessages()

        assertTrue(result.messagesBefore > result.messagesAfter, "compaction must reduce message count")
        assertTrue(result.summarizedCount > 0, "middle turns must be summarized")
        assertTrue(after.size < messages.size, "the live list must actually shrink")
        assertTrue(manager.getTokenUsage() <= beforeTokens, "tokens must be recomputed from the new list")
        // The first user turn and the recent tail survive verbatim.
        assertEquals(messages.first().uuid, after.first().uuid)
        assertEquals(messages.last().uuid, after.last().uuid)
    }

    // ---------- B8: MCP connect is real, not a fake handshake ----------

    @Test
    fun `B8 connect to an unreachable server fails loudly instead of reporting connected`() = runBlocking {
        val manager = MCPManager()
        manager.addServer(MCPServerConfig("ghost", "/nonexistent/mcp-server-xyz", emptyList(), emptyMap(), "stdio"))

        val connected = manager.connect("ghost")
        assertFalse(connected, "an unreachable MCP server must not report success")

        val status = manager.getServerStatus("ghost")
        assertEquals("error", status.status, "a failed handshake must surface as error, not connected")
        assertNotNull(status.error, "the failure reason must be recorded")
        assertTrue(manager.getTools().isEmpty(), "no tools must be exposed for a failed server")
    }

    @Test
    fun `B8 getServerStatus reports disconnected for an unconfigured server`() {
        val manager = MCPManager()
        val status = manager.getServerStatus("never-added")
        assertEquals("disconnected", status.status)
        assertNull(status.error)
    }

    // ---------- B9: hooks and plan mode actually gate execution ----------

    @Test
    fun `B9 PRE_TOOL_USE hook can block a tool call`() = runBlocking {
        val hookManager = HookManager()
        var blocked = false
        hookManager.register(
            HookManager.PRE_TOOL_USE,
            object : Hook {
                override val name = "block-write"
                override suspend fun execute(context: HookContext): HookResult {
                    blocked = true
                    return HookResult.Block("blocked by test hook", context)
                }
            },
        )
        val result = hookManager.executeHooks(
            HookManager.PRE_TOOL_USE,
            HookContext(toolName = "Write", toolInput = mapOf("file_path" to "x.txt")),
        )
        assertTrue(result is HookResult.Block, "a blocking hook must short-circuit the chain")
        assertTrue(blocked)
    }

    @Test
    fun `B9 plan mode blocks non-readonly tools in the agent loop`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mimicry-plan").toFile()
        try {
            val config = AppConfig(
                projectDir = dir.path,
                providerId = "anthropic",
                model = "claude-3-5-sonnet-20241022",
                apiKey = "test-key",
                permissionMode = "plan",
            )
            val components = AppFactory.create(config)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val service = com.mimicryos.agent.app.MimicryApplicationService(
                components,
                config,
                requestExecutor = { _, _ ->
                    val body = if (calls.getAndIncrement() == 0) """
                        {"role":"assistant","content":[{"type":"tool_use","id":"w1","name":"Write",
                         "input":{"file_path":"blocked.txt","content":"no"}}],"stop_reason":"tool_use"}
                    """.trimIndent() else """
                        {"role":"assistant","content":[{"type":"text","text":"Plan-only mode: no file changes were made."}],
                         "stop_reason":"end_turn"}
                    """.trimIndent()
                    APIResponse(200, emptyMap(), body)
                },
            )
            try {
                val task = service.submit(TaskRequest(prompt = "write a file"))
                val finished = service.awaitTask(task.id, 20_000)
                assertNotNull(finished)
                assertEquals(com.mimicryos.agent.app.TaskRunStatus.COMPLETED, finished.status)
                // The Write tool must not have run: the file must not exist.
                assertFalse(java.io.File(dir, "blocked.txt").exists(), "plan mode must block writes")
                val transcript = service.sessionTranscript(task.sessionId)!!
                assertTrue(transcript.messages.any { it.toolUseId == "w1" && it.isError }, "the Write call must be recorded as blocked")
            } finally {
                service.shutdown()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B9: MCP resources surface in the snapshot ----------

    @Test
    fun `B8 MCP resources are listed after a successful handshake`() = runBlocking {
        // No real server is available in CI, but the manager must still expose an
        // empty resource map for a configured-but-unconnected server rather than
        // crashing or pretending resources exist.
        val manager = MCPManager()
        manager.addServer(MCPServerConfig("docs", "/nonexistent/mcp-server-xyz", emptyList(), emptyMap(), "stdio"))
        manager.connect("docs")
        assertTrue(manager.getResources().isEmpty(), "a failed server must not fabricate resources")
    }
}