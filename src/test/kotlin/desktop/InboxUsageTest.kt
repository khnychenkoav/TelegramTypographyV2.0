package com.azarin.typography.desktop

import com.azarin.typography.bot.ManagerInbox
import com.azarin.typography.services.TokenUsage
import com.azarin.typography.state.SessionManager
import com.azarin.typography.state.UserSession
import com.github.kotlintelegrambot.bot
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class InboxUsageTest {
    @Test
    fun forumReusesClientTopicAndRemindsOnceUntilAResponse() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = ConcurrentLinkedQueue<Pair<String, JsonObject>>()
        val thread = AtomicLong(20)
        server.createContext("/") { exchange ->
            val route = exchange.requestURI.path.substringAfterLast('/')
            val body = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
            requests += route to body
            val result = when (route) {
                "getChat" -> """{"is_forum":true}"""
                "createForumTopic" -> """{"message_thread_id":${thread.incrementAndGet()}}"""
                else -> """{"message_id":88}"""
            }
            val response = """{"ok":true,"result":$result}""".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        LocalDatabase(Files.createTempDirectory("typography-forum")).use { db ->
            try {
                val url = "http://127.0.0.1:${server.address.port}/"
                val bot = bot { token = "1234:mock"; apiUrl = url }
                val inbox = ManagerInbox(-1009876543210, "test", "1234:mock", url, db, { "Клиент" }) { error(it) }
                assertTrue(inbox.post(bot, 77, "Заявка"))
                assertTrue(inbox.post(bot, 77, "Дополнение"))
                assertEquals(77L, inbox.clientInThread(21))
                val now = 10_000_000L
                inbox.received(77, now - 3_600_001)
                inbox.remind(bot, now)
                inbox.remind(bot, now + 60_000)
                val deliveries = requests.filter { it.first == "sendMessage" }.map { it.second }
                assertEquals(listOf(21L, 21L, 22L), deliveries.map { it.getValue("message_thread_id").jsonPrimitive.long })
                assertTrue(deliveries.last().getValue("text").jsonPrimitive.content.contains("ждёт 60 мин"))
                inbox.handled(77)
                inbox.received(77, now + 5)
                inbox.remind(bot, now + 3_600_010)
                assertEquals(2, requests.count { it.first == "createForumTopic" })
                assertEquals(4, requests.count { it.first == "sendMessage" })
            } finally { server.stop(0) }
        }
    }

    @Test
    fun clearingContextPreservesUsageAndName() {
        LocalDatabase(Files.createTempDirectory("typography-context")).use { db ->
            val sessions = SessionManager(db, "bot")
            val metering = UsageLedger(db)
            sessions.updateSession(5, UserSession(name = "Анна", conversationHistory = mutableListOf("Вопрос" to "Ответ")))
            metering.tokens("bot", 5, TokenUsage(100, true))
            metering.tokens("bot", 5, TokenUsage(31, false))
            metering.image("bot", 5)
            metering.image("bot", 7)
            assertEquals(1, metering.context("bot", 5).turns)
            assertEquals(100L, metering.series("bot", UsagePeriod.DAY, 5).sumOf { it.tokens })
            assertEquals(31L, metering.series("bot", UsagePeriod.WEEK, 5).sumOf { it.estimated })
            sessions.clearAiContext(5)
            assertEquals(0, metering.context("bot", 5).turns)
            assertEquals("Анна", sessions.getSession(5).name)
            assertEquals(2, metering.series("bot", UsagePeriod.MONTH).sumOf { it.photos }.toInt())
        }
    }
}
