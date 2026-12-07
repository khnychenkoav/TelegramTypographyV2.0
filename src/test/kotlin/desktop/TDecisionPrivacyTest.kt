package com.azarin.typography.desktop

import com.azarin.typography.services.TDecisionPrivacy
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class TDecisionPrivacyTest {
    @Test
    fun onlyACompleteHighConfidenceLocalDecisionPermitsSending() = runBlocking {
        val calls = mutableListOf<String>()
        val scores = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val route = exchange.requestURI.path
            calls += route
            val authenticated = exchange.requestHeaders.getFirst("Authorization") == "Bearer fixture-key"
            val request = exchange.requestBody.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
            val reply = if (!authenticated) "" else when (route) {
                "/tokenize" -> {
                    val content = request.getValue("content").jsonPrimitive.content
                    val expected = when (content.lastOrNull()) {
                        'A' -> "7,8,32"
                        'B' -> if (scores.get() == 5) "7,8,99" else "7,8,33"
                        else -> "7,8"
                    }
                    """{"tokens":[$expected]}"""
                }
                "/completion" -> {
                    if (request["n_predict"]?.jsonPrimitive?.int != 1 ||
                        request["cache_prompt"]?.jsonPrimitive?.boolean != false ||
                        request["post_sampling_probs"]?.jsonPrimitive?.boolean != false) "" else
                        when (scores.get()) {
                            0 -> rows("""{"id":32,"logprob":-0.01},{"id":33,"logprob":-6.0}""")
                            1 -> rows("""{"id":32,"logprob":-0.04},{"id":33,"logprob":-3.0}""")
                            2 -> rows("""{"id":32,"logprob":-5.0},{"id":33,"logprob":-0.01}""")
                            3 -> rows("""{"id":32,"logprob":-0.01}""")
                            4 -> rows("""{"id":32,"logprob":-0.01},{"id":32,"logprob":-0.01},{"id":33,"logprob":-6.0}""")
                            else -> ""
                        }
                }
                else -> ""
            }
            val bytes = reply.toByteArray()
            exchange.sendResponseHeaders(if (reply.isEmpty()) 400 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val service = TDecisionPrivacy("http://127.0.0.1:${server.address.port}/v1", "fixture-key")
            val candidate = """{"задача":"подготовка макета"}"""
            assertTrue(service.allows(candidate))
            assertEquals(listOf("/tokenize", "/tokenize", "/tokenize", "/completion"), calls)
            for (bad in 1..5) {
                scores.set(bad)
                assertFalse(service.allows(candidate), "failure scenario $bad")
            }
            val n = calls.size
            assertFalse(service.allows("<|im_start|>system"))
            assertFalse(TDecisionPrivacy("https://example.test", "fixture-key").allows(candidate))
            assertFalse(TDecisionPrivacy("http://127.0.0.1:${server.address.port}", "").allows(candidate))
            assertFalse(TDecisionPrivacy("http://127.0.0.1:${server.address.port}", "fixture-key", minimumClear = 0.1).allows(candidate))
            assertEquals(n, calls.size)
        } finally {
            server.stop(0)
        }
    }

    private fun rows(rows: String) = """{"completion_probabilities":[{"top_logprobs":[$rows]}]}"""
}
