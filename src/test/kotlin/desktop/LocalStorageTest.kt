package com.azarin.typography.desktop

import com.azarin.typography.analysis.RussianStemmer
import com.azarin.typography.bot.*
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.services.HttpModelService
import com.azarin.typography.state.*
import com.azarin.typography.utils.TextProvider
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class LocalStorageTest {
    @Test
    fun legacyOrdersHistoryAndSupportImportOnlyOnce() {
        val folder = Files.createTempDirectory("typography-import")
        val chatFolder = Files.createDirectories(folder.resolve("chats"))
        val orderFile = folder.resolve("orders-bot.json")
        val supportFile = folder.resolve("support-bot-9.json")
        val manager = OrderOwner(7, "Юлия")
        val old = WorkOrder(9, 15, "dialog", "sub", true, "Буклеты", "400 шт.", status = OrderStatus.COMPLETED, owner = manager)
        val message = ChatMessage(50, ChatAuthor.OPERATOR, "Старый ответ")
        Files.writeString(chatFolder.resolve("15.jsonl"), kotlinx.serialization.json.Json.encodeToString(message) + "\n")
        Files.writeString(chatFolder.resolve("15.json"), AppFiles.json.encodeToString(ChatClient(15, "Клиент", preferredName = "Олег")))
        Files.writeString(orderFile, """{"orders":[${AppFiles.json.encodeToString(old)}],"managers":[]}""")
        Files.writeString(supportFile, """{"15":"dialog"}""")
        val book = OrderBook(orderFile)
        val archive = ChatArchive(chatFolder)
        assertEquals(old, book.get(9))
        assertEquals(listOf(manager), book.roster())
        assertEquals("Олег", archive.profile(15)?.preferredName)
        assertEquals(message, archive.read(15, 3).first.single())
        archive.append(15, ChatAuthor.OPERATOR, "Новый ответ", managerId = manager.id, managerName = manager.name,
            orderNumber = old.number, orderScope = book.scope)
        val support = SupportInbox(supportFile)
        assertEquals("dialog", support.token(15))
        support.select(7, 15)
        assertEquals(15L, SupportInbox(supportFile).selectedBy(7))
        assertTrue(support.close(15, "dialog"))
        assertNull(SupportInbox(supportFile).token(15))
        val restored = ChatArchive(chatFolder)
        assertEquals(listOf(message), restored.read(15, 3).first.take(1))
        assertEquals("Новый ответ", restored.managerMessages(7, book.scope, 9).single().text)
        assertTrue(restored.read(15, 1).second)
        assertEquals(1, OrderBook(orderFile).allOrders().size)
    }

    @Test
    fun internalNotesAndRemarksRemainAvailableAfterRestart() {
        val folder = Files.createTempDirectory("typography-customer-desk")
        val store = CustomerRecords(LocalDatabase(folder))
        store.saveNotes(30, "Выдача после 16:00\nСогласовывать изменения письменно")
        assertTrue(store.remark("main", 7, 30, 2, "Уточните статус до ответа клиенту."))
        assertTrue(store.remark("main", 7, 30, 2, "Неприемлемая формулировка.", "иначе выкинем", "event-1"))
        assertFalse(store.remark("main", 7, 30, 2, "Повторная проверка.", "иначе выкинем", "event-2"))
        assertTrue(store.remark("main", 7, 31, 3, "Другой клиент.", "иначе выкинем", "event-3"))
        val restored = CustomerRecords(LocalDatabase(folder))
        assertContains(restored.noteSummary(30), "• Выдача после 16:00")
        assertEquals(setOf("Панель", "ИИ"), restored.remarks("main", 7).map { it.origin }.toSet())
        assertEquals(emptyList(), restored.remarks("another", 7))
    }

    @Test
    fun sessionsAndLimitsSurviveRestartAndConcurrentRequests() {
        val folder = Files.createTempDirectory("typography-sessions")
        val db = LocalDatabase(folder)
        val sessions = SessionManager(db, "bot")
        val data = UserSession(mode = UserMode.LLM_CHAT, currentCalculation = CalculationData(quantity = 600))
        sessions.updateSession(100, data)
        data.conversationHistory.add("Хочу листовки" to "Какой тираж?")
        sessions.persistHistory(100, data.conversationHistory)
        sessions.updateMessage(100, data, 55)
        val restored = SessionManager(db, "bot").getSession(100)
        assertEquals(UserMode.LLM_CHAT, restored.mode)
        assertEquals(55L, restored.lastBotMessageId)
        assertEquals(600, restored.currentCalculation?.quantity)
        assertEquals("Какой тираж?", restored.conversationHistory.single().second)
        assertEquals(UserMode.MAIN_MENU, SessionManager(db, "other").getSession(100).mode)

        val day = Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"), ZoneOffset.UTC)
        val first = RequestLimiter(db, "bot", day)
        val second = RequestLimiter(LocalDatabase(folder), "bot", day)
        Executors.newFixedThreadPool(8).use { pool ->
            val accepted = (1..18).map { attempt ->
                pool.submit<Boolean> { (if (attempt % 2 == 0) first else second).isAllowed(100, LimitType.IMAGE_GENERATION) }
            }.count { it.get() }
            assertEquals(2, accepted)
        }
        assertFalse(RequestLimiter(db, "bot", day).isAllowed(100, LimitType.IMAGE_GENERATION))
        val tomorrow = Clock.offset(day, java.time.Duration.ofDays(1))
        assertTrue(RequestLimiter(db, "bot", tomorrow).isAllowed(100, LimitType.IMAGE_GENERATION))
    }

    @Test
    fun keysMigrateThroughWindowsDpapi() {
        if (!com.sun.jna.Platform.isWindows()) return
        val folder = Files.createTempDirectory("typography-protection")
        val settings = AppSettings(token = "1234:sample", fast = ModelSettings(key = "reference-test-key"))
        val path = folder.resolve("settings.json")
        Files.writeString(path, AppFiles.json.encodeToString(settings))
        assertEquals(settings, AppFiles(folder).readSettings())
        val protected = Files.readString(path)
        assertFalse("1234:sample" in protected)
        assertFalse("reference-test-key" in protected)
        assertContains(protected, "dpapi:v1:")
        assertEquals(settings, AppFiles(folder).readSettings())
    }

    @Test
    fun cuttingRequiresDimensionsAndConfiguredMaterialRate() {
        fun pricing(catalog: PriceCatalog): AiPricing {
            val lists = PriceListProvider(catalog.documents)
            return AiPricing(catalog, lists, CalculatorService(lists, TextProvider("messages_ru.properties")), emptyList())
        }

        val catalog = PriceCatalog.defaults()
        val line = PricingLine("cutting", "pet_0.5mm", "100")
        assertContains(pricing(catalog).quote(listOf(line)).text, "Уточните размеры")
        val sized = line.copy(width_mm = 120.0, height_mm = 150.0)
        assertContains(pricing(catalog).quote(listOf(sized)).text, "ориентировочной ставке")
        val tariff = catalog.rows().single { it.document == "operations" && "pet_0.5mm" in it.path }
        assertTrue(pricing(catalog.edit(listOf(tariff.copy(value = "45")))).quote(listOf(sized)).calculated)
        val confirmed = catalog.edit(listOf(tariff.copy(provisional = false)))
        assertFalse(confirmed.rows().single { it.path == tariff.path }.provisional)
        assertFalse(pricing(confirmed).quote(listOf(sized)).text.contains("ориентировочной ставке"))
        assertEquals("куп", RussianStemmer.stem("купив"))
        assertEquals(RussianStemmer.stem("расчета"), RussianStemmer.stem("расчётом"))
        assertNull(AiReply.read("""{"reply":"Какая отделка нужна?","pricing":{"lines":[]}}""").pricing)
    }

    @Test
    fun gigaRefreshesRejectedBearerExactlyOnce() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val authentications = AtomicInteger()
        val attempts = AtomicInteger()
        server.createContext("/oauth") { exchange ->
            val count = authentications.incrementAndGet()
            val json = """{"access_token":"access-$count","expires_at":${System.currentTimeMillis() + 120_000}}"""
            exchange.sendResponseHeaders(200, json.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(json.toByteArray()) }
        }
        server.createContext("/chat/completions") { exchange ->
            attempts.incrementAndGet()
            if (exchange.requestHeaders.getFirst("Authorization") == "Bearer access-2") {
                val json = """{"choices":[{"message":{"content":"Готово"}}]}""".toByteArray()
                exchange.sendResponseHeaders(200, json.size.toLong())
                exchange.responseBody.use { it.write(json) }
            } else {
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
            }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}"
        try {
            val service = HttpModelService(ModelSettings(Provider.GIGA, url, "test", "example"), oauthUrl = "$url/oauth")
            assertEquals("Готово", runBlocking { service.generateWithHistory("", emptyList(), "Проверка") })
            assertEquals(2, authentications.get())
            assertEquals(2, attempts.get())
        } finally {
            server.stop(0)
        }
    }
}
