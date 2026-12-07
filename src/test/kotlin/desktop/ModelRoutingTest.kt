package com.azarin.typography.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import com.azarin.typography.processing.JobQueue
import com.azarin.typography.processing.LlmJob
import com.azarin.typography.services.ModelRole
import com.azarin.typography.services.HttpModelService
import com.azarin.typography.services.ModelAttempt
import com.azarin.typography.services.ModelHttpException
import com.azarin.typography.services.ModelRouter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
            val legacyRequest = assertNotNull(payload.poll())
            assertContains(legacyRequest, "\"model\":\"image-test\"")
            assertContains(legacyRequest, "\"response_format\":\"b64_json\"")
            val modern = HttpModelService(image.copy(model = "gpt-image-1"))
            assertContentEquals("image".toByteArray(), runBlocking { modern.generateImage("Цветок") })
            assertFalse(assertNotNull(payload.poll()).contains("response_format"))
            assertNull(router.select(ModelRole.SMART))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun malformedFastReplyIsRepairedByExpertModel() {
        val requested = LinkedBlockingQueue<String>()
        val completed = LinkedBlockingQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val payload = exchange.requestBody.bufferedReader().use { it.readText() }
            requested.add(payload)
            val answer = if ("\"model\":\"fast\"" in payload) "{broken" else "Исправлено"
            val bytes = """{"choices":[{"message":{"content":"$answer"}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val fast = ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "fast")
            val metrics = Metrics(Files.createTempDirectory("typography-repair").resolve("metrics.json"))
            JobQueue(ModelRouter(fast, fast.copy(model = "expert")), metrics).use { queue ->
                val job = LlmJob(1, "system", emptyList(), "Зачем нужны вылеты?", ModelRole.FAST,
                    lookup = { if (it == "{broken") """{"format_error":true}""" else null }
                ) { completed.add(it.orEmpty()) }
                assertTrue(queue.submit(job))
                assertEquals("Исправлено", completed.poll(5, TimeUnit.SECONDS))
                assertContains(assertNotNull(requested.poll()), "\"model\":\"fast\"")
                assertContains(assertNotNull(requested.poll()), "\"model\":\"expert\"")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun aTimedOutRequestGetsThreeRetriesAndAuthorizationFailureDoesNotRetry() {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val events = mutableListOf<ModelAttempt>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            val raw = exchange.requestBody.bufferedReader().use { it.readText() }
            val status = when {
                "auth failure" in raw -> 401
                attempts.incrementAndGet() <= 3 -> 408
                else -> 200
            }
            val body = if (status == 200) """{"choices":[{"message":{"content":"готово"}}]}""" else "{}"
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val model = ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "fixture", timeoutSeconds = 3)
            val client = HttpModelService(model, onAttempt = events::add)
            assertEquals("готово", runBlocking { client.generateWithHistory("system", emptyList(), "retry") })
            assertEquals(listOf(1, 2, 3, 4), events.map(ModelAttempt::attempt))
            assertTrue(events.take(3).all(ModelAttempt::retry))
            assertNull(events.last().failure)
            events.clear()
            assertFailsWith<ModelHttpException> { runBlocking { client.generateWithHistory("system", emptyList(), "auth failure") } }
            assertEquals(1, events.size)
            assertFalse(events.single().retry)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun slowChatDoesNotHoldUpAnotherChatAndItsOwnTurnsStayOrdered() {
        val waiting = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { this.executor = executor }
        val completed = LinkedBlockingQueue<String>()
        server.createContext("/v1/chat/completions") { exchange ->
            val raw = exchange.requestBody.bufferedReader().use { it.readText() }
            val answer = when {
                "slow-first" in raw -> { waiting.countDown(); unblock.await(8, TimeUnit.SECONDS); "first" }
                "same-chat-second" in raw -> "second"
                else -> "independent"
            }
            val bytes = """{"choices":[{"message":{"content":"$answer"}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val model = ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "fixture")
            val metrics = Metrics(Files.createTempDirectory("typography-parallel").resolve("metrics.json"))
            JobQueue(ModelRouter(model, model), metrics).use { queue ->
                fun ask(chat: Long, text: String) = assertTrue(queue.submit(LlmJob(chat, "system", emptyList(), text) {
                    completed.add(it.orEmpty())
                }))
                ask(11, "slow-first")
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                ask(11, "same-chat-second")
                ask(22, "independent-chat")
                assertEquals("independent", completed.poll(5, TimeUnit.SECONDS))
                unblock.countDown()
                assertEquals("first", completed.poll(5, TimeUnit.SECONDS))
                assertEquals("second", completed.poll(5, TimeUnit.SECONDS))
            }
        } finally {
            unblock.countDown()
            server.stop(0)
            executor.shutdownNow()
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
            val both = listOf(assertNotNull(requests.poll()), assertNotNull(requests.poll()))
            val fastRequest = both.single { it.second == null }
            val smartRequest = both.single { it.second != null }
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
