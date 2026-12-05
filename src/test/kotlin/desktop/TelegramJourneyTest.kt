package org.example.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

class TelegramJourneyTest {
    @Test
    fun clientCanCompleteAndDeliverConfiguredOrder() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val updates = LinkedBlockingQueue<String>()
        val sent = LinkedBlockingQueue<Map<String, String>>()
        val message = """{"message_id":77,"date":1700000000,"chat":{"id":99,"type":"private","first_name":"Клиент"}}"""
        server.createContext("/") { exchange ->
            val rawBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val result = when (exchange.requestURI.path.substringAfterLast('/')) {
                "getMe" -> """{"id":12345,"is_bot":true,"first_name":"Панель","username":"typography_test_bot"}"""
                "getUpdates" -> updates.poll(250, TimeUnit.MILLISECONDS)?.let { "[$it]" } ?: "[]"
                "sendMessage", "editMessageText" -> {
                    sent.add(parameters(rawBody.ifEmpty { exchange.requestURI.rawQuery.orEmpty() }))
                    message
                }
                else -> "true"
            }
            val response = """{"ok":true,"result":$result}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val runtime = BotRuntime(Files.createTempDirectory("typography-telegram"), "http://127.0.0.1:${server.address.port}/")
        val chat = """{"id":99,"type":"private","first_name":"Клиент"}"""
        val customer = """{"id":99,"is_bot":false,"first_name":"Клиент"}"""
        val flow = OrderFlow("Наклейки", listOf(FlowQuestion("Какой тираж?", QuestionType.NUMBER)))
        val settings = AppSettings(token = "12345:mock", operatorChat = 123, flows = listOf(flow), originalFaqs = false)
        fun textUpdate(id: Int, text: String, entities: String = "[]") =
            """{"update_id":$id,"message":{"message_id":$id,"date":1700000000,"chat":$chat,"from":$customer,"text":"$text","entities":$entities}}"""
        fun buttonUpdate(id: Int, data: String) =
            """{"update_id":$id,"callback_query":{"id":"$id","from":$customer,"message":$message,"chat_instance":"test","data":"$data"}}"""
        fun nextText() = assertNotNull(sent.poll(5, TimeUnit.SECONDS)).getValue("text")

        try {
            runtime.start(settings, PriceCatalog.defaults())
            assertEquals("@typography_test_bot", runtime.username)
            updates.add(textUpdate(101, "/start", """[{"type":"bot_command","offset":0,"length":6}]"""))
            assertContains(nextText(), "Азарин")
            updates.add(buttonUpdate(102, "flow:menu"))
            assertContains(nextText(), "Выберите услугу")
            updates.add(buttonUpdate(103, "flow:open:${flow.id}"))
            assertContains(nextText(), "Какой тираж?")
            updates.add(textUpdate(104, "100"))
            assertContains(nextText(), "Проверьте заявку")
            updates.add(buttonUpdate(105, "flow:send"))
            val order = assertNotNull(sent.poll(5, TimeUnit.SECONDS))
            assertEquals("123", order["chat_id"])
            assertContains(order.getValue("text"), "Наклейки")
            assertContains(order.getValue("text"), "100")
            assertContains(nextText(), "Заявка отправлена")
            assertEquals(1L, runtime.metrics[Metric.ORDERS])
        } finally {
            runtime.stop()
            server.stop(0)
        }
    }

    private fun parameters(body: String): Map<String, String> {
        if (body.startsWith("{")) {
            return Json.parseToJsonElement(body).jsonObject.mapValues { (_, value) ->
                (value as? JsonPrimitive)?.content ?: value.toString()
            }
        }
        return body.split('&').filter { '=' in it }.associate { entry ->
            entry.substringBefore('=') to URLDecoder.decode(entry.substringAfter('='), Charsets.UTF_8)
        }
    }
}
