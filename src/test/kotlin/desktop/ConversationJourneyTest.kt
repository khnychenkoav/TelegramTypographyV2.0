package com.azarin.typography.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import com.azarin.typography.bot.AiReply
import com.azarin.typography.bot.AiPricing
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.utils.TextProvider
import com.azarin.typography.bot.SupportInbox
import com.azarin.typography.bot.orderContact
import com.azarin.typography.bot.likelyName
import com.azarin.typography.bot.requestsDesign
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class ConversationJourneyTest {
    private data class Sent(val method: String, val id: Long, val chat: Long, val text: String, val markup: String)

    @Test
    fun welcomeAiOrderAndOngoingManagerConversation() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val updates = LinkedBlockingQueue<JsonObject>()
        val sent = LinkedBlockingQueue<Sent>()
        val modelCalls = LinkedBlockingQueue<JsonArray>()
        val imageCalls = LinkedBlockingQueue<String>()
        val welcomeUploads = LinkedBlockingQueue<Boolean>()
        val messages = AtomicLong(100)
        val offsets = AtomicLong(1000)
        val polls = AtomicLong()
        val bot = person(12345, "Панель", true)

        server.createContext("/") { exchange ->
            val raw = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val method = exchange.requestURI.path.substringAfterLast('/')
            val response = if (method == "completions") {
                val modelHistory = Json.parseToJsonElement(raw).jsonObject.getValue("messages").jsonArray
                modelCalls.add(modelHistory)
                val rawQuestion = modelHistory.last().jsonObject.getValue("content").jsonPrimitive.content
                val question = rawQuestion.substringAfterLast("Текущее сообщение клиента:\n")
                val answer = when (question) {
                    "Придумай и нарисуй логотип для кофейни" ->
                        """{"prompt":"Лаконичная чашка с паром в форме листа, тёплая охра, спокойная композиция"}"""
                    "Сейчас, иначе выкинем" -> """{"clear":true,"quote":"иначе выкинем"}"""
                    "Анна" -> """{"reply":"Спасибо, Анна.","preferred_name":"Анна"}"""
                    "Сколько стоят 600 листовок A6 на бумаге 150 г с двух сторон?" -> if (
                        "quote_repair" !in modelHistory.first().jsonObject.getValue("content").jsonPrimitive.content
                    ) "Помогу посчитать по прайсу. Уточните, пожалуйста, изделие и тираж."
                    else """
                        {"reply":"Приведу предварительный расчёт.","pricing":{"lines":[
                          {"type":"digital_printing","code":"мелованная_200-300г","quantity":600,"sides":2,"width_mm":105,"height_mm":148,
                           "reference":true,"basis":"Тариф для бумаги 200–300 г/м² взят как ориентир для 150 г/м²."},
                          {"type":"custom","code":"lamination","quantity":"600"}
                        ]}}
                    """.trimIndent()
                    "У меня нестандартный заказ" -> {
                        if ("quote_repair" in modelHistory.first().jsonObject.getValue("content").jsonPrimitive.content)
                            "Расскажите, какое изделие нужно и где оно будет использоваться. Подберу подходящий способ печати."
                        else """{"reply":"Подключу менеджера.","handoff":{"reason":"Заказ сложный"}}"""
                    }
                    "Вспомните старую беседу о пробном синем картоне, пожалуйста" -> {
                        if ("Результат разрешённого поиска" in modelHistory.first().jsonObject.getValue("content").jsonPrimitive.content)
                            "В прошлой беседе обсуждали пробный синий картон."
                        else """{"lookup":{"type":"history","query":"синий картон"}}"""
                    }
                    "Сравните 100 и 200 экземпляров с отделкой" -> """
                        {"pricing":{"options":[
                          {"label":"100 штук","lines":[{"type":"custom","code":"lamination","quantity":100}],
                           "order":{"product":"Ламинация","quantity":"100 шт.","details":"По прайсу"}},
                          {"label":"200 штук","lines":[{"type":"custom","code":"lamination","quantity":200}],
                           "order":{"product":"Ламинация","quantity":"200 шт.","details":"По прайсу"}}
                        ]}}
                    """.trimIndent()
                    "Нужно подтвердить оплату" -> """{"reply":"Подключу менеджера.","handoff":{"reason":"Нужно проверить оплату"}}"""
                    "Измени тираж на 800" -> """
                        {"reply":"Обновил черновик.","order":{"product":"Печать чёрно-белых постеров А3","quantity":"800 шт.","details":"А3, печать с одной стороны, готовый макет клиента"}}
                    """.trimIndent()
                    "Посчитайте 400 цветных открыток А6 с одной стороны на мелованной бумаге" -> """
                        {"pricing":{"lines":[{"type":"digital_printing","code":"мелованная_200-300г","quantity":"400","sides":1,"width_mm":105,"height_mm":148}]}}
                    """.trimIndent()
                    "Согласен, оформляем по этой оценке." -> """
                        {"order":{"product":"Открытки","quantity":"400 шт.","details":"А6 105×148 мм, односторонняя печать, мелованная бумага, готовый макет"}}
                    """.trimIndent()
                    "100 штук" -> """
                        {"reply":"Подготовил черновик.","order":{"product":"наклейки","quantity":"100 шт.","details":"50×50 мм, для витрины"}}
                    """.trimIndent()
                    else -> "**Спасибо за вопрос.**\n\n- Какой у вас тираж?"
                }
                buildJsonObject { putJsonArray("choices") { add(buildJsonObject {
                    putJsonObject("message") { put("content", answer) }
                }) } }
            } else if (method == "generations") {
                imageCalls.add(Json.parseToJsonElement(raw).jsonObject.getValue("prompt").jsonPrimitive.content)
                buildJsonObject { putJsonArray("data") { add(buildJsonObject { put("b64_json", "aW1hZ2U=") }) } }
            } else {
                val result = when (method) {
                    "getMe" -> JsonObject(bot + ("username" to JsonPrimitive("typography_test_bot")))
                    "copyMessage" -> buildJsonObject { put("message_id", messages.incrementAndGet()) }
                    "getUpdates" -> {
                        polls.incrementAndGet()
                        updates.poll(90, TimeUnit.MILLISECONDS)?.let { JsonArray(listOf(it)) } ?: JsonArray(emptyList())
                    }
                    "sendPhoto", "sendMessage", "editMessageText" -> {
                        val args = parameters(raw.ifEmpty { exchange.requestURI.rawQuery.orEmpty() })
                        val chatId = args["chat_id"]?.toLongOrNull() ?: error("No destination on $method.")
                        val id = args["message_id"]?.toLongOrNull() ?: messages.incrementAndGet()
                        sent.add(Sent(method, id, chatId, args["text"] ?: args["caption"].orEmpty(), args["reply_markup"].orEmpty()))
                        if (args["caption"]?.startsWith("Здравствуйте!") == true) {
                            welcomeUploads.add("filename=\"typography.jpg\"" in raw)
                        }
                        message(id, chatId, bot, args["text"] ?: "")
                    }
                    else -> JsonPrimitive(true)
                }
                buildJsonObject { put("ok", true); put("result", result) }
            }
            val bytes = response.toString().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val folder = Files.createTempDirectory("typography-conversation")
        val terms = writeTestPrivacy(folder)
        val runtime = BotRuntime(folder, "$base/")
        val privacy = com.azarin.typography.bot.PrivacyConsent(runtime.database, "12345", terms)
        for (chat in 99L..104L) assertTrue(privacy.accept(chat, "pd:yes:" + terms.fingerprint, terms.displayedText))
        val originalArt = folder.resolve("custom.png")
        val raster = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB)
        javax.imageio.ImageIO.write(raster, "png", originalArt.toFile())
        val replacement = TelegramArtwork(folder).importImage(originalArt)
        val settings = AppSettings(token = "12345:mock", operatorChat = 123,
            fast = ModelSettings(Provider.COMPATIBLE, "$base/v1", "mock"), originalFaqs = false,
            image = ModelSettings(Provider.COMPATIBLE, "$base/v1", "image-test"),
            telegramArtwork = mapOf(ArtworkSlot.WELCOME to replacement))
        val client = person(99, "xy_123")
        val manager = person(123, "Менеджер")

        fun input(chat: Long, sender: JsonObject, text: String) {
            updates.add(buildJsonObject {
                put("update_id", offsets.incrementAndGet())
                put("message", message(messages.incrementAndGet(), chat, sender, text))
            })
        }
        fun tap(sentMessage: Sent, caller: JsonObject, callback: String) {
            updates.add(buildJsonObject {
                put("update_id", offsets.incrementAndGet())
                putJsonObject("callback_query") {
                    put("id", offsets.get().toString())
                    put("from", caller)
                    put("message", message(sentMessage.id, sentMessage.chat, bot, sentMessage.text))
                    put("chat_instance", "test")
                    put("data", callback)
                }
            })
        }
        fun replyTo(sentMessage: Sent, author: JsonObject, text: String) {
            updates.add(buildJsonObject {
                put("update_id", offsets.incrementAndGet())
                val reply = message(messages.incrementAndGet(), sentMessage.chat, author, text)
                put("message", JsonObject(reply + ("reply_to_message" to
                    message(sentMessage.id, sentMessage.chat, bot, sentMessage.text))))
            })
        }
        fun next(chat: Long): Sent = assertNotNull(sent.poll(6, TimeUnit.SECONDS)).also { assertEquals(chat, it.chat) }
        fun button(message: Sent, action: String) =
            assertNotNull(Regex("manager:$action:99:[0-9a-f]{12}").find(message.markup)).value
        fun modelRequest() = assertNotNull(modelCalls.poll(3, TimeUnit.SECONDS))
        try {
            runtime.start(settings, PriceCatalog.defaults().withCustomItems(listOf(
                CustomPriceItem("Ламинация", PriceUnit.PIECE, "2,50", id = "lamination")
            )))
            runtime.chats.append(99, ChatAuthor.OPERATOR, "Согласовали пробный синий картон")
            input(99, client, "/start")
            val welcome = next(99)
            assertEquals("sendPhoto", welcome.method)
            assertContains(welcome.text, "Здравствуйте!")
            assertEquals(true, welcomeUploads.poll(3, TimeUnit.SECONDS))

            val unusual = "Хочу заказать нестандартные наклейки для витрины, какой вариант подойдёт?"
            input(99, client, unusual)
            val answer = next(99)
            assertEquals("sendMessage", answer.method)
            assertContains(answer.text, "Спасибо за вопрос.")
            assertContains(answer.text, "Как к вам можно обращаться?")
            assertFalse(answer.text.contains('*'))
            assertContains(answer.markup, "menu:home")
            assertFalse(answer.markup.contains("calculate_order"))
            val instructions = modelRequest().first().jsonObject.getValue("content").jsonPrimitive.content
            assertContains(instructions, "уважительно")
            assertContains(instructions, "без Markdown")

            input(99, client, "Анна")
            assertContains(next(99).text, "Спасибо, Анна.")
            val nameContext = modelRequest().joinToString("\n") { it.jsonObject.getValue("content").jsonPrimitive.content }
            assertContains(nameContext, "Клиента уже спросили")

            input(99, client, "100 штук")
            val proposal = next(99)
            assertContains(proposal.text, "Тираж: 100 шт.")
            val history = modelRequest().map { it.jsonObject.getValue("content").jsonPrimitive.content }
            assertContains(history.joinToString("\n"), "Имя для обращения: Анна")
            assertTrue(unusual in history)
            assertTrue(history.any { it.contains("Какой у вас тираж?") })
            assertEquals(0L, runtime.metrics[Metric.ORDERS])
            assertTrue(sent.isEmpty())
            val approval = Regex("ai:send:[A-Za-z0-9_-]+").find(proposal.markup)?.value
            tap(proposal, client, assertNotNull(approval))
            assertContains(next(99).text, "Оставьте контакт")
            input(99, client, "потом оставлю")
            assertContains(next(99).text, "Пришлите, пожалуйста, контакт")
            assertEquals(0L, runtime.metrics[Metric.ORDERS])
            assertTrue(sent.isEmpty())
            input(99, client, "+7 900 123-45-67")
            val branchPrompt = next(99)
            assertContains(branchPrompt.text, "Выберите точку выдачи")
            tap(branchPrompt, client, "order:branch:krylova")

            val ticket = next(123)
            assertContains(ticket.text, "Новая заявка из консультации")
            assertContains(ticket.text, "Имя: Анна")
            assertContains(ticket.text, "Контакт: +7 900 123-45-67")
            assertContains(ticket.text, "Точка выдачи: Крылова, 38")
            assertContains(next(99).text, "Заявка у менеджера. Номер AZ-000001")
            tap(ticket, manager, button(ticket, "open"))
            assertContains(next(123).text, "Следующие сообщения")
            val gated = assertNotNull(runtime.panelBook(settings.token))
            assertTrue(assertNotNull(gated.get(1)).awaitingEstimate)
            input(123, manager, "Оценка: 1200 ₽")
            assertContains(next(99).text, "1200 ₽")

            input(99, client, "Можно на пятницу?")
            assertContains(next(123).text, "Можно на пятницу?")
            input(99, client, "Когда можно забрать заказ?")
            assertContains(next(123).text, "Когда можно забрать заказ?")
            input(123, manager, "Сейчас уточню срок.")
            assertContains(next(99).text, "Сейчас уточню срок.")
            input(99, client, "Тогда пришлю готовый макет.")
            assertContains(next(123).text, "Тогда пришлю готовый макет.")
            input(123, manager, "Жду файл, спасибо!")
            val managerReply = next(99)
            assertContains(managerReply.text, "Жду файл, спасибо!")
            assertTrue(SupportInbox(folder.resolve("support-12345-123.json")).isOpen(99))

            runtime.customers.saveNotes(99, "Выдача только после письменного подтверждения.")
            input(123, manager, "Сейчас, иначе выкинем")
            val clarification = next(123)
            assertContains(clarification.text, "Нужно уточнение")
            assertContains(clarification.text, "Сейчас, иначе выкинем")
            assertContains(clarification.text, "Выдача только после письменного подтверждения")
            assertContains(modelRequest().first().jsonObject.getValue("content").jsonPrimitive.content, "оскорбление")
            assertTrue(sent.isEmpty(), "Клиент не видел перехваченную реплику")
            input(99, client, "Из какой бумаги лучше сделать открытки?")
            assertContains(next(99).text, "Какой у вас тираж?")
            modelRequest()
            input(99, client, "Что выяснили?")
            assertContains(next(99).text, "жду подтверждения")
            replyTo(clarification, manager, "Предоставим вам скидку 20%")
            assertContains(next(123).text, "Уточнение осталось открытым")
            replyTo(clarification, manager, "Заказ сохранён. Забрать можно завтра после 16:00.")
            val resolution = next(99)
            assertContains(resolution.text, "Получил уточнение от команды")
            assertContains(resolution.text, "Заказ сохранён")
            assertFalse(resolution.text.contains("скидку"))
            assertContains(next(123).text, "доставлено клиенту")
            assertNull(runtime.customers.openCase("12345", 99))
            val remark = runtime.customers.remarks("12345", 123).single()
            assertEquals("ИИ", remark.origin)
            assertEquals("иначе выкинем", remark.evidence)

            val finish = assertNotNull(Regex("support:leave:[0-9a-f]{12}").find(resolution.markup)).value
            tap(resolution, client, finish)
            val closed = next(123)
            assertContains(closed.text, "Клиент завершил диалог")
            assertContains(closed.text, "Анна · ID 99")
            assertContains(next(99).text, "Диалог завершён")

            input(99, client, "Спроси у менеддера почему он завершил диалог")
            val directTicket = next(123)
            assertContains(directTicket.text, "Клиент попросил подключить менеджера")
            assertContains(next(99).text, "Передал ваш вопрос менеджеру")
            tap(ticket, manager, button(ticket, "close"))
            input(99, client, "Я всё ещё здесь")
            assertContains(next(123).text, "Я всё ещё здесь")
            tap(directTicket, manager, button(directTicket, "close"))
            assertContains(next(99).text, "Менеджер завершил диалог")

            input(99, client, "Нужно подтвердить оплату")
            val aiTicket = next(123)
            assertContains(aiTicket.text, "Нужно проверить оплату")
            assertContains(next(99).text, "Передал ваш вопрос менеджеру")
            modelRequest()
            tap(aiTicket, manager, button(aiTicket, "close"))
            assertContains(next(99).text, "Менеджер завершил диалог")

            input(99, client, "На самом деле меня зовут Мария. Пожалуйста, обращайтесь ко мне так.")
            assertContains(next(99).text, "Мария")
            assertEquals("Мария", ChatArchive(folder.resolve("chats")).profile(99)?.preferredName)

            input(99, client, "/start")
            val fresh = next(99)
            val archived = runtime.chats.read(99, 100).first
            assertEquals(5, archived.count { it.author == ChatAuthor.OPERATOR })
            tap(fresh, client, "start_chat")
            assertContains(next(99).text, "Расскажите")
            input(99, client, "цена")
            assertContains(next(99).text, "Какой у вас тираж?")
            val newDialog = modelRequest()
            assertTrue(newDialog.size > 2, "Режим менеджера не должен стирать контекст консультации")
            assertContains(newDialog.joinToString("\n") { it.jsonObject.getValue("content").jsonPrimitive.content },
                "Имя для обращения: Мария")

            input(99, client, "У меня нестандартный заказ")
            assertContains(next(99).text, "Подберу подходящий способ печати")
            modelRequest()
            modelRequest()
            assertTrue(sent.isEmpty())

            input(99, client, "Сколько стоят 600 листовок A6 на бумаге 150 г с двух сторон?")
            val estimate = next(99)
            assertContains(estimate.text, "75 листов")
            assertFalse(estimate.text.contains("Уточните, пожалуйста, изделие и тираж"))
            assertContains(estimate.text, "Оценка по аналогу")
            assertContains(estimate.text, "Ламинация")
            assertContains(estimate.text, "Ориентировочная стоимость: 10875 ₽")
            val pricePrompt = modelRequest().first().jsonObject.getValue("content").jsonPrimitive.content
            assertContains(pricePrompt, "custom | lamination | Ламинация | 2,50")
            assertContains(modelRequest().first().jsonObject.getValue("content").jsonPrimitive.content, "quote_repair")
            assertEquals(1L, runtime.metrics[Metric.QUOTES])
            val managerButton = assertNotNull(Regex("contact_operator").find(estimate.markup)).value
            tap(estimate, client, managerButton)
            assertContains(next(99).text, "передам ваше сообщение")
            input(99, client, "Уточните, пожалуйста, сроки")
            val contextualTicket = next(123)
            assertContains(contextualTicket.text, "600 листовок A6")
            assertContains(contextualTicket.text, "75 листов")
            assertContains(next(99).text, "Передал ваше сообщение")
            tap(contextualTicket, manager, button(contextualTicket, "close"))
            assertContains(next(99).text, "Менеджер завершил диалог")

            input(99, client, "Где мой заказ AZ-000001?")
            assertContains(next(99).text, "Статус: В работе")

            input(99, client, "Вспомните старую беседу о пробном синем картоне, пожалуйста")
            assertContains(next(99).text, "обсуждали пробный синий картон")
            modelRequest()
            val searched = modelRequest().first().jsonObject.getValue("content").jsonPrimitive.content
            assertContains(searched, "Согласовали пробный синий картон")

            input(99, client, "Сравните 100 и 200 экземпляров с отделкой")
            val choices = next(99)
            assertContains(choices.text, "250 ₽")
            assertContains(choices.text, "500 ₽")
            modelRequest()
            val second = Regex("ai:option:[a-z0-9-]+").findAll(choices.markup).last().value
            tap(choices, client, second)
            val chosen = next(99)
            assertContains(chosen.text, "Тираж: 200 шт.")
            assertContains(chosen.text, "500 ₽")
            assertFalse(chosen.text.contains("250 ₽"))

            input(99, client, "Где мой заказ AZ-000001?")
            val previousOrder = next(99)
            assertContains(previousOrder.text, "AZ-000001")
            tap(previousOrder, client, "order:repeat:1")
            assertContains(next(99).text, "Повтор заказа AZ-000001")

            input(99, client, "Когда могу забрать и где? Заказ мой")
            val pickup = next(99)
            assertContains(pickup.text, "AZ-000001")
            assertContains(pickup.text, "Крылова, 38")
            assertContains(pickup.text, "уточнить время выдачи")
            assertTrue(modelCalls.isEmpty())

            val orderBook = assertNotNull(runtime.panelBook(settings.token))
            val messagesByManager = runtime.chats.managerMessages(123, orderBook.scope, 1)
            assertEquals(listOf("Оценка: 1200 ₽", "Сейчас уточню срок.", "Жду файл, спасибо!"), messagesByManager.take(3).map { it.text })
            assertEquals(4, messagesByManager.size)
            fun changeStatus(stage: String, notification: String? = null) {
                val managerCard = Sent("sendMessage", 77, 123, "Выберите новый статус.", "")
                tap(managerCard, manager, "orders:status:1:$stage")
                assertContains(next(123).text, "Статус заказа обновлён")
                if (notification != null) {
                    val clientNotice = next(99)
                    assertContains(clientNotice.text, notification)
                    assertContains(clientNotice.text, "AZ-000001")
                }
            }
            changeStatus("WAITING_CLIENT")
            changeStatus("CONFIRMED", "Согласован")
            changeStatus("PRODUCTION", "В производстве")
            changeStatus("READY", "Готов к выдаче")
            changeStatus("COMPLETED", "Завершён")
            assertEquals(123, orderBook.get(1)?.closedBy?.id?.toInt())

            input(99, client, "Придумай и нарисуй логотип для кофейни")
            assertContains(next(99).text, "Готовлю первый визуальный прототип")
            val prototype = next(99)
            assertEquals("sendPhoto", prototype.method)
            assertContains(prototype.text, "Первый визуальный прототип")
            assertContains(assertNotNull(imageCalls.poll(3, TimeUnit.SECONDS)), "чашка с паром в форме листа")
            assertContains(modelRequest().joinToString("\n") { it.jsonObject.getValue("content").jsonPrimitive.content }, "Сам предложи")
            val posterClient = person(100, "Артём")
            val poster = orderBook.reserve(100, "poster-dialog", "poster-order", true,
                "Идея: Бумажный воздушный змей", "Заявка на дизайн\n\nИдея: Бумажный воздушный змей\nПродукт: Постер\nКоличество: 3")
            orderBook.markDelivered(poster.number)
            input(100, posterClient, "Сколько будет стоить мой заказ?")
            val question = next(100).text
            assertContains(question, "Постер · 3 шт.")
            assertContains(question, "Какой формат")
            assertFalse(question.contains("змей"))
            input(100, posterClient, "Квадратные хочу, 50 на 50 размер в сантиметрах")
            val large = next(100).text
            assertContains(large, "3 шт. · 500×500 мм")
            assertContains(large, "широкоформатная печать на бумаге")
            assertFalse(large.contains("₽"))
            input(100, posterClient, "Ну сколько это всё-таки будет стоить?")
            assertContains(next(100).text, "В прайсе нет подходящей ставки")
            input(100, posterClient, "Иди ты нахуй, зови менеджера")
            val managerRequest = next(123).text
            assertContains(managerRequest, poster.code)
            assertContains(managerRequest, "Постер · 3 шт. · 500×500 мм")
            assertContains(next(100).text, "Передал ваш вопрос менеджеру")
            assertTrue(modelCalls.isEmpty(), "Распознанный заказ и прямой вызов менеджера обслуживаются сразу")
            input(100, posterClient, "/settings")
            val preferences = next(100)
            assertContains(preferences.markup, "pref:name")
            tap(preferences, posterClient, "pref:name")
            assertContains(next(100).text, "Напишите имя")
            input(100, posterClient, "Антон")
            val savedName = next(100)
            assertContains(savedName.text, "Антон")
            tap(savedName, posterClient, "pref:clear")
            val confirmation = next(100)
            assertContains(confirmation.markup, "pref:clear:yes")
            tap(confirmation, posterClient, "pref:clear:yes")
            assertContains(next(100).text, "Антон")
            val newClient = person(101, "Иван")
            input(101, newClient, "создай заявку на изготовление тысячи постеров самых простых самых дешевых по готовому дизайну черно белых формата а3")
            val posterDraft = next(101)
            assertContains(posterDraft.text, "1000 чёрно-белых постеров А3")
            assertContains(posterDraft.markup, "ai:send:")
            input(101, newClient, "мне не надо ничего генерить у меня уже есть макет")
            assertContains(next(101).text, "1000 чёрно-белых постеров А3")
            assertTrue(imageCalls.isEmpty())
            updates.add(buildJsonObject {
                put("update_id", offsets.incrementAndGet())
                val file = buildJsonObject {
                    put("file_id", "poster-art")
                    put("file_unique_id", "poster-unique")
                    put("file_name", "poster-a3.pdf")
                }
                put("message", JsonObject((message(messages.incrementAndGet(), 101, newClient, "").toMutableMap().apply {
                    remove("text")
                    put("document", file)
                })))
            })
            val savedPosterFile = next(101)
            assertContains(savedPosterFile.text, "poster-a3.pdf")
            tap(savedPosterFile, newClient, assertNotNull(Regex("ai:send:[A-Za-z0-9_-]+").find(savedPosterFile.markup)).value)
            assertContains(next(101).text, "Оставьте контакт")
            input(101, newClient, "poster@example.com")
            val posterBranch = next(101)
            assertContains(posterBranch.text, "Выберите точку выдачи")
            tap(posterBranch, newClient, "order:branch:krasny")
            assertContains(next(123).text, "1000 шт.")
            assertContains(next(101).text, "Заявка у менеджера")
            val newPoster = orderBook.clientOrders(101).single()
            assertEquals("poster-a3.pdf", newPoster.attachments().single().name)
            input(101, newClient, "Измени тираж на 800")
            val revision = next(101)
            assertContains(revision.text, "800 шт.")
            assertContains(revision.markup, "Подтвердить изменения")
            assertContains(modelRequest().joinToString("\n") { it.jsonObject.getValue("content").jsonPrimitive.content },
                "number, равным ${newPoster.number}")
            tap(revision, newClient, assertNotNull(Regex("ai:send:[A-Za-z0-9_-]+").find(revision.markup)).value)
            assertContains(next(123).text, "Клиент подтвердил изменения")
            assertContains(next(101).text, "Изменения сохранены")
            assertContains(orderBook.clientOrders(101).single().brief, "800 шт.")
            assertEquals(newPoster.attachments(), orderBook.clientOrders(101).single().attachments())
            val cardClient = person(102, "Анастасия")
            input(102, cardClient, "Посчитайте 400 цветных открыток А6 с одной стороны на мелованной бумаге")
            val cardQuote = next(102)
            assertContains(cardQuote.text, "3100 ₽")
            assertContains(cardQuote.text, "другую бумагу")
            assertContains(cardQuote.markup, "ai:quote:options")
            modelRequest()
            tap(cardQuote, cardClient, "ai:quote:accept")
            val cardDraft = next(102)
            assertContains(cardDraft.text, "3100 ₽")
            assertContains(modelRequest().joinToString("\n") { it.jsonObject.getValue("content").jsonPrimitive.content }, "3100 ₽")
            tap(cardDraft, cardClient, assertNotNull(Regex("ai:send:[A-Za-z0-9_-]+").find(cardDraft.markup)).value)
            assertContains(next(102).text, "Оставьте контакт")
            input(102, cardClient, "card@example.com")
            val cardBranch = next(102)
            assertContains(cardBranch.text, "Выберите точку выдачи")
            tap(cardBranch, cardClient, "order:branch:krylova")
            assertContains(next(123).text, "Оценка для клиента: 3100 ₽")
            assertContains(next(102).text, "Предварительная оценка: 3100 ₽")
            val newCard = orderBook.clientOrders(102).single()
            assertFalse(newCard.awaitingEstimate)
            assertEquals("3100", newCard.communicatedEstimate)
            val decisions = runtime.aiAudit.recent(orderBook.scope, 102).flatten()
            assertTrue(decisions.any { it.stage == "Вызов модели" })
            assertTrue(decisions.any { it.stage == "Расчёт по прайсу" && it.details.contains("3100 ₽") })
            assertTrue(decisions.any { it.stage == "Заявка отправлена" && it.details.contains("3100 ₽") })
            assertTrue(runtime.aiAudit.recent("another-bot", 102).isEmpty())
            val keyringClient = person(103, "Ирина")
            input(103, keyringClient, "срочно заказ на 30 брелоков самых дешевых из акрила, макет готовый у меня есть")
            val initialKeyring = next(103).text
            assertContains(initialKeyring, "30 акриловых брелоков")
            assertContains(initialKeyring, "3 мм")
            input(103, keyringClient, "самый дешевый но чтоб адекватно выглядело подбери")
            val keyring = next(103).text
            assertContains(keyring, "30 акриловых брелоков")
            assertContains(keyring, "2000 ₽")
            assertContains(keyring, "3000 ₽")
            input(103, keyringClient, "до двух тысяч надо")
            val limited = next(103).text
            assertContains(limited, "Бюджет — до 2000 ₽")
            assertContains(limited, "С печатью в указанный бюджет по прайсу не укладываемся")
            assertContains(limited, "нет колец и сборки")
            val leaflets = person(104, "Ольга")
            input(104, leaflets, "Оформи новый заказ на 50 цветных листовок А5 с двух сторон по готовому макету.")
            val leafletDraft = next(104)
            assertContains(leafletDraft.text, "50 цветных листовок А5")
            assertContains(leafletDraft.text, "Печать с двух сторон")
            assertContains(leafletDraft.text, "Ориентировочная стоимость")
            assertTrue(modelCalls.isEmpty())
            tap(leafletDraft, leaflets, assertNotNull(Regex("ai:send:[A-Za-z0-9_-]+").find(leafletDraft.markup)).value)
            assertContains(next(104).text, "Оставьте контакт")
            input(104, leaflets, "leaflets@example.com")
            val leafletBranch = next(104)
            assertContains(leafletBranch.text, "Выберите точку выдачи")
            tap(leafletBranch, leaflets, "order:branch:delivery")
            assertContains(next(123).text, "Оценка для клиента")
            assertContains(next(104).text, "Менеджер проверит параметры")
            runtime.start(settings.copy(image = ModelSettings()), PriceCatalog.defaults())
            val newPolls = polls.get() + 3
            val pollingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (polls.get() < newPolls && System.nanoTime() < pollingDeadline) Thread.sleep(25)
            assertTrue(polls.get() >= newPolls, "New runtime failed to resume polling")
            input(99, client, "Сгенерируй картинку для постера")
            assertContains(next(99).text, "Генерация изображений сейчас недоступна")
            assertTrue(imageCalls.isEmpty())
        } finally {
            runtime.stop()
            server.stop(0)
        }
    }

    @Test
    fun mixedProseAndModelJsonProduceAWorkingQuoteAndNeverExposeThePayload() {
        val raw = """
            Посчитал для 100 штук, сравните ниже.
            {"pricing":{"options":[
              {"label":"Круглые 37 мм","lines":[{"type":"badge","code":"круглый37мм","quantity":"100"}]},
              {"label":"Квадратные 50×50 мм","lines":[{"type":"badge","code":"квадратный50×50мм","quantity":"100"}]}
            ]}}
        """.trimIndent()
        val reply = AiReply.read(raw)
        assertEquals(2, reply.options.size)
        assertEquals("", reply.text)
        val catalog = PriceCatalog.defaults()
        val lists = PriceListProvider(catalog.documents)
        val calculator = CalculatorService(lists, TextProvider("messages_ru.properties"))
        val prices = AiPricing(catalog, lists, calculator, emptyList())
        assertContains(prices.quote(reply.options[0].lines).text, "9000 ₽")
        assertContains(prices.quote(reply.options[1].lines).text, "15000 ₽")
        val malformed = AiReply.read("""Проверяю. {"pricing":{"options":[""")
        assertTrue(malformed.malformed)
        assertEquals("", malformed.text)
    }

    @Test
    fun responseParsingKeepsPlainTextAndRejectsAnIncompleteDraft() {
        val simple = AiReply.read("### Пример\n**Спасибо**!\n- `Визитки`\n- [Сайт](https://fp-azarin.com/)")
        assertEquals("Пример\nСпасибо!\n• Визитки\n• Сайт (https://fp-azarin.com/)", simple.text)
        val missing = AiReply.read("""{"reply":"Уточните тираж.","order":{"product":"листовки"}}""")
        assertNull(missing.order)
        assertEquals("Уточните тираж.", missing.text)
    }

    @Test
    fun imageRequestsRequireAnExplicitCreativeAction() {
        assertTrue(requestsDesign("Придумай логотип для кофейни"))
        assertTrue(requestsDesign("Сгенерь кота на луне"))
        assertTrue(requestsDesign("Можешь сгенерировать картинку для постера?"))
        assertTrue(requestsDesign("Можешь сгенерить картинку для постера?"))
        assertFalse(requestsDesign("Как сгенерировать картинку для печати?"))
        assertFalse(requestsDesign("Подскажите, сколько стоит нарисовать логотип?"))
        assertFalse(requestsDesign("Не надо рисовать, нужен только текст"))
        assertFalse(requestsDesign("Распечатайте этот логотип на футболке"))
    }

    @Test
    fun contactAndProfileValidation() {
        assertEquals("hello@example.com", orderContact("hello@example.com"))
        assertEquals("https://t.me/print_test", orderContact("https://t.me/print_test"))
        assertNull(orderContact("потом"))
        assertNull(orderContact("123"))
        assertNull(likelyName("Test999__"))
        assertEquals("Артём", likelyName("Артём"))
    }

    @Test
    fun sizeQuestionRequiresActualDimensions() {
        val question = FlowQuestion("Какой размер готового изделия в мм?")
        assertFalse(question.accepts("как ладонь 🙃"))
        assertFalse(question.accepts("0×10 мм"))
        assertTrue(question.accepts("105×148 мм"))
        assertTrue(question.accepts("А6"))
        assertTrue(question.accepts("Ø50 мм"))
        assertEquals(PrintDimensions(100.0, 150.0, null), parsePrintDimensions("10 15", defaultMillimetres = false))
    }

    private fun person(id: Long, name: String, bot: Boolean = false) = buildJsonObject {
        put("id", id); put("is_bot", bot); put("first_name", name)
    }

    private fun message(id: Long, chat: Long, user: JsonObject, text: String) = buildJsonObject {
        put("message_id", id)
        put("date", 1700000000)
        putJsonObject("chat") { put("id", chat); put("type", "private"); put("first_name", "Клиент") }
        put("from", user)
        put("text", text)
    }

    private fun parameters(body: String): Map<String, String> {
        if (body.startsWith("{")) return Json.parseToJsonElement(body).jsonObject.mapValues { (_, v) ->
            (v as? JsonPrimitive)?.content ?: v.toString()
        }
        if (body.startsWith("--")) return Regex("name=\"([^\"]+)\"\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([\\s\\S]*?)\\r\\n--")
            .findAll(body).associate { it.groupValues[1] to it.groupValues[2] }
        return body.split('&').filter { '=' in it }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }
    }
}
