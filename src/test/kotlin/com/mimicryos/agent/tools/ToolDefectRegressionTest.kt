package com.mimicryos.agent.tools

import com.mimicryos.agent.core.AgentDefinitionsResult
import com.mimicryos.agent.core.AbortController
import com.mimicryos.agent.core.AppState
import com.mimicryos.agent.core.AssistantMessage
import com.mimicryos.agent.core.FileStateCache
import com.mimicryos.agent.core.Message
import com.mimicryos.agent.core.ThinkingConfig
import com.mimicryos.agent.core.Tool
import com.mimicryos.agent.core.ToolOptions
import com.mimicryos.agent.core.ToolUseContext
import com.mimicryos.agent.permission.PermissionResult
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression tests for the tool-layer defects recorded as B1-B5 and B10.
 *
 * Each test asserts behaviour the agent depends on and that was previously broken:
 * shell semantics in Bash, glob matching, edit uniqueness, and truthful write/grep/stub
 * results.
 */
class ToolDefectRegressionTest {
    private val allow = object : com.mimicryos.agent.core.CanUseToolFn {
        override suspend fun invoke(
            tool: Tool<*, *>,
            input: Any,
            context: ToolUseContext,
            assistantMessage: Message.Assistant,
            toolUseID: String,
            forceDecision: String?,
        ): PermissionResult = PermissionResult.allow(input)
    }
    private val parent = Message.Assistant(uuid = "parent", message = AssistantMessage("assistant", emptyList()))

    private fun context(dir: java.io.File) = ToolUseContext(
        options = ToolOptions(
            mainLoopModel = "test-model",
            tools = ToolRegistry.createDefault().getAll(),
            thinkingConfig = ThinkingConfig(),
            agentDefinitions = AgentDefinitionsResult(emptyList(), emptyList()),
            cwd = dir.path,
        ),
        abortController = AbortController(),
        readFileState = FileStateCache(),
        getAppState = { AppState() },
        setAppState = {},
    )

    private fun tempDir(name: String) = Files.createTempDirectory(name).toFile()

    // ---------- B1: Bash must run through a shell ----------

    @Test
    fun `B1 bash runs pipelines and redirection through a shell`() = runBlocking {
        val dir = tempDir("mimicry-b1")
        try {
            val context = context(dir)

            val pipeline = BashTool.call(
                BashInput("echo 'alpha beta' | grep -c beta"),
                context, allow, parent,
            ).data
            assertEquals(0, pipeline.exitCode, "pipeline should succeed; stderr=${pipeline.stderr}")
            assertEquals("1", pipeline.stdout.trim())

            val chained = BashTool.call(
                BashInput("cd '${dir.path}' && echo chained"),
                context, allow, parent,
            ).data
            assertEquals(0, chained.exitCode, "&& chain should succeed; stderr=${chained.stderr}")
            assertEquals("chained", chained.stdout.trim())

            val redirected = BashTool.call(
                BashInput("echo redirected > ${dir.path}/out.txt"),
                context, allow, parent,
            ).data
            assertEquals(0, redirected.exitCode, "redirection should succeed; stderr=${redirected.stderr}")
            assertTrue(java.io.File(dir, "out.txt").readText().contains("redirected"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B2: Glob must match recursive patterns ----------

    @Test
    fun `B2 glob matches recursive and single-segment patterns`() {
        assertTrue(
            globToRegex("**/*.kt").matches("src/main/kotlin/com/mimicryos/agent/tools/ToolRegistry.kt"),
            "**/*.kt should match a deeply nested path",
        )
        assertTrue(globToRegex("**/*.kt").matches("ToolRegistry.kt"), "**/*.kt should match a root-level file")
        assertTrue(globToRegex("**/*.kt").matches("src/main/KotlinFile.kt"), "**/*.kt should match one directory deep")
        assertTrue(globToRegex("*.txt").matches("a.txt"), "*.txt should match a root file")
        assertFalse(globToRegex("*.txt").matches("a/b/c.txt"), "*.txt must not cross a directory separator")
        assertFalse(globToRegex("*.txt").matches("a/b/c.kt"), "*.txt must not match a .kt file")
        assertTrue(globToRegex("src/**/*.kt").matches("src/main/x.kt"), "src/**/*.kt should match nested")
        assertTrue(globToRegex("src/**/*.kt").matches("src/other/x.kt"), "src/**/*.kt should match any depth under src")
        assertFalse(globToRegex("src/**/*.kt").matches("other/src/x.kt"), "src/**/*.kt must not match a different root")
        assertTrue(globToRegex("src/**/*.kt").matches("src/x.kt"), "src/**/*.kt should match directly under src")
        assertTrue(globToRegex("?.txt").matches("a.txt"), "?.txt should match a single-char prefix")
        assertFalse(globToRegex("?.txt").matches("ab.txt"), "?.txt must not match a two-char prefix")
    }

    @Test
    fun `B2 glob tool returns matching files from a real directory`() = runBlocking {
        val dir = tempDir("mimicry-b2")
        try {
            java.io.File(dir, "src/main").mkdirs()
            java.io.File(dir, "src/main/A.kt").writeText("class A")
            java.io.File(dir, "src/main/B.kt").writeText("class B")
            java.io.File(dir, "README.md").writeText("readme")

            val context = context(dir)
            val result = GlobTool.call(GlobInput("**/*.kt"), context, allow, parent).data
            // Compare by path relative to the working directory, tolerating the
            // platform's temp-dir normalization so the assertion stays about matching.
            val relative = result.files.map { path ->
                val p = java.nio.file.Paths.get(path).normalize()
                java.nio.file.Paths.get(dir.path).normalize().relativize(p).toString.replace('\\', '/')
            }.sorted()
            assertEquals(listOf("src/main/A.kt", "src/main/B.kt"), relative)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B3: Edit must refuse ambiguous matches ----------

    @Test
    fun `B3 edit rejects an ambiguous old_string instead of silently editing the first`() = runBlocking {
        val dir = tempDir("mimicry-b3")
        try {
            val file = java.io.File(dir, "dup.txt")
            file.writeText("alpha\nalpha\nalpha\n")

            val context = context(dir)
            val result = FileEditTool.call(
                FileEditInput("dup.txt", "alpha", "beta", replace_all = false),
                context, allow, parent,
            ).data
            assertFalse(result.success, "ambiguous edit must fail")
            assertEquals(
                3,
                file.readText().split("alpha").size - 1,
                "file must be unchanged after a rejected ambiguous edit",
            )
            assertTrue(
                result.diffs.any { it.contains("appears 3 times") },
                "error should report the occurrence count; got ${result.diffs}",
            )

            val all = FileEditTool.call(
                FileEditInput("dup.txt", "alpha", "beta", replace_all = true),
                context, allow, parent,
            ).data
            assertTrue(all.success, "replace_all should succeed")
            assertEquals("beta\nbeta\nbeta\n", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `B3 edit succeeds on a unique match and reports the line change`() = runBlocking {
        val dir = tempDir("mimicry-b3b")
        try {
            val file = java.io.File(dir, "uniq.txt")
            file.writeText("one\ntwo\nthree\n")

            val context = context(dir)
            val result = FileEditTool.call(
                FileEditInput("uniq.txt", "two", "2"),
                context, allow, parent,
            ).data
            assertTrue(result.success)
            assertEquals("one\n2\nthree\n", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B4: Write must surface the failure reason ----------

    @Test
    fun `B4 write reports why it failed instead of a bare false`() = runBlocking {
        val dir = tempDir("mimicry-b4")
        try {
            val context = context(dir)

            val ok = FileWriteTool.call(
                FileWriteInput("ok.txt", "hello"),
                context, allow, parent,
            ).data
            assertTrue(ok.success)
            assertEquals(null, ok.error)

            // A directory path cannot be written as a file.
            val subdir = java.io.File(dir, "subdir").apply { mkdirs() }
            val failed = FileWriteTool.call(
                FileWriteInput("subdir", "content"),
                context, allow, parent,
            ).data
            assertFalse(failed.success)
            assertNotNull(failed.error, "write failure must carry a reason")
            assertTrue(
                failed.error!!.isNotBlank(),
                "write failure reason must not be blank",
            )

            val mapped = FileWriteTool.mapToolResultToToolResultBlockParam(failed, "t1")
            assertTrue(mapped.isError)
            val mappedText = (mapped.content.first() as com.mimicryos.agent.core.ResultContent.Text).text
            assertTrue(
                mappedText.startsWith("Failed to write file:"),
                "mapped failure text should start with the failure prefix; got '$mappedText'",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B5: Grep must distinguish errors from no matches ----------

    @Test
    fun `B5 grep reports an invalid pattern instead of returning no matches`() = runBlocking {
        val dir = tempDir("mimicry-b5")
        try {
            java.io.File(dir, "a.txt").writeText("TODO fix\n")
            val context = context(dir)

            val invalid = GrepTool.call(GrepInput("[unclosed"), context, allow, parent).data
            assertNotNull(invalid.error, "invalid regex must produce an error")
            assertEquals(emptyList(), invalid.matches)
            assertTrue(
                GrepTool.mapToolResultToToolResultBlockParam(invalid, "t1").isError,
                "invalid pattern must map to an error result",
            )

            val valid = GrepTool.call(GrepInput("TODO"), context, allow, parent).data
            assertEquals(null, valid.error)
            assertEquals(1, valid.matches.size)

            val none = GrepTool.call(GrepInput("NOTPRESENT"), context, allow, parent).data
            assertEquals(null, none.error, "no matches is not an error")
            assertEquals(emptyList(), none.matches)
            assertFalse(
                GrepTool.mapToolResultToToolResultBlockParam(none, "t1").isError,
                "no matches must not be an error",
            )

            val missingPath = GrepTool.call(GrepInput("TODO", path = "does-not-exist"), context, allow, parent).data
            assertNotNull(missingPath.error, "missing search path must produce an error")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `B5 grep include filters by filename glob`() = runBlocking {
        val dir = tempDir("mimicry-b5b")
        try {
            java.io.File(dir, "keep.kt").writeText("needle here\n")
            java.io.File(dir, "skip.txt").writeText("needle here\n")
            val context = context(dir)

            val filtered = GrepTool.call(
                GrepInput("needle", include = "*.kt"),
                context, allow, parent,
            ).data
            assertEquals(null, filtered.error)
            assertEquals(1, filtered.matches.size)
            assertTrue(filtered.matches.single().contains("keep.kt"))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- B10: stubs must fail explicitly ----------

    @Test
    fun `B10 every stub tool fails explicitly instead of reporting success`() = runBlocking {
        val dir = tempDir("mimicry-b10")
        try {
            val context = context(dir)
            // Stubs have no declared schema, so their inputs are constructed directly.
            val cases: List<Pair<String, () -> Any>> = listOf(
                "Agent" to { AgentInput(description = "d", prompt = "p") },
                "TaskOutput" to { TaskOutputInput(task_id = "T-1") },
                "TaskStop" to { TaskStopInput(task_id = "T-1") },
                "Skill" to { SkillInput(skill_name = "s") },
                "EnterPlanMode" to { EnterPlanModeInput(prompt = "p") },
                "ExitPlanMode" to { ExitPlanModeInput(plan = "") },
                "WebSearch" to { WebSearchInput(query = "q") },
                "AskUserQuestion" to { AskUserQuestionInput(question = "q") },
                "LSP" to { LSPInput(command = "op", language = "kotlin") },
                "Config" to { ConfigInput(key = "k", value = "v") },
                "EnterWorktree" to { EnterWorktreeInput(path = "p") },
                "ExitWorktree" to { ExitWorktreeInput() },
            )
            assertEquals(12, cases.size)

            cases.forEach { (name, inputFactory) ->
                val tool = ToolRegistry.createDefault().getAll().first { it.name == name }
                assertFalse(tool.isImplemented, "$name must be a stub")
                @Suppress("UNCHECKED_CAST")
                val typed = tool as Tool<Any, Any>
                val input = inputFactory()
                val result = typed.call(input, context, allow, parent)
                val block = typed.mapToolResultToToolResultBlockParam(result.data, "t-$name")
                assertTrue(
                    block.isError,
                    "$name must map to an error result",
                )
                val text = (block.content.first() as com.mimicryos.agent.core.ResultContent.Text).text
                assertTrue(
                    text.contains("not implemented"),
                    "$name must say it is not implemented; got '$text'",
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `B10 stubs are still hidden from the model tool list`() {
        val registry = ToolRegistry.createDefault()
        val enabled = registry.getEnabled().map { it.name }.toSet()
        assertFalse(enabled.contains("Agent"))
        assertFalse(enabled.contains("WebSearch"))
        assertFalse(enabled.contains("Skill"))
        assertFalse(enabled.contains("EnterPlanMode"))
        assertFalse(enabled.contains("LSP"))
        assertFalse(enabled.contains("Config"))
        assertFalse(enabled.contains("EnterWorktree"))
        assertTrue(enabled.contains("Bash"))
    }

    // ---------- helpers ----------

    /**
     * globToRegex is private on the tool object. Reflection is used here rather than
     * widening the API, because the behaviour under test is the pattern semantics.
     */
    private fun globToRegex(pattern: String): Regex {
        val method = GlobTool::class.java.getDeclaredMethod("globToRegex", String::class.java)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(GlobTool, pattern) as Regex
    }
}
