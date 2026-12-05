package org.example.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.example.processing.JobQueue
import org.example.processing.LlmJob
import org.example.services.ModelRole
import org.example.services.ModelRouter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ModelRoutingTest {
    @Test
    fun aDedicatedImageProviderReceivesTheImageRequest() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val payload = LinkedBlockingQueue<String>()
        server.createContext("/v1/images/generations") { exchange ->
            payload.add(exchange.requestBody.bufferedReader().use { it.readText() })
            val response = """{"data":[{"b64_json":"aW1hZ2U="}]}""".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val image = ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "image-test")
            val router = ModelRouter(ModelSettings(), ModelSettings(), image)
            val data = runBlocking { router.imageService?.generateImage("Цветок") }
            assertContentEquals("image".toByteArray(), data)
            assertContains(assertNotNull(payload.poll()), "\"model\":\"image-test\"")
            assertNull(router.select(ModelRole.SMART))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun eachQueuedRequestKeepsItsOwnRole() {
        val requests = LinkedBlockingQueue<Pair<String, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            val payload = exchange.requestBody.bufferedReader().use { it.readText() }
            requests.add(payload to authorization)
            val reply = """{"choices":[{"message":{"content":"готово"}}]}""".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1"
            val fast = ModelSettings(Provider.OLLAMA, url, "fast")
            val smart = ModelSettings(Provider.COMPATIBLE, url, "expert", "test-token")
            val metrics = Metrics(Files.createTempDirectory("typography-queue-test").resolve("metrics.json"))
            val answers = LinkedBlockingQueue<String>()
            JobQueue(ModelRouter(fast, smart), metrics).use { queue ->
                assertTrue(queue.submit(LlmJob(1, "system", emptyList(), "short", ModelRole.FAST) { answers.add(it.orEmpty()) }))
                assertTrue(queue.submit(LlmJob(2, "system", emptyList(), "complex", ModelRole.SMART) { answers.add(it.orEmpty()) }))
                repeat(2) { assertEquals("готово", answers.poll(5, TimeUnit.SECONDS)) }
            }
            val fastRequest = assertNotNull(requests.poll())
            val smartRequest = assertNotNull(requests.poll())
            assertContains(fastRequest.first, "\"model\":\"fast\"")
            assertNull(fastRequest.second)
            assertContains(smartRequest.first, "\"model\":\"expert\"")
            assertEquals("Bearer test-token", smartRequest.second)
            assertEquals(1L, metrics[Metric.FAST])
            assertEquals(1L, metrics[Metric.SMART])
            assertEquals(0L, metrics.pending.get())
            val fallback = assertNotNull(ModelRouter(ModelSettings(), smart).select(ModelRole.FAST))
            assertEquals(ModelRole.SMART, fallback.first)
            assertEquals("готово", runBlocking { fallback.second.generateWithHistory("system", emptyList(), "fallback") })
        } finally {
            server.stop(0)
        }
    }
}
