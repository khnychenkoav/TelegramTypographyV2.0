package com.azarin.typography.desktop

import com.azarin.typography.bot.AiReply
import com.azarin.typography.bot.AiPricing
import com.azarin.typography.bot.AiLookup
import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.OrderStatus
import java.nio.file.Files
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.utils.TextProvider
import com.azarin.typography.services.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CloudPrivacyTest {
    private class Probe(private val answer: suspend () -> String = { "Можно использовать мелованную бумагу." }) : LlmService {
        data class Call(val system: String, val history: List<Pair<String, String>>, val message: String)
        val calls = mutableListOf<Call>()
        override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                                 newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String {
            calls.add(Call(systemPrompt, history, newUserPrompt))
            return answer()
        }
        override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null
    }

    private fun clearJudge() = LocalPrivacyJudge(Probe { "NO" })

    private fun stack(
        cloud: LlmService, fallback: LlmService?, enabled: Boolean,
        waitMs: Long = 30_000L, judge: LocalPrivacyJudge = clearJudge(),
        redact: (String) -> String? = { it }, spans: (String) -> Boolean? = { false },
        decision: suspend (String) -> Boolean = { true }
    ) = ProtectedCloudText(cloud, fallback, enabled, waitMs, judge, redact, spans, decision)

    private val quote = "Рассчитай 250 двусторонних листовок A6 на мелованной бумаге 250 г/м²."

    @Test
    fun cloudOnlyReceivesKnownPrintFieldsAndPriceIsComputedLocally() = runBlocking {
        val cloud = Probe()
        val fallback = Probe()
        val gateway = stack(cloud, fallback, enabled = true, judge = clearJudge())
        val junk = " Иван Петров +7 (901) 123-45-67 ip@example.test @my_chat https://example.test/secret.pdf"
        val response = gateway.generate("Заказ AZ-00645, клиент Петров, private.pdf", listOf("private slot" to "my phone"),
            quote + junk, allowCloud = true) {}
        val call = cloud.calls.single()
        for (marker in listOf("Петров", "AZ-00645", "private", "my_chat", "example.test", "123-45-67", "phone"))
            assertFalse("${call.system}${call.message}".contains(marker))
        assertTrue(call.history.isEmpty())
        assertContains(call.message, "\"формат\":\"A6\"")
        assertFalse(call.message.contains("\"тираж\":"))
        assertFalse(call.message.contains("250"))
        assertContains(call.message, "\"сторон\":2")
        val item = assertNotNull(AiReply.read(response).pricing).single()
        assertEquals("digital_printing", item.type)
        assertEquals("мелованная_200-300г", item.code)
        assertEquals("250", item.quantity)
        assertEquals(2, item.sides)
        val catalog = PriceCatalog.defaults()
        val prices = PriceListProvider(catalog.documents)
        val totals = AiPricing(catalog, prices, CalculatorService(prices, TextProvider("messages_ru.properties")), emptyList())
            .quote(listOf(item))
        assertTrue(totals.calculated)
        val amount = assertNotNull(totals.completeAmount)
        assertEquals(4000.0, amount.replace(',', '.').toDouble())
        assertTrue(fallback.calls.isEmpty())
    }

    @Test
    fun cloudAnswersConsultationsWithoutQuoteOrRawCustomerText() = runBlocking {
        val cloud = Probe { "Для печати обычно подходит PDF с вылетами." }
        val fallback = Probe { "локальный ответ" }
        val service = stack(cloud, fallback, enabled = true, judge = clearJudge())
        val cases = listOf(
            "Какие услуги вы оказываете?" to "общий вопрос об услугах типографии",
            "Как оформить заказ?" to "общий вопрос об услугах типографии",
            "Как подготовить PDF и сделать вылеты?" to "вылеты под обрез",
            "Что выбрать: матовую или глянцевую бумагу?" to "сравнить и объяснить выбор",
            "Чем отличается цифровая печать от офсетной?" to "цифровая печать",
            "А можно ламинацию?" to "ламинация",
            "Чем отличаются листовки от буклетов?" to "буклеты"
        )
        for ((request, expected) in cases) {
            val result = service.generate("customer-name-001", listOf("private.pdf" to "earlier reply"),
                "$request Мария Иванова; телефон: +7 901 234 56 78; @maria_chat", true) {}
            assertEquals("Для печати обычно подходит PDF с вылетами.", AiReply.read(result).text, request)
            assertNull(AiReply.read(result).pricing)
            val call = cloud.calls.last()
            assertContains(call.message, expected, message = request)
            for (secret in listOf("Мария", "Иванова", "maria_chat", "234", "customer-name", "private.pdf"))
                assertFalse((call.system + call.message).contains(secret), request)
            assertTrue(call.history.isEmpty())
        }
        assertEquals(cases.size, cloud.calls.size)
        assertTrue(fallback.calls.isEmpty())
        for (request in listOf("Где вы находитесь? Хочу ламинацию", "Покажите мой заказ с буклетами",
            "Когда будет готов мой тираж? Листовки A6", "Как меня зовут? Посмотри в переписке.")) {
            assertEquals("локальный ответ", service.generate("only local", emptyList(), request, true) {})
        }
        assertEquals(cases.size, cloud.calls.size)
    }

    @Test
    fun cloudHandlesPublicQuestionsOutsideTheFixedTopics() = runBlocking {
        val cloud = Probe { "При сгибе биговка уменьшает риск трещин на покрытии." }
        val model = stack(cloud, null, enabled = true, judge = clearJudge())
        val answer = model.generate("private notes", emptyList(),
            "Биговка перед сгибом или после, почему трещины? Клиент: Елена Гончарова; компания: Бумага; @secret_name",
            true, knownPrivate = listOf("Бумага")) {}
        assertContains(AiReply.read(answer).text, "трещин")
        val wire = cloud.calls.single().message
        assertContains(wire, "биговка")
        assertContains(wire, "трещины")
        for (marker in listOf("бумага", "гончарова", "елена", "secret_name"))
            assertFalse(wire.contains(marker), wire)
    }

    @Test
    fun oneOwnedOrderUsesLocalLookupAndOnlyAnonymousFieldsGoOut() = runBlocking {
        val dir = Files.createTempDirectory("cloud-order-lookup")
        val archive = ChatArchive(dir.resolve("chats"))
        val book = OrderBook(dir.resolve("orders-mock.json"))
        val lookup = AiLookup(archive, book)
        fun record(owner: Long, key: String, title: String): Long = book.reserve(owner, "private dialog", key, true,
            title, "Идея: частный макет для Ивана Петрова", "petrov@example.test", "tg_private_image").number.also {
                book.markDelivered(it)
            }
        val own = record(981, "mine", "Буклеты для Ивана Петрова")
        val other = record(982, "theirs", "Наклейки")
        assertNull(lookup.orderForCloud(981, other, own, null))
        assertNull(lookup.orderForCloud(981, null, other, null))
        val selected = assertNotNull(lookup.orderForCloud(981, own, null, null)).copy(
            status = OrderStatus.READY, pickupAddress = "ул. Примерная 15", pickupTime = "26.12.2026 15:10",
            communicatedEstimate = "98765", note = "Для сотрудника Марии: не публиковать")
        val question = assertNotNull(CloudRequestFilter.forOrder(
            "Когда можно забрать мой заказ ${selected.code}? Иван Петров +7 901 234 56 78", selected))
        val cloud = Probe { "Уточнить условия выдачи можно у менеджера." }
        val service = stack(cloud, null, enabled = true, judge = clearJudge())
        assertEquals("Уточнить условия выдачи можно у менеджера.", service.answerOrder(question) {})
        val call = cloud.calls.single()
        assertTrue(call.history.isEmpty())
        assertContains(call.message, "Готов к выдаче")
        assertContains(call.message, "буклеты")
        for (marker in listOf(selected.code, "981", "98765", "petrov", "Иван", "Мария", "tg_private",
            "Примерная", "15:10", "26.12.2026"))
            assertFalse(call.message.contains(marker), call.message)
        assertNull(CloudRequestFilter.forOrder("Измените адрес доставки моего заказа", selected))
        assertNull(CloudRequestFilter.forOrder("Уточните статус заказа", selected.copy(status = OrderStatus.PENDING)))
        assertNull(stack(Probe { "Заказ уже оплачен. Пишите @person" }, null, enabled = true, judge = clearJudge()).answerOrder(question) {})
        assertNull(stack(Probe { delay(1_000); "готово" }, null, enabled = true, waitMs = 10, judge = clearJudge()).answerOrder(question) {})
    }

    @Test
    fun unknownScopeAndDifferentPaperNeverReachCloud() = runBlocking {
        val cloud = Probe()
        val local = Probe { "локальный ответ" }
        val gateway = stack(cloud, local, enabled = true, judge = clearJudge())
        for (request in listOf(
            "Сколько стоит мой заказ AZ-154? Рассчитай листовки.",
            quote.replace("250 г/м²", "150 г/м²"),
            quote.replace("250 г/м²", "150 г/м² или 250 г/м²"),
            "Как меня зовут? Посмотри в переписке."
        )) assertEquals("локальный ответ", gateway.generate("archive", emptyList(), request, true) {})
        assertEquals("локальный ответ", gateway.generateWithHistory("second pass with local data", emptyList(), quote))
        assertTrue(cloud.calls.isEmpty())
        assertEquals(5, local.calls.size)
        assertFailsWith<CloudPrivacyBlocked> {
            stack(cloud, null, enabled = true, judge = clearJudge()).generate("system", emptyList(), "личный запрос", true) {}
        }
        assertTrue(cloud.calls.isEmpty())
    }

    @Test
    fun verifierSeesTheExactOutgoingJsonAndOnlyItsSingleNoPermitsSending() = runBlocking {
        val cloud = Probe()
        val local = Probe { "только локально" }
        val checker = Probe { "NO" }
        val secret = "ФИО: Контрольная Строка;"
        val safeText = "Как биговка влияет на трещины? Ира Контрольная @tg_private https://example.test/secret"
        val gateway = stack(cloud, local, enabled = true, judge = LocalPrivacyJudge(checker))
        gateway.generate("личные сведения", listOf("private_name" to "earlier"), safeText, true) {}
        val candidate = checker.calls.single()
        assertTrue(candidate.history.isEmpty())
        assertFalse(candidate.message.contains("private") || candidate.message.contains("Контрольная"))
        assertEquals(candidate.message, cloud.calls.single().message)

        val negative = listOf<LlmService?>(null, Probe { "YES" }, Probe { "сомневаюсь" }, Probe { "" },
            Probe { "NO." }, Probe { "<think>NO</think>" }, Probe { "NO, not sure" },
            Probe { error("отказ локального процесса") }, Probe { delay(1000); "NO" })
        val order = CloudOrderQuestion("""{"задача":"пояснить текущую стадию заказа","стадия":"В производстве"}""")
        for (verifier in negative) {
            val client = Probe()
            val guarded = stack(client, local, enabled = true, judge = LocalPrivacyJudge(verifier, 20))
            assertEquals("только локально", guarded.generate("private", emptyList(), safeText, true) {})
            assertNull(guarded.answerOrder(order) {})
            assertTrue(client.calls.isEmpty())
        }
        assertEquals("только локально", gateway.generate("private", emptyList(), secret, true) {})
        assertEquals(1, cloud.calls.size)
    }

    @Test
    fun layeredRedactionRemovesObfuscatedContactsAndAddressWords() {
        val safe = assertNotNull(CloudRequestFilter.compile(
            "Почему биговка вызывает трещины? бумагa at test dot com; ул. Картон, 10; карта: 1234 5678 9012 3456; бумага собака example точка test; vk.com/id10564329"))
        for (marker in listOf("картон", "бумага", "1234", "test", "example", "бумагa", "10564329"))
            assertFalse(safe.publicText.contains(marker), safe.publicText)
        assertContains(safe.publicText, "биговка")
    }

    @Test
    fun triesToRemoveSecretsBeforeFallingBackAndRequiresAllThreeLayers() = runBlocking {
        val cloud = Probe()
        val local = Probe { "только локально" }
        val checked = mutableListOf<String>()
        val redacted = mutableListOf<String>()
        val verifier = Probe { "NO" }
        val service = stack(cloud, local, true, judge = LocalPrivacyJudge(verifier),
            redact = { input -> redacted.add(input); input.replace("алина", " ") },
            spans = { input -> checked.add(input); false },
            decision = { input -> checked.add(input); true })
        val result = service.generate("system", emptyList(),
            "ФИО: Иван Смирнов; СНИЛС 123-456-789 00; Как биговка влияет на трещины? алина", true) {}
        assertContains(AiReply.read(result).text, "бумагу")
        assertContains(redacted.single(), "биговка")
        for (marker in listOf("смирнов", "789", "снилс")) assertFalse(marker in redacted.single(), redacted.single())
        val wire = cloud.calls.single().message
        assertTrue(listOf(verifier.calls.single().message, checked[0], checked[1]).all { it == wire })
        assertFalse("алина" in wire)
        assertTrue(local.calls.isEmpty())

        for (denied in listOf(
            stack(cloud, local, true, redact = { null }),
            stack(cloud, local, true, spans = { true }),
            stack(cloud, local, true, spans = { null }),
            stack(cloud, local, true, decision = { false }),
            stack(cloud, local, true, decision = { error("local runtime unavailable") })
        )) assertEquals("только локально", denied.generate("system", emptyList(), "Как биговка влияет на трещины?", true) {})
        assertEquals(1, cloud.calls.size)
    }

    @Test
    fun afterAVetoOnlyAStrictlyReducedQuestionCanBeTriedAgain() = runBlocking {
        val cloud = Probe()
        val checks = mutableListOf<String>()
        val gate = stack(cloud, null, true, decision = { input -> checks.add(input); "\"вопрос\"" !in input })
        val result = gate.generate("system", emptyList(),
            "Как подготовить PDF и сделать вылеты? Контакт: Иван Петров; СНИЛС 123-456-789 00", true) {}
        assertContains(AiReply.read(result).text, "бумагу")
        assertContains(checks[0], "\"вопрос\"")
        assertContains(checks[1], "\"темы\"")
        assertFalse("вопрос" in cloud.calls.single().message)
        assertEquals(checks[1], cloud.calls.single().message)
        val localPrice = stack(cloud, null, true, decision = { false })
            .generate("system", emptyList(), quote, true) {}
        assertNotNull(AiReply.read(localPrice).pricing)
        assertEquals(1, cloud.calls.size)
    }

    @Test
    fun independentSchemaBlocksUnexpectedFieldsEvenIfLocalModelWouldAllow() = runBlocking {
        val cloud = Probe()
        val checker = Probe { "NO" }
        val service = stack(cloud, null, enabled = true, judge = LocalPrivacyJudge(checker))
        for (candidate in listOf(
            """{"задача":"пояснить текущую стадию заказа","стадия":"В производстве","client_id":42}""",
            """{"задача":"пояснить текущую стадию заказа","стадия":"Анна Смирнова"}""",
            """{"задача":"пояснить текущую стадию заказа","стадия":"В производстве","вопрос":"статус Аnnа"}""",
            """{"задача":"пояснить текущую стадию заказа","стадия":"В производстве","стадия":"Готов к выдаче"}"""
        )) assertNull(service.answerOrder(CloudOrderQuestion(candidate)) {})
        assertTrue(checker.calls.isEmpty())
        assertTrue(cloud.calls.isEmpty())
        val valid = CloudOrderQuestion("""{"задача":"пояснить текущую стадию заказа","стадия":"В производстве"}""")
        assertNotNull(service.answerOrder(valid) {})
        assertEquals(valid.publicText, checker.calls.single().message)
        assertEquals(valid.publicText, cloud.calls.single().message)
    }

    @Test
    fun timeoutAndUnsafeOutputFallBackOnlyWhenEnabled() = runBlocking {
        val local = Probe { "локальный ответ" }
        val slow = Probe { delay(10_000); "готово" }
        val wrong = Probe { "{\"preferred_name\":\"Иван\",\"reply\":\"120 руб.\"}" }
        for (probe in listOf(slow, wrong)) {
            val service = stack(probe, local, enabled = true, waitMs = 50, judge = clearJudge())
            assertEquals("локальный ответ", service.generate("system", emptyList(), quote, true) {})
        }
        assertEquals(2, local.calls.size)
        assertFailsWith<IllegalStateException> {
            stack(wrong, null, enabled = true, judge = clearJudge()).generate("system", emptyList(), quote, true) {}
        }
        val disabled = Probe()
        assertFailsWith<CloudPrivacyBlocked> {
            stack(disabled, null, enabled = false).generate("system", emptyList(), quote, true) {}
        }
        assertTrue(disabled.calls.isEmpty())
    }
}
