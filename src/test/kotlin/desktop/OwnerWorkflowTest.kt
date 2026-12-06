package com.azarin.typography.desktop

import com.azarin.typography.bot.FlowHandler
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.calculation.models.OrderParameters
import com.azarin.typography.utils.TextProvider
import java.nio.file.Files
import kotlin.test.*

class OwnerWorkflowTest {
    @Test
    fun presetLibraryAndLegacySettingsCanBeOpened() {
        val folder = Files.createTempDirectory("typography-preset-test")
        val files = AppFiles(folder)
        files.readSettings().validate()
        val path = folder.resolve("settings.json")
        AppFiles.write(path, """{"shop":"Азарин","information":"Мой адрес","flows":[],"faqs":[]}""")
        val upgraded = files.readSettings()
        assertTrue(upgraded.faqs.size >= 25)
        assertTrue(upgraded.flows.size >= 15)
        assertEquals("Мой адрес", upgraded.information)
        upgraded.validate()
        files.writeSettings(upgraded.copy(faqs = emptyList()))
        assertTrue(files.readSettings().faqs.isEmpty())
        assertEquals("12345:ABC_d", telegramToken("Use this token: bot12345:ABC_d\u200b"))
        assertNull(telegramToken("123:a and 456:b"))
    }

    @Test
    fun upgradeAddsOnlyNewTemplatesAndKeepsExistingEdits() {
        val files = AppFiles(Files.createTempDirectory("typography-content-upgrade"))
        val editedFlow = OrderFlow("Мои визитки", listOf(FlowQuestion("Мой вопрос")), "az-business-cards")
        val editedFaq = Faq(listOf("печать меню"), "Мои условия")
        files.writeSettings(AppSettings(shop = "Моя типография", faqs = listOf(editedFaq), flows = listOf(editedFlow),
            starterPackVersion = 1))
        val upgraded = files.readSettings()
        upgraded.validate()
        assertEquals("Моя типография", upgraded.shop)
        assertEquals(editedFlow, upgraded.flows.first())
        assertEquals(editedFaq, upgraded.faqs.first())
        assertTrue(upgraded.faqs.any { it.flowId == "az-menus" && "ламинация для меню" in it.triggers })
        assertEquals(1, upgraded.faqs.count { "печать меню" in it.triggers })
        assertTrue(upgraded.flows.any { it.id == "az-menus" })
        assertFalse(upgraded.flows.any { it.id == "az-flyers" })

        files.writeSettings(upgraded.copy(flows = upgraded.flows.filterNot { it.id == "az-menus" }))
        assertFalse(files.readSettings().flows.any { it.id == "az-menus" })
    }

    @Test
    fun serviceCatalogGoesBackToTheCorrectPageAndShowsRelevantQuestions() {
        val catalog = AzarinDefaults.flows()
        val handler = FlowHandler(catalog)
        var message = ""
        val show: (String, com.github.kotlintelegrambot.entities.InlineKeyboardMarkup) -> Unit = { body, _ -> message = body }
        fun tap(data: String) = handler.callback(1, data, show) { error("Unexpected order") }

        tap("flow:menu")
        assertContains(message, "Выберите раздел")
        tap("flow:group:BUSINESS:0")
        assertContains(message, "Для бизнеса и мероприятий")
        val menu = catalog.single { it.id == "az-menus" }
        tap("flow:open:az-menus")
        assertContains(message, "Какое меню нужно")
        tap("flow:pick:${menu.questions.first().id}:1")
        tap("flow:skip:${menu.questions[1].id}")
        handler.text(1, "10", show)
        assertContains(message, "Сколько страниц")
        tap("flow:back")
        tap("flow:back")
        tap("flow:back")
        tap("flow:pick:${menu.questions.first().id}:0")
        tap("flow:skip:${menu.questions[1].id}")
        handler.text(1, "10", show)
        assertContains(message, "Как будете использовать меню")
    }

    @Test
    fun customPricePersistsWithoutAffectingBuiltInRates() {
        val original = PriceCatalog.defaults()
        val item = CustomPriceItem("Баннер", PriceUnit.SQUARE_METER, "702,50")
        val updated = original.withCustomItems(listOf(item))
        val path = Files.createTempDirectory("typography-custom-price").resolve("prices.json")
        updated.save(path)
        val restored = PriceCatalog.load(path)
        assertEquals(listOf(item), restored.customItems)
        assertEquals(original.rows(), restored.rows())
        assertContains(item.quote(assertNotNull(item.quantity("2,1"))), "1475,25 ₽")
        assertNull(item.copy(unit = PriceUnit.PIECE).quantity("2,1"))
    }

    @Test
    fun customUnitsPersistAndKeepTheSelectedQuantityRules() {
        val pack = CustomPriceUnit("упаковка", whole = true)
        val roll = CustomPriceUnit("рулон")
        val item = CustomPriceItem("Наклейки", PriceUnit.PIECE, "50", customUnit = pack)
        val fractional = item.copy(customUnit = roll)
        val path = Files.createTempDirectory("typography-units").resolve("prices.json")
        PriceCatalog.defaults().withCustomUnits(listOf(pack, roll)).withCustomItems(listOf(item)).save(path)
        val catalog = PriceCatalog.load(path)
        assertEquals(listOf(pack, roll), catalog.customUnits)
        val restored = catalog.customItems.single()
        assertNull(restored.quantity("2,5"))
        assertContains(restored.quote(assertNotNull(restored.quantity("3"))), "3 упаковка × 50 ₽")
        assertNotNull(fractional.quantity("2,5"))
    }

    @Test
    fun savedPriceChangesTheStandardQuote() {
        val path = Files.createTempDirectory("typography-price-test").resolve("prices.json")
        val original = PriceCatalog.defaults()
        val row = original.rows().first { it.group == "Значки" }
        val catalog = original.edit(listOf(row.copy(value = "150,50")))
        catalog.save(path)
        val calculator = CalculatorService(PriceListProvider(PriceCatalog.load(path).documents), TextProvider("messages_ru.properties"))
        val quote = calculator.calculate(OrderParameters(productType = "badge", shape = "круглый", size = "37мм", quantity = 2))
        assertEquals(301.0, quote.finalTotalPrice)
        assertFailsWith<IllegalArgumentException> { original.edit(listOf(row.copy(value = "NaN"))) }
        assertEquals("130.0", original.rows().first { it.path == row.path }.value)
    }

    @Test
    fun previewAndLiveRulesCanRevisitAConditionalAnswer() {
        val first = FlowQuestion("Есть готовый макет?", QuestionType.CHOICE, listOf("Да", "Нет"))
        val notes = FlowQuestion("Что нужно придумать?", optional = true, whenQuestion = first.id, whenAnswer = "Нет")
        val quantity = FlowQuestion("Какой тираж?", QuestionType.NUMBER)
        val flow = OrderFlow("Наклейки", listOf(first, notes, quantity), price = FlowPrice("300", "10", quantity.id))
        flow.validate()
        val run = FlowRun(flow)

        run.answers[first.id] = "Да"
        assertEquals(quantity, run.current)
        assertTrue(run.back())
        run.answers[first.id] = "Нет"
        assertEquals(notes, run.current)
        run.answers[notes.id] = ""
        assertEquals(quantity, run.current)
        assertFalse(quantity.accepts("NaN"))
        assertTrue(quantity.accepts("12,5"))
        run.answers[quantity.id] = "25"
        assertNull(run.current)
        assertEquals("Есть готовый макет?\nНет\n\nКакой тираж?\n25\n\nПредварительная стоимость: 550,00 ₽", run.summary())
        assertFailsWith<IllegalArgumentException> { flow.copy(questions = listOf(notes, first, quantity)).validate() }
    }

    @Test
    fun journalKeepsItsNewestEventsAndExcludesRawFailureText() {
        val file = Files.createTempDirectory("typography-journal-test").resolve("journal.json")
        val journal = DiagnosticJournal(file)
        repeat(302) { journal.info("Панель", "Событие $it") }
        val error = IllegalStateException("unknown response containing private content")
        journal.error("Модели", diagnosticReason(error))
        journal.flush()

        val (_, restored) = assertNotNull(DiagnosticJournal(file).changesSince(-1))
        assertEquals(300, restored.size)
        assertEquals("Событие 3", restored.first().detail)
        assertEquals(JournalLevel.ERROR, restored.last().level)
        assertFalse(Files.readString(file).contains("private content"))
        assertEquals("Сервис вернул HTTP 429.", diagnosticReason(IllegalStateException("Сервис модели вернул HTTP 429.")))
        assertTrue(BuildInfo.version.matches(Regex("""\d+\.\d+\.\d+""")))
    }

    @Test
    fun autosaveSurvivesReopeningAndExactFaqDoesNotMatchOtherPhrases() {
        val files = AppFiles(Files.createTempDirectory("typography-settings-test"))
        val faq = Faq(listOf("до скольки вы работаете"), "До 19:00", exact = true)
        val settings = AppSettings(faqs = listOf(faq))
        files.writeSettings(settings)
        assertEquals(settings, files.readSettings())
        assertTrue(faq.matches("До скольки вы работаете?"))
        assertFalse(faq.matches("До скольки вы работаете завтра?"))
        assertFalse(Faq(listOf("печать"), "Прайс").matches("перепечать"))
        assertTrue(Faq(listOf("чёрно-белая печать"), "Прайс").matches("Нужна черно белая   печать"))
        val file = files.directory.resolve("metrics.json")
        Metrics(file).apply { add(Metric.ORDERS, 4); flush() }
        assertEquals(4L, Metrics(file)[Metric.ORDERS])
    }
}
