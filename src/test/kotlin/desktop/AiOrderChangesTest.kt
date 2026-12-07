package com.azarin.typography.desktop

import com.azarin.typography.bot.AiOrderDraft
import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.OrderOwner
import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.draftQuestion
import com.azarin.typography.bot.requestsDesign
import com.azarin.typography.state.LimitType
import com.azarin.typography.state.RequestLimiter
import java.nio.file.Files
import kotlin.test.*

class AiOrderChangesTest {
    @Test
    fun prototypeApprovalDoesNotAssumeDesignOnlyOrInventPrintParameters() {
        val prototype = AiOrderDraft("Разработка макета визиток", "1 макет", "Клуб, согласованный прототип")
        val print = AiOrderDraft("Печать визиток", "100 шт.", "90×50 мм, печать с двух сторон, бумага 300 г/м²")
        assertContains(assertNotNull(draftQuestion(prototype, listOf("Придумай дизайн визиток", "Круто, оформляем"))), "ещё и печать")
        assertContains(assertNotNull(draftQuestion(prototype, listOf("Нужно напечатать визитки и сделать макет"))), "макет и печать")
        assertContains(assertNotNull(draftQuestion(print, listOf("Распечатайте визитки"))), "тираж")
        assertNull(draftQuestion(prototype, listOf("Нужен только макет визиток")))
        assertNull(draftQuestion(print, listOf("100 штук, 90×50, с двух сторон, мелованная бумага")))
        assertTrue(requestsDesign("Нарисуй прототип для заказа"))
        assertFalse(requestsDesign("Создай заявку на изготовление постеров по готовому дизайну"))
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
