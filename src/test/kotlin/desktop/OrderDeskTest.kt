package com.azarin.typography.desktop

import com.azarin.typography.bot.*
import java.nio.file.Files
import kotlin.test.*

class OrderDeskTest {
    @Test
    fun claimSurvivesRestartAndOnlyOwnerCanChangeOrTransferTheCard() {
        val folder = Files.createTempDirectory("typography-orders")
        val file = folder.resolve("orders.json")
        val book = OrderBook(file)
        val owner = OrderOwner(11, "Анна")
        val colleague = OrderOwner(12, "Олег")
        val draft = book.reserve(100, "first", "submission", true, "Визитки", "100 шт. на бумаге 300 г", "client@example.com")
        assertNull(book.get(draft.number))
        assertEquals(draft, book.reserve(100, "retry", "submission", true, "Визитки", "100 шт."))
        assertEquals(OrderStatus.NEW, book.markDelivered(draft.number)?.status)
        assertNull(book.claim(draft.number, owner), "Сначала отправляется оценка")
        assertEquals(OrderStatus.NEW, book.assignForReply(draft.number, owner)?.status)
        assertNotNull(book.recordEstimate(draft.number, "1200", "Менеджер"))
        assertEquals(owner, book.claim(draft.number, owner)?.owner)
        assertNull(book.claim(draft.number, colleague))
        assertNull(book.setStatus(draft.number, colleague.id, OrderStatus.WAITING_CLIENT))
        assertEquals(OrderStatus.WAITING_CLIENT, book.setStatus(draft.number, owner.id, OrderStatus.WAITING_CLIENT)?.status)
        assertNotNull(book.updateDetails(draft.number, owner.id, "1200", "card-v3.pdf", "Внутренняя запись", "100 шт., 90×50 мм", "Крылова, 38", "после 16:00"))

        val another = book.reserve(200, "other", "other", false, "Вопрос", "Консультация")
        book.markDelivered(another.number)
        book.claim(another.number, colleague)
        assertEquals(colleague, book.transfer(draft.number, owner.id, colleague.id)?.owner)

        val restored = OrderBook(file)
        val card = assertNotNull(restored.get(draft.number))
        assertEquals(colleague, card.owner)
        assertEquals("card-v3.pdf", card.artwork)
        assertContains(card.clientSummary(), "Крылова, 38")
        assertContains(card.clientSummary(), "после 16:00")
        assertEquals("100 шт., 90×50 мм", card.confirmedDetails)
        assertEquals(listOf(draft.number), restored.clientOrders(100).map(WorkOrder::number))
        assertTrue(restored.clientOrders(200).isEmpty())
        assertNull(restored.claim(draft.number, owner))
        val stages = listOf(OrderStatus.CONFIRMED, OrderStatus.PRODUCTION, OrderStatus.READY, OrderStatus.COMPLETED)
        stages.forEach { assertEquals(it, restored.setStatus(card.number, colleague.id, it)?.status) }
        assertEquals(OrderStatus.COMPLETED, restored.allOrders().single().status)
        assertFalse(restored.queue().any { it.number == card.number })
    }

    @Test
    fun reviewsAreScheduledRatedOnceAndLowScoresCreateACard() {
        val folder = Files.createTempDirectory("typography-reviews")
        val book = OrderBook(folder.resolve("orders.json"))
        val owner = OrderOwner(11, "Анна")
        val draft = book.reserve(500, "dialog", "review-submission", true, "Листовки",
            "250 шт. A6", "client@example.com", pickupBranch = "krylova")
        assertEquals("Крылова, 38 · метро «Маршала Покрышкина»", draft.pickupAddress)
        assertEquals("krylova", draft.pickupBranch)
        assertTrue(draft.createdAt > 0)
        book.markDelivered(draft.number)
        assertNotNull(book.assignForReply(draft.number, owner))
        assertNotNull(book.recordEstimate(draft.number, "1200", "Менеджер"))
        book.claim(draft.number, owner)
        listOf(OrderStatus.CONFIRMED, OrderStatus.PRODUCTION, OrderStatus.READY, OrderStatus.COMPLETED)
            .forEach { assertEquals(it, book.setStatus(draft.number, owner.id, it)?.status) }
        val completed = assertNotNull(book.get(draft.number))
        val firstResponse = assertNotNull(completed.firstResponseAt)
        assertTrue(firstResponse >= completed.createdAt)

        val now = System.currentTimeMillis()
        book.scheduleReview(draft.number, 500, now - 1)
        book.scheduleReview(draft.number, 500, now - 1)
        assertEquals(1, book.dueReviews(now).size)
        book.markReviewSent(draft.number, now)
        assertTrue(book.dueReviews(now).isEmpty())

        assertEquals(2, assertNotNull(book.recordRating(draft.number, 500, 2, now)).rating)
        assertNull(book.recordRating(draft.number, 500, 5, now))
        val complaint = book.reviewCase(500, "Оценка 2/5", "Связаться с клиентом", "review:${draft.number}:2", "client@example.com")
        assertEquals(OrderStatus.NEW, complaint.status)
        assertEquals(complaint.number,
            book.reviewCase(500, "Оценка 2/5", "Повтор", "review:${draft.number}:2", "client@example.com").number)
        assertTrue(complaint.isOrder.not())
    }

    @Test
    fun pickupBranchesHaveMapLinksAndInferFromText() {
        assertTrue(PickupBranch.KRYLOVA.maps().size == 2)
        assertContains(PickupBranch.KRYLOVA.maps().first().second, "2gis.ru")
        assertContains(PickupBranch.KRYLOVA.maps().last().second, "yandex.ru/maps")
        assertTrue(PickupBranch.DELIVERY.maps().isEmpty())
        assertEquals(PickupBranch.KRASNY, PickupBranch.byAddress("Красный проспект, 31"))
        assertEquals(PickupBranch.KOROLEVA, PickupBranch.byAddress("Королёва, 40 к. 9"))
        assertEquals(PickupBranch.DELIVERY, PickupBranch.byAddress("Доставка по городу"))
    }

    @Test
    fun aiLookupRetrievesOnlyItsClientsRecordsAndHidesPrivateFields() {
        val folder = Files.createTempDirectory("typography-lookup")
        val archive = ChatArchive(folder.resolve("chats"))
        val book = OrderBook(folder.resolve("orders.json"))
        archive.append(100, ChatAuthor.OPERATOR, "Визитки на синей бумаге, контакт client@example.com")
        archive.append(200, ChatAuthor.OPERATOR, "Визитки на красной бумаге")
        val draft = book.reserve(100, "token", "submission", true, "Визитки", "Синяя бумага", "client@example.com")
        book.markDelivered(draft.number)
        val lookup = AiLookup(archive, book)
        val history = lookup.retrieve(100, LookupRequest("history", "визитки", null), "Как было?")
        assertContains(history, "синей бумаге")
        assertFalse("красной" in history || "client@example.com" in history)
        val own = lookup.retrieve(100, LookupRequest("orders", "", draft.number), "")
        assertContains(own, draft.code)
        assertFalse("client@example.com" in own)
        val foreign = lookup.retrieve(200, LookupRequest("orders", "", draft.number), "")
        assertFalse(draft.code in foreign)
    }
}
