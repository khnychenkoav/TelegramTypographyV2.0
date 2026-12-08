package com.azarin.typography.desktop

import com.azarin.typography.bot.AiOrderDraft
import com.azarin.typography.bot.AiPricing
import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.OrderOwner
import com.azarin.typography.bot.OrderParametersInChat
import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.draftQuestion
import com.azarin.typography.bot.requestsDesign
import com.azarin.typography.bot.ProjectFacts
import com.azarin.typography.bot.Product
import com.azarin.typography.bot.MaterialChoice
import com.azarin.typography.bot.delegatesChoices
import com.azarin.typography.bot.isCorruptedAnswer
import com.azarin.typography.bot.looksLikeImageRevision
import com.azarin.typography.bot.paperPrintRequest
import com.azarin.typography.bot.pricingGrounded
import com.azarin.typography.bot.PricingLine
import com.azarin.typography.bot.visualPrompt
import com.azarin.typography.bot.cuttingBudgetRequest
import com.azarin.typography.bot.containsUnverifiedMoney
import com.azarin.typography.bot.stripUnverifiedMoney
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.calculation.digitalLayout
import com.azarin.typography.state.LimitType
import com.azarin.typography.state.RequestLimiter
import com.azarin.typography.utils.TextProvider
import java.nio.file.Files
import kotlin.test.*

class AiOrderChangesTest {
    @Test
    fun unknownOrGenericProductAsksForClarificationInsteadOfDrafting() {
        val turns = listOf(
            "У меня рыбный магазин, и мне нужно поострелению сделать к Новому году икру красную и так далее. " +
                "Посоветуй, что можешь и сколько это будет стоить примерно, желательно в пределах до 10 тысяч тиражом 100 штук."
        )
        val bad = AiOrderDraft("изделие", "100 шт.", "200×100 мм, бумага, поостреление")
        val question = assertNotNull(draftQuestion(bad, turns))
        assertContains(question, "что именно")
        assertContains(question, "этикетки")
        assertNotNull(draftQuestion(AiOrderDraft("икра красная", "100 шт.", "200×100 мм"), turns))

        val valid = AiOrderDraft("Визитки", "100 шт.", "90×50 мм, бумага 300 г/м², печать с двух сторон")
        assertNull(draftQuestion(valid, listOf("100 визиток 90×50 на бумаге 300 г/м² с двух сторон")))
        val custom = AiOrderDraft("Ламинация", "100 шт.", "глянцевая")
        assertNull(draftQuestion(custom, listOf("Нужна ламинация 100 штук"), knownProducts = listOf("Ламинация")))
        assertNotNull(draftQuestion(custom, listOf("Нужна ламинация 100 штук")))
    }

    @Test
    fun pricingRequiresAKnownOrCustomProduct() {
        val turns = listOf("У меня рыбный магазин, и мне нужно икру красную, 100 штук до 10 тысяч")
        val project = ProjectFacts.read(turns.first(), emptyList())
        assertNull(project.product)
        val digital = PricingLine("digital_printing", "мелованная_200-300г", "100",
            sides = 1, width_mm = 105.0, height_mm = 148.0)
        assertFalse(pricingGrounded(project, turns, listOf(digital), emptyList()))
        assertTrue(pricingGrounded(project, turns, listOf(PricingLine("custom", "lamination", "100")), emptyList()))
        val posterProject = ProjectFacts.read("постеры", turns)
        assertTrue(pricingGrounded(posterProject, listOf("постеры"), listOf(digital), emptyList()))
    }

    @Test
    fun imageRevisionAndCorruptedAnswersAreDetected() {
        assertTrue(looksLikeImageRevision("Давай икру, да, в центре и подпись и новогодний стиль"))
        assertFalse(looksLikeImageRevision("Да"))
        assertFalse(looksLikeImageRevision("Сколько стоит тираж"))
        assertTrue(isCorruptedAnswer("подпись «Она может законCHANGE»"))
        assertTrue(isCorruptedAnswer("Упоминания азиатских языков тоже недопустимы."))
        assertFalse(isCorruptedAnswer("Прототип готов, посмотрите."))

        val prompt = visualPrompt(null, "Да, и сделай макет",
            listOf("У меня рыбный магазин", "постеры для магазина", "Да, давай", "Да, все верно"))
        assertContains(prompt, "рыбный")
    }

    @Test
    fun filmMaterialAndDelegationAreDetected() {
        val project = ProjectFacts.read("Любой норм, главное красиво и в бюджете",
            listOf("Ой, не открытка, постеры для магазина", "Блин, а давай на пленке"))
        assertEquals(MaterialChoice.FILM, project.material)
        assertTrue(delegatesChoices("Любой норм, главное красиво и в бюджете"))
        assertTrue(delegatesChoices("Нет, ничего конкретного"))

        val catalog = PriceCatalog.defaults()
        val prices = PriceListProvider(catalog.documents)
        val pricing = AiPricing(catalog, prices, CalculatorService(prices, TextProvider("messages_ru.properties")), emptyList())
        assertEquals("12.474", pricing.materialArea(297.0, 420.0, 100).stripTrailingZeros().toPlainString())
        assertEquals("3742,2", pricing.materialCost("film_orajet", 297.0, 420.0, 100))

        val text = "Вы правы, самоклеящуюся пленку можно. Материал 300 ₽/м², итого 3750 ₽. " +
            "Печать на пленке отдельно не тарифицируется. Вам подходит?"
        val stripped = stripUnverifiedMoney(text, listOf("10000"))
        assertContains(stripped, "пленку")
        assertContains(stripped, "не тарифицируется")
        assertFalse("3750" in stripped)
        assertFalse("300" in stripped)
    }

    @Test
    fun delegatedPosterChoiceFitsBudgetWithA3() {
        val catalog = PriceCatalog.defaults()
        val prices = PriceListProvider(catalog.documents)
        val pricing = AiPricing(catalog, prices, CalculatorService(prices, TextProvider("messages_ru.properties")), emptyList())
        fun quote(width: Double, height: Double) = pricing.quotePaperPrint(
            OrderParametersInChat(0, Product.POSTERS.title, 100, width, height,
                "мелованная бумага 200–300 г/м²", true), 1)
        val a3 = quote(297.0, 420.0)
        val a4 = quote(210.0, 297.0)
        assertTrue(a3.calculated)
        assertEquals("6200", a3.completeAmount)
        assertEquals("3100", a4.completeAmount)
        assertContains(a3.text, "100 изделий по 297×420 мм")
        assertContains(a3.text, "100 листов SRA3")
        assertContains(a4.text, "50 листов SRA3")
    }

    @Test
    fun knownQuoteMoneyIsNotTreatedAsUnverified() {
        assertFalse(containsUnverifiedMoney(
            "В расчёте уже учтено 100 штук. Стоимость 3100 ₽, это в пределах бюджета до 10 000 ₽.",
            listOf("3100", "10000")))
        assertTrue(containsUnverifiedMoney("Итого около 8 500 ₽.", listOf("3100", "10000")))
        assertFalse(containsUnverifiedMoney("Без суммы.", listOf("3100")))

        val layout = assertNotNull(digitalLayout(100, 210.0, 297.0))
        assertEquals(50, layout.sheets)
        assertContains(layout.description, "100 изделий по 210×297 мм")
        assertContains(layout.description, "50 листов SRA3")
    }

    @Test
    fun prototypeApprovalDoesNotAssumeDesignOnlyOrInventPrintParameters() {
        val prototype = AiOrderDraft("Разработка макета визиток", "1 макет", "Клуб, согласованный прототип")
        val print = AiOrderDraft("Печать визиток", "100 шт.", "90×50 мм, печать с двух сторон, бумага 300 г/м²")
        assertContains(assertNotNull(draftQuestion(prototype, listOf("Придумай дизайн визиток", "Круто, оформляем"))), "ещё и печать")
        assertContains(assertNotNull(draftQuestion(prototype, listOf("Нужно напечатать визитки и сделать макет"))), "макет и печать")
        assertContains(assertNotNull(draftQuestion(print, listOf("Распечатайте визитки"))), "тираж")
        assertNull(draftQuestion(prototype, listOf("Нужен только макет визиток")))
        assertNull(draftQuestion(print, listOf("100 визиток, 90×50, с двух сторон, мелованная бумага")))
        assertTrue(requestsDesign("Нарисуй прототип для заказа"))
        assertFalse(requestsDesign("Создай заявку на изготовление постеров по готовому дизайну"))
    }

    @Test
    fun printAndDesignValidationUsesTheSameRulesAcrossProducts() {
        val artwork = AiOrderDraft("Подготовка печатного макета", "1 макет", "Минималистичный рисунок")
        val poster = AiOrderDraft("Печать плакатов", "30 шт.", "А3, мелованная бумага, макет клиента")
        assertContains(assertNotNull(draftQuestion(artwork, listOf("Нарисуй плакат", "Отличный прототип, оформляем"))), "ещё и печать")
        assertContains(assertNotNull(draftQuestion(artwork, listOf("Создай дизайн и напечатай 30 постеров формата А3"))), "макет и печать")
        assertNull(draftQuestion(artwork, listOf("Только макет плаката, без печати")))
        assertContains(assertNotNull(draftQuestion(poster, listOf("Нужно напечатать 3 плаката формата А3 на бумаге"))), "3 шт.")
        assertContains(assertNotNull(draftQuestion(poster, listOf("Нужно напечатать 30 плакатов"))), "формат")
        assertNull(draftQuestion(poster, listOf("Печать 30 плакатов А3 на мелованной бумаге")))
        assertContains(assertNotNull(draftQuestion(artwork, listOf("Нужно сделать эскиз и изготовить 50 коробок"))), "макет и изготовление")
        assertContains(assertNotNull(draftQuestion(poster, listOf("Сделай макет и напечатай 30 плакатов А3 на бумаге"))), "обе услуги")
        val flyers = AiOrderDraft("Листовки", "500 шт.", "А5, односторонняя печать, мелованная бумага")
        assertNull(draftQuestion(flyers, listOf("Сравните 500 и 1000 штук листовок А5, печать с одной стороны на бумаге"), comparison = true))
    }

    @Test
    fun readyArtworkUsesTheRequestedFormatAndDoesNotCarryBudgetAcrossProjects() {
        val old = "Нужны 30 брелоков из акрила, бюджет до двух тысяч."
        val text = "Оформи новый заказ на 50 цветных листовок А5 с двух сторон по готовому макету."
        val project = ProjectFacts.read(text, listOf(old))
        val print = assertNotNull(paperPrintRequest(text, project))
        assertNull(project.budget)
        assertEquals(Product.LEAFLETS, print.product)
        assertEquals(50, print.quantity)
        assertEquals(2, print.sides)
        assertEquals(148.0, print.dimensions.widthMm)
        assertFalse(print.monochrome)
        val followUp = "Макет у меня уже есть, генерировать не нужно."
        assertEquals(print, paperPrintRequest(followUp, ProjectFacts.read(followUp, listOf(text))))

        val changes = "Оформи печать плакатов А2, но сначала сделай макет с нуля."
        assertNull(paperPrintRequest(changes, ProjectFacts.read(changes,
            listOf("Оформи 5 цветных плакатов А2 по готовому макету."))))
        val mixed = "Оформи 40 цветных постеров А3 и 50 листовок по готовому макету."
        assertNull(paperPrintRequest(mixed, ProjectFacts.read(mixed, emptyList())))
    }

    @Test
    fun cuttingUsesMaterialAndGeometryFromTheNewProject() {
        val text = "Подбери способ вырезать 12 табличек из фанеры, размер 20×30 см, только резка."
        val cut = assertNotNull(cuttingBudgetRequest(text, ProjectFacts.read(text, listOf("30 брелоков из акрила до 2000 ₽"))))
        assertEquals("plywood_", cut.materialPrefix)
        assertEquals(12, cut.quantity)
        assertEquals(200.0, cut.dimensions?.widthMm)
        assertEquals(300.0, cut.dimensions?.heightMm)
        assertNull(cut.budget)
        assertTrue(cut.noPrint)
    }

    @Test
    fun revisionChecksOwnerAndVersionAndSavesFilesWithoutReusingAnOldEstimate() {
        val temp = Files.createTempDirectory("typography-revision")
        val db = LocalDatabase(temp)
        val book = OrderBook(temp.resolve("orders-bot.json"), db)
        val files = AttachmentArchive(db)
        val picture = TelegramAttachment(21, "client-photo", "visiting-card.jpg", "Фото")
        files.store(book.scope, 10, picture)
        assertNull(files.find(book.scope, 11, 21))
        assertNull(files.find("other-bot", 10, 21))
        val start = book.reserve(10, "dialog", "first", true, "Визитки", "Тираж: 100 шт.", "@client")
        book.markDelivered(start.number)
        book.recordEstimate(start.number, "1500", "Менеджер")
        val owner = OrderOwner(7, "Менеджер")
        val active = assertNotNull(book.claim(start.number, owner))
        val draft = AiOrderDraft("Визитки", "200 шт.", "Размер и бумага прежние")
        assertNull(book.revise(active.number, 11, draft, listOf(picture), active.updatedAt))
        assertNull(book.revise(active.number, 10, draft, listOf(picture), active.updatedAt - 1))
        val updated = assertNotNull(book.revise(active.number, 10, draft, listOf(picture), active.updatedAt))
        assertContains(updated.brief, "200 шт.")
        assertEquals(active.owner, updated.owner)
        assertEquals(active.contact, updated.contact)
        assertEquals(OrderStatus.NEW, updated.status)
        assertTrue(updated.awaitingEstimate)
        assertEquals(listOf(picture), updated.attachments())
        assertEquals(updated, book.revise(active.number, 10, draft, listOf(picture), active.updatedAt))
    }

    @Test
    fun resettingDailyLimitsOnlyAffectsSelectedClientAndBot() {
        val db = LocalDatabase(Files.createTempDirectory("typography-limits"))
        val one = RequestLimiter(db, "bot-a")
        val other = RequestLimiter(db, "bot-b")
        val kind = LimitType.IMAGE_GENERATION
        repeat(2) {
            assertTrue(one.isAllowed(10, kind))
            assertTrue(one.isAllowed(11, kind))
            assertTrue(other.isAllowed(10, kind))
        }
        assertFalse(one.isAllowed(10, kind))
        one.reset(10)
        assertTrue(one.isAllowed(10, kind))
        assertFalse(one.isAllowed(11, kind))
        assertFalse(other.isAllowed(10, kind))
    }
}
