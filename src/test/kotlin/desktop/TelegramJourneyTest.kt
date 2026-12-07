package com.azarin.typography.desktop

import com.azarin.typography.bot.ConsentTerms
import com.azarin.typography.bot.PrivacyConsent
import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.PanelStatusUpdate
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
        val polls = LinkedBlockingQueue<Pair<String, Map<String, String>>>()
        val message = """{"message_id":77,"date":1700000000,"chat":{"id":99,"type":"private","first_name":"Клиент"}}"""
        server.createContext("/") { exchange ->
            val rawBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val result = when (exchange.requestURI.path.substringAfterLast('/')) {
                "getMe" -> """{"id":12345,"is_bot":true,"first_name":"Панель","username":"typography_test_bot"}"""
                "getUpdates" -> {
                    polls.add(exchange.requestMethod to parameters(rawBody))
                    updates.poll(250, TimeUnit.MILLISECONDS)?.let { "[$it]" } ?: "[]"
                }
                "sendMessage", "editMessageText", "editMessageReplyMarkup" -> {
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
        val folder = Files.createTempDirectory("typography-telegram")
        val terms = writeTestPrivacy(folder)
        val runtime = BotRuntime(folder, "http://127.0.0.1:${server.address.port}/")
        val chat = """{"id":99,"type":"private","first_name":"Клиент"}"""
        val customer = """{"id":99,"is_bot":false,"first_name":"Клиент"}"""
        val flow = OrderFlow("Наклейки", listOf(FlowQuestion("Какой тираж?", QuestionType.NUMBER)))
        val settings = AppSettings(token = "bot12345:mock", operatorChat = 123, flows = listOf(flow),
            originalFaqs = false, advertisingEnabled = true)
        val price = CustomPriceItem("Печать на холсте", PriceUnit.SQUARE_METER, "1200,00")
        fun textUpdate(id: Int, text: String, entities: String = "[]") =
            """{"update_id":$id,"message":{"message_id":$id,"date":1700000000,"chat":$chat,"from":$customer,"text":"$text","entities":$entities}}"""
        fun buttonUpdate(id: Int, data: String, origin: String = message) =
            """{"update_id":$id,"callback_query":{"id":"$id","from":$customer,"message":$origin,"chat_instance":"test","data":"$data"}}"""
        fun nextText() = assertNotNull(sent.poll(5, TimeUnit.SECONDS)).getValue("text")
        fun nextTextContaining(fragment: String): String {
            repeat(6) {
                val value = assertNotNull(sent.poll(5, TimeUnit.SECONDS)).getValue("text")
                if (fragment in value) return value
            }
            fail("Не дождались сообщения с «$fragment»")
        }
        fun nextMarkup(): Map<String, String> = assertNotNull(sent.poll(5, TimeUnit.SECONDS))
        fun buttonOf(markup: Map<String, String>, prefix: String): String {
            val json = markup.getValue("reply_markup")
            return Regex("callback_data[^:]*:\\s*\"(${Regex.escape(prefix)}[^\"]*)\"")
                .find(json)?.groupValues?.get(1) ?: error("No consent action in the Telegram message.")
        }

        try {
            runtime.start(settings, PriceCatalog.defaults().withCustomItems(listOf(price)))
            assertEquals("@typography_test_bot", runtime.username)
            updates.add(textUpdate(90, "/privacy", """[{"type":"bot_command","offset":0,"length":8}]"""))
            assertContains(nextText(), terms.policyUrl)
            updates.add(textUpdate(91, "private@example.test"))
            assertEquals(PrivacyConsent.DATA_NOTICE, nextText())
            assertTrue(runtime.chats.clients().isEmpty())
            assertTrue(runtime.users.getAllUserIds().isEmpty())
            val consentMessage = message // Callback includes the chat and message ID without echoing the original text.
            updates.add(buttonUpdate(92, PrivacyConsent.DECLINE, consentMessage))
            updates.add(buttonUpdate(93, PrivacyConsent.ACCEPT + "obsolete", consentMessage))
            val consentPrompt = nextMarkup()
            assertEquals(PrivacyConsent.DATA_NOTICE, consentPrompt["text"])
            assertFalse(PrivacyConsent(runtime.database, "12345", terms).accepted(99))
            updates.add(buttonUpdate(94, buttonOf(consentPrompt, PrivacyConsent.DATA), consentMessage))
            assertContains(nextText(), "Азарин")
            assertTrue(PrivacyConsent(runtime.database, "12345", terms).accepted(99))
            updates.add(textUpdate(101, "/start", """[{"type":"bot_command","offset":0,"length":6}]"""))
            assertContains(nextText(), "Азарин")
            updates.add(buttonUpdate(102, "flow:menu"))
            assertContains(nextText(), "Выберите услугу")
            updates.add(buttonUpdate(103, "flow:open:${flow.id}"))
            assertContains(nextText(), "Какой тираж?")
            runtime.stop()
            runtime.start(settings, PriceCatalog.defaults().withCustomItems(listOf(price)))
            updates.add(textUpdate(104, "100"))
            assertContains(nextText(), "Проверьте заявку")
            updates.add(buttonUpdate(105, "flow:send"))
            assertContains(nextText(), "Оставьте контакт")
            updates.add(textUpdate(106, "/orders", """[{"type":"bot_command","offset":0,"length":7}]"""))
            assertContains(nextText(), "заказов")
            updates.add(buttonUpdate(206, "flow:open:${flow.id}"))
            assertContains(nextText(), "Какой тираж?")
            updates.add(textUpdate(207, "100"))
            assertContains(nextText(), "Проверьте заявку")
            updates.add(buttonUpdate(208, "flow:send"))
            assertContains(nextText(), "Оставьте контакт")
            updates.add(textUpdate(209, "client@example.com"))
            assertContains(nextText(), "Выберите точку выдачи")
            updates.add(buttonUpdate(260, "order:branch:krylova"))
            val order = assertNotNull(sent.poll(5, TimeUnit.SECONDS))
            assertEquals("123", order["chat_id"])
            assertContains(order.getValue("text"), "Наклейки")
            assertContains(order.getValue("text"), "100")
            assertContains(order.getValue("text"), "client@example.com")
            assertContains(order.getValue("text"), "Точка выдачи: Крылова, 38")
            assertContains(nextTextContaining("Заявка у менеджера"), "Заявка у менеджера")
            assertEquals(1L, runtime.metrics[Metric.ORDERS])
            runtime.sendPanelReply(99, "Ответ через панель")
            assertContains(nextText(), "Ответ через панель")
            assertEquals(1, runtime.panelOrders(settings.token).size)

            updates.add(buttonUpdate(210, "support:leave"))
            assertContains(nextText(), "завершил диалог")
            assertContains(nextText(), "Диалог завершён")
            updates.add(buttonUpdate(211, "price:list:0"))
            assertContains(nextText(), "Выберите позицию")
            updates.add(buttonUpdate(212, "price:item:${price.id}:0"))
            assertContains(nextText(), "Какая площадь")
            updates.add(textUpdate(213, "1,5"))
            assertContains(nextText(), "1800,00 ₽")
            updates.add(buttonUpdate(214, "price:order:${price.id}"))
            assertContains(nextText(), "Оставьте контакт")
            updates.add(textUpdate(215, "@client_test"))
            assertContains(nextText(), "Выберите точку выдачи")
            updates.add(buttonUpdate(261, "order:branch:delivery"))
            assertContains(nextTextContaining("Новая заявка по прайсу"), "Новая заявка по прайсу")
            assertContains(nextText(), "Ориентировочная стоимость заказа: 1800 ₽")
            assertContains(nextText(), "Заявка у менеджера")

            updates.add(buttonUpdate(216, "support:leave"))
            assertContains(nextText(), "завершил диалог")
            assertContains(nextText(), "Диалог завершён")
            var update = 217
            for (material in listOf("pet_0.5mm", "abs_3mm", "plastic_2layer_gold_silver_1.5mm")) {
                updates.add(buttonUpdate(update++, "calculate_order"))
                assertContains(nextText(), "что именно")
                updates.add(buttonUpdate(update++, "calc_pt_cutting"))
                assertContains(nextText(), "группы материалов")
                updates.add(buttonUpdate(update++, "calc_mat_cat_plastic"))
                assertContains(nextText(), "материал и его толщину")
                updates.add(buttonUpdate(update++, "calc_material_$material"))
                assertContains(nextText(), "введите размеры")
                updates.add(textUpdate(update++, "200×200 мм"))
                assertContains(nextText(), "количество штук")
                updates.add(textUpdate(update++, "100"))
                assertContains(nextText(), "Итоговая стоимость")
            }
            for (finished in listOf(true, false)) {
                updates.add(buttonUpdate(update++, "calculate_order"))
                assertContains(nextText(), "что именно")
                updates.add(buttonUpdate(update++, "calc_pt_digital_printing"))
                val paper = buttonOf(nextMarkup(), "calc_paper_type_")
                updates.add(buttonUpdate(update++, paper))
                assertContains(nextMarkup().getValue("reply_markup"), "calc_print_sides_1")
                updates.add(buttonUpdate(update++, "calc_print_sides_1"))
                val format = nextMarkup()
                assertContains(format.getValue("text"), "формат готового изделия")
                updates.add(if (finished) textUpdate(update++, "А6") else buttonUpdate(update++, buttonOf(format, "calc:sra3")))
                assertContains(nextText(), if (finished) "готовых изделий в штуках" else "печатных листов SRA3")
                updates.add(textUpdate(update++, if (finished) "400" else "50"))
                val result = nextText()
                assertContains(result, "50 листов")
                if (finished) assertContains(result, "400 изделий")
                else assertFalse(result.contains("Раскладка"))
            }

            val group = """{"id":-1001234567890,"type":"supergroup","title":"Приёмная"}"""
            updates.add(textUpdate(update, "/chatid@typography_test_bot").replace(chat, group))
            assertContains(nextText(), "-1001234567890")
            assertEquals(-1001234567890L, runtime.detectedChat?.id)
            assertTrue(polls.any { (method, query) -> method == "POST" && query["offset"] == update.toString() })

            assertEquals(99L, runtime.chats.clients().single().chatId)
            val history = runtime.chats.read(99, 300).first
            assertTrue(history.any { it.author == ChatAuthor.OPERATOR && it.text == "Ответ через панель" })
            assertTrue(history.any { it.author == ChatAuthor.CLIENT && it.text == "1,5" })
            assertTrue(history.any { it.author == ChatAuthor.BOT && it.text.contains("1800,00 ₽") })

            val gate = PrivacyConsent(runtime.database, "12345", terms)
            updates.add(buttonUpdate(++update, "menu:settings"))
            assertEquals(PrivacyConsent.VIEW, buttonOf(nextMarkup(), PrivacyConsent.VIEW))
            updates.add(buttonUpdate(++update, PrivacyConsent.VIEW))
            assertContains(nextText(), "Согласие на обработку данных действует")
            updates.add(buttonUpdate(++update, PrivacyConsent.WITHDRAW_ASK))
            val withdrawal = buttonOf(nextMarkup(), PrivacyConsent.WITHDRAW)
            updates.add(buttonUpdate(++update, withdrawal))
            assertContains(nextText(), "Согласие отозвано")
            assertFalse(gate.accepted(99))
            updates.add(textUpdate(++update, "/unknown"))
            val renewed = buttonOf(nextMarkup(), PrivacyConsent.DATA)
            assertNotEquals(PrivacyConsent.ACCEPT + terms.fingerprint, renewed)
            updates.add(buttonUpdate(++update, renewed, consentMessage))
            assertContains(nextText(), "Азарин")
            assertTrue(gate.accepted(99))
            val adGate = PrivacyConsent(runtime.database, PrivacyConsent.advertisingScope("12345"), null, advertising = true)
            adGate.saveTerms(ConsentTerms("ad-1", terms.policyUrl, "Отдельное согласие на рекламу",
                "https://example.test/advertising"))
            assertTrue(adGate.activeRecipients().isEmpty())
            // A second customer accepted the privacy terms, but not advertising.
            assertTrue(gate.accept(98, PrivacyConsent.ACCEPT + terms.fingerprint, terms.displayedText))
            // The first screen presents separate actions and one unambiguous link for each consent.
            assertTrue(gate.withdraw(99, null))
            updates.add(textUpdate(++update, "/start"))
            val adPrompt = nextMarkup()
            assertContains(adPrompt.getValue("text"), PrivacyConsent.DATA_NOTICE)
            assertContains(adPrompt.getValue("reply_markup"), "Читать согласие")
            assertContains(adPrompt.getValue("reply_markup"), "Условия рассылки")
            assertContains(adPrompt.getValue("reply_markup"), "Только обработка данных")
            assertContains(adPrompt.getValue("reply_markup"), "Согласен на данные и рекламу")
            assertContains(adPrompt.getValue("reply_markup"), "https://example.test/advertising")
            val optIn = buttonOf(adPrompt, PrivacyConsent.BOTH)
            updates.add(buttonUpdate(++update, optIn).replace(customer, customer.replace("\"id\":99", "\"id\":97")))
            updates.add(buttonUpdate(++update, optIn, consentMessage))
            assertContains(nextText(), "Азарин")
            assertEquals(adPrompt.getValue("text"), adGate.receipts().single().second.prompt)
            assertFalse(adGate.accepted(98))
            assertFalse(adGate.accepted(97))
            val manager = """{"id":123,"type":"private","first_name":"Администратор"}"""
            val author = """{"id":123,"is_bot":false,"first_name":"Администратор"}"""
            updates.add(textUpdate(++update, "/news_message Синтетический тест", """[{"type":"bot_command","offset":0,"length":13}]""")
                .replace(chat, manager).replace(customer, author))
            val preview = nextMarkup()
            assertContains(preview.getValue("text"), "Сейчас согласий: 1")
            val authMessage = message.replace(chat, manager)
            updates.add(buttonUpdate(++update, buttonOf(preview, "news:send:"), authMessage).replace(customer, author))
            val received = nextMarkup()
            assertEquals("99", received["chat_id"])
            assertContains(received.getValue("text"), "Синтетический тест")
            assertContains(nextText(), "Доставлено: 1")
            updates.add(textUpdate(++update, "/unsubscribe", """[{"type":"bot_command","offset":0,"length":12}]"""))
            assertContains(nextText(), "Вы отписались")
            assertTrue(adGate.activeRecipients().isEmpty())
            assertTrue(gate.accepted(99))
            gate.renewForAll()
            updates.add(buttonUpdate(++update, renewed, consentMessage))
            val allReset = buttonOf(nextMarkup(), PrivacyConsent.DATA)
            assertNotEquals(renewed, allReset)
            assertFalse(gate.accepted(99))
            assertEquals(4, gate.receipts().size)

            val book = assertNotNull(runtime.panelBook(settings.token))
            val noQuote = book.allOrders().single { it.communicatedEstimate == null }
            val priced = book.allOrders().single { it.communicatedEstimate == "1800" }
            fun command(order: com.azarin.typography.bot.WorkOrder, to: OrderStatus) =
                PanelStatusUpdate(book.scope, order.number, order.updatedAt, order.status, to)
            assertFailsWith<OperationMessage> { runtime.changePanelOrderStatus(command(noQuote, OrderStatus.IN_WORK)) }
            assertFailsWith<OperationMessage> {
                runtime.changePanelOrderStatus(command(priced, OrderStatus.IN_WORK).copy(scope = "another-bot"))
            }
            assertFailsWith<OperationMessage> { runtime.changePanelOrderStatus(command(priced, OrderStatus.READY)) }
            assertTrue(sent.isEmpty())
            assertContains(runtime.changePanelOrderStatus(command(noQuote, OrderStatus.CANCELLED)), "Клиент уведомлён")
            assertContains(nextText(), "обновлён из панели")
            assertContains(nextText(), "Статус: Отменён")

            val start = command(priced, OrderStatus.IN_WORK)
            assertContains(runtime.changePanelOrderStatus(start), "В работе")
            assertContains(nextText(), "обновлён из панели")
            assertTrue(sent.isEmpty(), "Служебный статус не отправляется клиенту")
            assertFailsWith<OperationMessage> { runtime.changePanelOrderStatus(start) }
            for (status in listOf(OrderStatus.CONFIRMED, OrderStatus.PRODUCTION, OrderStatus.READY)) {
                val current = assertNotNull(book.get(priced.number))
                assertContains(runtime.changePanelOrderStatus(command(current, status)), "Клиент уведомлён")
                assertContains(nextText(), "обновлён из панели")
                val notice = nextText()
                assertContains(notice, "Статус: ${status.label}")
                if (status == OrderStatus.READY) assertContains(notice, "Адрес и время выдачи")
            }
            val updated = assertNotNull(book.get(priced.number))
            assertEquals(OrderStatus.READY, updated.status)
            assertEquals(priced.owner, updated.owner)
            assertTrue(runtime.chats.read(99, 300).first.any { it.orderNumber == priced.number && it.text.contains("Готов к выдаче") })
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
