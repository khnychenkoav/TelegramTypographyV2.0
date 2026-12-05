package org.example.desktop

import org.example.calculation.CalculatorService
import org.example.calculation.PriceListProvider
import org.example.calculation.models.OrderParameters
import org.example.utils.TextProvider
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
    fun autosaveSurvivesReopeningAndExactFaqDoesNotMatchOtherPhrases() {
        val files = AppFiles(Files.createTempDirectory("typography-settings-test"))
        val faq = Faq(listOf("до скольки вы работаете"), "До 19:00", exact = true)
        val settings = AppSettings(faqs = listOf(faq))
        files.writeSettings(settings)
        assertEquals(settings, files.readSettings())
        assertTrue(faq.matches("До скольки вы работаете?"))
        assertFalse(faq.matches("До скольки вы работаете завтра?"))
        assertFalse(Faq(listOf("печать"), "Прайс").matches("перепечать"))
        val file = files.directory.resolve("metrics.json")
        Metrics(file).apply { add(Metric.ORDERS, 4); flush() }
        assertEquals(4L, Metrics(file)[Metric.ORDERS])
    }
}
