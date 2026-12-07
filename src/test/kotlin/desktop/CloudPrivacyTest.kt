package com.azarin.typography.desktop

import com.azarin.typography.bot.AiReply
import com.azarin.typography.bot.AiPricing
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

    private val quote = "Рассчитай 250 двусторонних листовок A6 на мелованной бумаге 250 г/м²."

    @Test
    fun cloudOnlyReceivesKnownPrintFieldsAndPriceIsComputedLocally() = runBlocking {
        val cloud = Probe()
        val fallback = Probe()
        val gateway = ProtectedCloudText(cloud, fallback, enabled = true)
        val junk = " Иван Петров +7 (901) 123-45-67 ip@example.test @my_chat https://example.test/secret.pdf"
        val response = gateway.generate("Заказ AZ-00645, клиент Петров, private.pdf", listOf("private slot" to "my phone"),
            quote + junk, allowCloud = true) {}
        val call = cloud.calls.single()
        for (marker in listOf("Петров", "AZ-00645", "private", "my_chat", "example.test", "123-45-67", "phone"))
            assertFalse("${call.system}${call.message}".contains(marker))
        assertTrue(call.history.isEmpty())
        assertContains(call.message, "\"формат\":\"A6\"")
        assertContains(call.message, "\"тираж\":250")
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
        val service = ProtectedCloudText(cloud, fallback, enabled = true)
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
    fun unknownScopeAndDifferentPaperNeverReachCloud() = runBlocking {
        val cloud = Probe()
        val local = Probe { "локальный ответ" }
        val gateway = ProtectedCloudText(cloud, local, enabled = true)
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
            ProtectedCloudText(cloud, null, enabled = true).generate("system", emptyList(), "личный запрос", true) {}
        }
        assertTrue(cloud.calls.isEmpty())
    }

    @Test
    fun timeoutAndUnsafeOutputFallBackOnlyWhenEnabled() = runBlocking {
        val local = Probe { "локальный ответ" }
        val slow = Probe { delay(10_000); "готово" }
        val wrong = Probe { "{\"preferred_name\":\"Иван\",\"reply\":\"120 руб.\"}" }
        for (probe in listOf(slow, wrong)) {
            val service = ProtectedCloudText(probe, local, enabled = true, waitMs = 50)
            assertEquals("локальный ответ", service.generate("system", emptyList(), quote, true) {})
        }
        assertEquals(2, local.calls.size)
        assertFailsWith<IllegalStateException> {
            ProtectedCloudText(wrong, null, enabled = true).generate("system", emptyList(), quote, true) {}
        }
        val disabled = Probe()
        assertFailsWith<CloudPrivacyBlocked> {
            ProtectedCloudText(disabled, null, enabled = false).generate("system", emptyList(), quote, true) {}
        }
        assertTrue(disabled.calls.isEmpty())
    }
}
