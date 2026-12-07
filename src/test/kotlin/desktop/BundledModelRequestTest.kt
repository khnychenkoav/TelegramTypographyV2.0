package com.azarin.typography.desktop

import com.azarin.typography.services.HttpModelService
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.*

class BundledModelRequestTest {
    @Test
    fun fullContextRetriesOnlyWithoutOldTurns() {
        val requests = LinkedBlockingQueue<JsonObject>()
        val fake = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fake.createContext("/v1/chat/completions") { exchange ->
            val json = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()).jsonObject }
            requests.add(json)
            val long = json.getValue("messages").jsonArray.size > 2
            val body = if (long) """{"error":{"type":"exceed_context_size_error"}}"""
                else """{"choices":[{"message":{"content":"Готово"}}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(if (long) 400 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        fake.start()
        try {
            val model = HttpModelService(ModelSettings(Provider.LLAMA_CPP,
                "http://127.0.0.1:${fake.address.port}/v1", "demo", builtIn = true))
            val system = "Прайс и инструкции"
            val question = "Сколько стоят 250 листовок?"
            assertEquals("Готово", runBlocking { model.generateWithHistory(system, listOf("Старое" to "Неактуально"), question) })
            assertEquals(2, requests.size)
            val first = requests.remove()
            val retry = requests.remove()
            assertEquals(512, first.getValue("max_tokens").jsonPrimitive.int)
            assertFalse(first.getValue("chat_template_kwargs").jsonObject.getValue("enable_thinking").jsonPrimitive.boolean)
            assertEquals(listOf(system, question), retry.getValue("messages").jsonArray.map {
                it.jsonObject.getValue("content").jsonPrimitive.content
            })
        } finally {
            fake.stop(0)
        }
    }
}
