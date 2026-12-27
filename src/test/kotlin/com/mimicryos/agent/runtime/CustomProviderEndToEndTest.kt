package com.mimicryos.agent.runtime

import com.mimicryos.agent.app.AppConfig
import com.mimicryos.agent.app.AppFactory
import com.mimicryos.agent.app.CustomProviderRequest
import com.mimicryos.agent.app.MimicryApplicationService
import com.mimicryos.agent.app.TaskRequest
import com.mimicryos.agent.app.TaskRunStatus
import com.mimicryos.agent.provider.APIResponse
import com.mimicryos.agent.provider.CustomProviderStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CustomProviderEndToEndTest {

    @Test
    fun `custom provider CRUD and task submission work over real HTTP runtime`() = runBlocking {
        val tempHome = Files.createTempDirectory("mimicry-home").toFile()
        val projectDir = Files.createTempDirectory("mimicry-proj").toFile()
        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", tempHome.path)

        val config = AppConfig(projectDir = projectDir.path, providerId = "anthropic", apiKey = "k", interactivePermissions = false)
        val service = MimicryApplicationService(
            AppFactory.create(config),
            config,
            requestExecutor = { req, provider ->
                // Echo which model the engine actually used, in OpenAI Chat Completions
                // format, because the custom provider runs through OpenAIChatProtocol.
                val modelName = kotlinx.serialization.json.Json.parseToJsonElement(req.body).jsonObject["model"]?.let { it.jsonPrimitive.content } ?: ""
                APIResponse(200, emptyMap(), """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"USED_PROVIDER=$modelName"}}]}""")
            },
        )
        val server = RuntimeServer(application = service, publishRuntimeInfo = false, checkExisting = false)
        val info = server.start()
        try {
            val client = RuntimeClient(info)

            val saved = client.saveCustomProvider(
                CustomProviderRequest(
                    name = "星火测试",
                    baseUrl = "https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions",
                    apiKey = "dummy-key",
                    models = listOf("spark-x2.6"),
                )
            )
            assertTrue(saved.ok, "save failed: ${saved.error}")

            val list = client.listCustomProviders()
            assertEquals(1, list.size)
            assertEquals("星火测试", list[0].name)
            assertTrue(list[0].hasCredential, "credential flag must be true")
            assertTrue(list[0].baseUrl.endsWith("/v2"), "baseUrl must be normalized to root, got ${list[0].baseUrl}")

            assertTrue(client.setProvider(list[0].id))
            val cfg = client.runtimeConfig()
            assertEquals(list[0].id, cfg.providerId)
            assertEquals("spark-x2.6", cfg.model, "model must auto-select first model of the custom provider")

            val task = client.submit(TaskRequest(prompt = "hi"))
            val finished = client.awaitTask(task.id, 20_000)
            assertNotNull(finished)
            assertEquals(TaskRunStatus.COMPLETED, finished.status)
            assertEquals("USED_PROVIDER=spark-x2.6", finished.result)

            val removed = client.removeCustomProvider(list[0].id)
            assertTrue(removed.ok)
            assertTrue(client.listCustomProviders().isEmpty())
        } finally {
            server.stop()
            service.shutdown()
            System.setProperty("user.home", oldHome)
            tempHome.deleteRecursively()
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun `live Spark model answers through custom provider configuration`() = runBlocking {
        val key = System.getenv("SPARK_TEST_KEY")
        if (key.isNullOrBlank()) {
            println("SPARK_TEST_KEY not set; skipping live API test")
            return@runBlocking
        }
        val tempHome = Files.createTempDirectory("mimicry-live-home").toFile()
        val projectDir = Files.createTempDirectory("mimicry-live-proj").toFile()
        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", tempHome.path)

        val config = AppConfig(projectDir = projectDir.path, providerId = "anthropic", apiKey = "k", interactivePermissions = false)
        val service = MimicryApplicationService(AppFactory.create(config), config)
        val server = RuntimeServer(application = service, publishRuntimeInfo = false, checkExisting = false)
        val info = server.start()
        try {
            val client = RuntimeClient(info)

            // 1) Test connection with a pasted full URL
            val testResult = client.testCustomProvider(
                CustomProviderRequest(name = "星火", baseUrl = "https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions", apiKey = key)
            )
            assertTrue(testResult.ok, "connection test failed: ${testResult.message}")
            assertTrue(testResult.message.contains("spark-x2.6"), "should discover spark-x2.6: ${testResult.message}")

            // 2) Save without specifying models (auto-discovery) and with Chinese name
            val saved = client.saveCustomProvider(
                CustomProviderRequest(
                    name = "星火实时测试",
                    baseUrl = "https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions",
                    apiKey = key,
                    models = emptyList(),
                )
            )
            assertTrue(saved.ok, "save failed: ${saved.error}")
            val stored = client.listCustomProviders().first { it.name == "星火实时测试" }
            assertTrue(stored.models.contains("spark-x2.6"), "models should be auto-discovered, got ${stored.models}")

            // 3) Switch to it and ask a real question
            assertTrue(client.setProvider(stored.id))
            assertEquals("spark-x2.6", client.runtimeConfig().model)

            val task = client.submit(TaskRequest(prompt = "请只回复两个字：成功", sessionId = null))
            val finished = client.awaitTask(task.id, 60_000)
            assertNotNull(finished)
            println("LIVE SPARK RESULT: status=${finished.status} result=${finished.result} error=${finished.error}")
            assertEquals(TaskRunStatus.COMPLETED, finished.status, "task failed: ${finished.error}")
            assertTrue(!finished.result.isNullOrBlank(), "model response must be non-empty")

            val transcript = client.sessionTranscript(finished.sessionId)
            assertNotNull(transcript)
            assertTrue(transcript.messages.any { it.role == "assistant" && it.text.isNotBlank() })
        } finally {
            server.stop()
            service.shutdown()
            System.setProperty("user.home", oldHome)
            tempHome.deleteRecursively()
            projectDir.deleteRecursively()
        }
    }
}
