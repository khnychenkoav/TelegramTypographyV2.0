package com.azarin.typography.desktop

import com.azarin.typography.bot.*
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.services.HttpModelService
import com.azarin.typography.utils.TextProvider
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.*

class ConsultationImprovementsTest {
    @Test
    fun parsesPrototypeAndCheckPriceActionsFromAiReply() {
        val proto = AiReply.read("""{"reply":"Готовлю прототип.","prototype":{"prompt":"Постер А3 с банками красной икры в новогоднем стиле"}}""")
        assertFalse(proto.malformed)
        assertEquals("Готовлю прототип.", proto.text)
        assertEquals("Постер А3 с банками красной икры в новогоднем стиле", proto.prototype?.prompt)

        val check = AiReply.read("""{"check_price":{"lines":[{"type":"material_check","code":"film_orajet","quantity":"100","width_mm":297,"height_mm":420}]}}""")
        assertFalse(check.malformed)
        assertEquals(1, check.checkPrice?.size)
        assertEquals("material_check", check.checkPrice?.first()?.type)
    }

    @Test
    fun catalogRatesAndMaterialCheckPreventFalseMoneyCensorship() {
        val catalog = PriceCatalog.defaults()
        val lists = PriceListProvider(catalog.documents)
        val pricing = AiPricing(catalog, lists, CalculatorService(lists, TextProvider("messages_ru.properties")), emptyList())

        val rates = pricing.knownCatalogRates()
        assertTrue("300" in rates, "film_orajet rate 300 should be known")
        assertTrue("62" in rates, "digital print tier 62 should be known")
        assertTrue("2000" in rates, "min order 2000 should be known")

        val (json, verified) = pricing.inspectForModel(listOf(
            PricingLine("material_check", "film_orajet", "100", width_mm = 297.0, height_mm = 420.0)
        ))
        assertContains(json, "\"price_check\":true")
        assertContains(json, "3742,2")
        assertTrue("300" in verified)
        assertTrue("3742,2" in verified)

        val prose = "Материал пленки Orajet стоит 300 ₽/м², то есть 3742,2 ₽ за материал. Итог с печатью подтвердит менеджер."
        assertFalse(containsUnverifiedMoney(prose, rates + verified))
    }

    @Test
    fun detectsFalsePrototypePromisesAndStripsRepeatedGreetings() {
        assertTrue(looksLikeFalsePrototypePromise("Обновлённый макет уже в работе. Секунду, сейчас пришлю."))
        assertTrue(looksLikeFalsePrototypePromise("Готовлю обновлённый макет, скоро покажу."))
        assertFalse(looksLikeFalsePrototypePromise("Если нужен макет, напишите пожелания по композиции."))

        assertEquals("Понял вас, делаем постеры.", stripRepeatedGreeting("Добрый день. Понял вас, делаем постеры.", hasHistory = true))
        assertEquals("Добрый день. Понял вас, делаем постеры.", stripRepeatedGreeting("Добрый день. Понял вас, делаем постеры.", hasHistory = false))
    }

    @Test
    fun visualPromptExtractsJsonEvenWhenSurroundedByProse() {
        val messy = """Вот готовое описание промпта:
            {"prompt":"Постер А3 для рыбного магазина к Новому году, банки с красной икрой в центре, надпись «Она может закончиться»"}
            Удачи!""".trimIndent()
        val prompt = visualPrompt(messy, "Да", listOf("рыбный магазин"))
        assertContains(prompt, "рыбного магазина")
        assertContains(prompt, "красной икрой")
        assertFalse(prompt.contains("Удачи"))
    }

    @Test
    fun modelSettingsValidatesTemperatureMaxTokensAndFetchesModelList() {
        ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "m", temperature = 0.3, maxTokens = 1400).validate()
        assertFailsWith<IllegalArgumentException> {
            ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "m", temperature = 3.0).validate()
        }
        assertFailsWith<IllegalArgumentException> {
            ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "m", maxTokens = 10).validate()
        }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            val body = """{"data":[{"id":"gpt-6-astra"},{"id":"gpt-5.6-sol"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val models = HttpModelService(ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "probe")).listModels()
            assertEquals(listOf("gpt-5.6-sol", "gpt-6-astra"), models)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun customizablePickupBranchesValidateAndResolve() {
        val custom = listOf(PickupBranchConfig("main", "Главный офис", "Ленина, 10", "Типография Ленина 10"))
        AppSettings(pickupBranches = custom).validate()
        assertEquals("Ленина, 10", findPickupBranch(custom, "main")?.address)
        assertEquals("main", findPickupBranchByAddress(custom, "Выдача: Ленина, 10")?.id)
        assertFailsWith<IllegalArgumentException> {
            PickupBranchConfig("Bad Id!", "Офис", "Адрес").validate()
        }
    }

    @Test
    fun discountGuardBlocksPromisesButAllowsRefusalsAndMarketingCopy() {
        assertTrue(mentionsDiscount("Сделаем вам скидку 15% на этот тираж"))
        assertTrue(mentionsDiscount("Предоставим скидку 500 ₽"))
        assertTrue(mentionsDiscount("Снизим цену до 4000 ₽"))
        assertFalse(mentionsDiscount("Скидки мы не предоставляем, расчёт ведётся строго по прайсу."))
        assertFalse(mentionsDiscount("Для барбершопа отлично подойдут листовки со скидкой на первую стрижку."))
    }

    @Test
    fun pricingGroundedUsesGeneralFormatAndDialogContextWithoutSlangLists() {
        val digital = PricingLine("digital_printing", "мелованная_200-300г", "500", sides = 2, width_mm = 148.0, height_mm = 210.0)
        // Cold 1-turn typo with no product and no format is rejected
        val coldTypo = listOf("нужно поострелению 100 штук до 10к")
        assertFalse(pricingGrounded(ProjectFacts.read(coldTypo.first(), emptyList()), coldTypo, listOf(digital), emptyList()))
        // Explicit format grounds pricing even without standard product word
        val withFormat = listOf("напечатайте 500 штук А5 с двух сторон")
        assertTrue(pricingGrounded(ProjectFacts.read(withFormat.first(), emptyList()), withFormat, listOf(digital), emptyList()))
        // Ongoing multi-turn dialog (assistant already responded) is grounded
        assertTrue(pricingGrounded(
            ProjectFacts.read("давай 500 штук", emptyList()),
            listOf("привет надо бумажки раздавать", "давай 500 штук"),
            listOf(digital),
            emptyList(),
            assistantTurns = listOf("Для раздачи у метро подойдут листовки.")
        ))
    }

    @Test
    fun truncatedRepliesAndMultiProductOrderDiscussionAreHandledProperly() {
        assertTrue(isTruncatedPlainReply(AiReply("Доб")))
        assertTrue(isTruncatedPlainReply(AiReply("Здрав")))
        assertFalse(isTruncatedPlainReply(AiReply("Да.")))
        assertFalse(isTruncatedPlainReply(AiReply("Готово!")))
        assertFalse(isTruncatedPlainReply(AiReply("Подскажите, пожалуйста, какой размер нужен?")))

        val temp = java.nio.file.Files.createTempDirectory("typography-discussion")
        val db = LocalDatabase(temp)
        val book = OrderBook(temp.resolve("orders-bot.json"), db)
        val discussion = OrderDiscussion(book, db)
        assertNull(discussion.understand(1L, "Сколько будут стоить 80 круглых значков 56мм и 5 больших плакатов А1 на бумаге?"))
    }
}
