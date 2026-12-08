package com.azarin.typography.desktop

import com.azarin.typography.bot.AiReply
import com.azarin.typography.services.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CloudPrivacyTest {
    private class Probe(private val answer: suspend () -> String = { """{"reply":"Проверено."}""" }) : LlmService {
        data class Call(val system: String, val history: List<Pair<String, String>>, val message: String)
        val calls = mutableListOf<Call>()
        val images = mutableListOf<String>()
        override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                                 newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String {
            calls.add(Call(systemPrompt, history, newUserPrompt))
            return answer()
        }
        override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? {
            images.add(prompt)
            return byteArrayOf(1)
        }
    }

    private val quote = "Рассчитай 250 двусторонних листовок A6 на мелованной бумаге 250 г/м²."

    @Test
    fun keepsHistoryAndComplexWorkWhileMaskingPersonalData(): Unit = runBlocking {
        val cloud = Probe { """{"reply":"Подготовил черновик.","order":{"product":"листовки","quantity":"250 шт.","details":"A6, две стороны"}}""" }
        val fallback = Probe()
        val gateway = MaskedCloudText(cloud, fallback, enabled = true, redact = { it })
        val history = listOf(
            "Сколько стоят листовки? Меня зовут Иван Петров, телефон +7 901 123-45-67" to
                "Уточните, пожалуйста, тираж и формат. Заказ AZ-000645."
        )
        val request = "$quote Клиент: Мария Иванова, @maria_chat, maria@example.test, https://example.test/secret.pdf"
        val answer = gateway.generate("SDK_RULES_AZ-000001", history, request, allowCloud = true,
            knownPrivate = listOf("Мария Иванова")) {}

        val call = cloud.calls.single()
        assertEquals("SDK_RULES_AZ-000001", call.system)
        assertEquals(1, call.history.size)
        val wire = call.history.joinToString("\n") { it.first + "\n" + it.second } + "\n" + call.message
        for (marker in listOf("Иван", "Петров", "Мария", "Иванова", "maria", "example.test", "AZ-000645", "901", "123-45-67"))
            assertFalse(wire.contains(marker, ignoreCase = true), "$marker остался в $wire")
        assertContains(call.message, "250")
        assertContains(call.message, "A6")
        assertContains(call.message, "двусторонних")
        assertContains(call.message, "мелованной")
        val draft = assertNotNull(AiReply.read(answer).order)
        assertEquals("листовки", draft.product)
        assertTrue(fallback.calls.isEmpty())
    }

    @Test
    fun systemRulesAndPriceListAreNeverMasked(): Unit = runBlocking {
        val cloud = Probe()
        val gateway = MaskedCloudText(cloud, null, enabled = true)
        val rules = "Формат расчёта: {\"pricing\":{\"lines\":[{\"type\":\"digital_printing\",\"code\":\"мелованная_200-300г\"}]}}. Пример номера: AZ-000001."
        gateway.generate(rules, emptyList(), "Сколько стоит ламинация?", true) {}
        assertEquals(rules, cloud.calls.single().system)
    }

    @Test
    fun imagePromptKeepsCreativeBriefAndDropsContacts(): Unit = runBlocking {
        val cloud = Probe()
        val image = RedactingCloudImage(cloud)
        image.generateImage("Логотип для автосервиса «Турбо»: принт со львом и гаечным ключом. Заказчик: Иван Петров, +7 901 123-45-67, ivan@example.test") {}
        val prompt = cloud.images.single()
        assertContains(prompt, "Логотип для автосервиса")
        assertContains(prompt, "принт со львом")
        for (marker in listOf("Иван", "Петров", "901", "123-45-67", "example.test"))
            assertFalse(prompt.contains(marker, ignoreCase = true), prompt)
    }

    @Test
    fun masksObfuscatedContactsAndIdentifiersWithoutTouchingPrintParameters() {
        val masked = PersonalDataMasker.mask(
            "Почему биговка вызывает трещины на 250 г/м²? " +
                "бумагa at test dot com; ул. Картонная, д. 10; карта: 1234 5678 9012 3456; " +
                "бумага собака example точка test; vk.com/id10564329; СНИЛС 112-233-445 95; " +
                "customer: Judith Thornbright; Shipping: 17 Secretwood Lane, Apt 720"
        )
        for (marker in listOf("картон", "1234", "test", "example", "10564329", "112", "445",
            "Judith", "Thornbright", "Secretwood", "720"))
            assertFalse(masked.contains(marker, ignoreCase = true), "$marker остался в $masked")
        assertContains(masked, "биговка")
        assertContains(masked, "250")
        assertContains(masked, "трещины")
    }

    @Test
    fun allowsDraftsBudgetsAndOrderEdits(): Unit = runBlocking {
        val cloud = Probe { """{"reply":"Сравнил варианты."}""" }
        val gateway = MaskedCloudText(cloud, null, enabled = true)
        val context = """
            Текущий черновик: визитки 100 шт., 90×50 мм, бумага 300 г/м².
            Клиент назвал предел 5000 ₽. Клиент редактирует AZ-000123, номер заказа AZ-000123.
            Нужно сравнить 200 и 500 листовок A6 с ламинацией и без.
        """.trimIndent()
        assertEquals("Сравнил варианты.", AiReply.read(gateway.generate("Правила", emptyList(), context, true) {}).text)
        val wire = cloud.calls.single().message
        assertContains(wire, "черновик")
        assertContains(wire, "визитки")
        assertContains(wire, "5000")
        assertContains(wire, "200 и 500 листовок")
        assertFalse(wire.contains("AZ-000123"))
    }

    @Test
    fun fallsBackOnlyWhenCloudIsUnavailableOrDisabled(): Unit = runBlocking {
        val local = Probe { "локальный ответ" }
        val failing = Probe { error("network down") }
        assertEquals("локальный ответ", MaskedCloudText(failing, local, enabled = true).generate("s", emptyList(), quote, true) {})
        assertFailsWith<IllegalStateException> {
            MaskedCloudText(failing, null, enabled = true).generate("s", emptyList(), quote, true) {}
        }
        val disabled = Probe()
        assertFailsWith<CloudPrivacyBlocked> {
            MaskedCloudText(disabled, null, enabled = false).generate("s", emptyList(), quote, true) {}
        }
        assertTrue(disabled.calls.isEmpty())
        assertFailsWith<IllegalStateException> {
            MaskedCloudText(Probe { delay(1_000); "готово" }, null, enabled = true, waitMs = 10)
                .generate("s", emptyList(), quote, true) {}
        }
    }

    @Test
    fun creativeMaskingKeepsCapitalizedMotifs() {
        val brief = "Открытка на Новый Год, логотип Белый Слон, телефон +7 901 123-45-67"
        val masked = PersonalDataMasker.maskCreative(brief)
        assertContains(masked, "Новый Год")
        assertContains(masked, "Белый Слон")
        assertFalse(masked.contains("901"))
        // The regular text masker still removes unlabelled full names.
        val text = PersonalDataMasker.mask("Открытка на Новый Год, логотип Белый Слон")
        assertFalse(text.contains("Новый Год"))
        assertFalse(text.contains("Белый Слон"))
    }

    @Test
    fun fallbackCanBeDisabledForDrafting(): Unit = runBlocking {
        val local = Probe { """{"order":{"product":"изделие","quantity":"100 шт."}}""" }
        val failing = Probe { error("network down") }
        assertFailsWith<CloudPrivacyBlocked> {
            MaskedCloudText(failing, local, enabled = true)
                .generate("s", emptyList(), "q", allowCloud = true, allowFallback = false) {}
        }
        assertTrue(local.calls.isEmpty())
    }

    @Test
    fun russianProviderIsTrustedAndForeignOneIsNot() {
        assertTrue(isTrustedCloudProvider(ModelSettings(Provider.GIGA, "https://api.giga.chat/v1", "GigaChat-2")))
        assertTrue(isTrustedCloudProvider(ModelSettings(Provider.COMPATIBLE, "https://giga.chat/v1", "model")))
        assertFalse(isTrustedCloudProvider(ModelSettings(Provider.OPENAI, "https://api.openai.com/v1", "gpt-4o-mini")))
        assertFalse(isTrustedCloudProvider(ModelSettings(Provider.DEEPSEEK, "https://api.deepseek.com", "deepseek-chat")))
    }
}
