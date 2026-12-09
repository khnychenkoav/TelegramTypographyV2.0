package com.azarin.typography.bot

import com.azarin.typography.desktop.TelegramAttachment
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

@Serializable
internal data class CartItem(
    val product: String,
    val quantity: String,
    val details: String,
    val estimateRub: String? = null,
    val files: List<Long> = emptyList(),
    val id: String = UUID.randomUUID().toString().take(8)
) {
    fun lineSummary(index: Int): String {
        val price = estimateRub?.let { " · ориентир $it ₽" }.orEmpty()
        val extra = details.lineSequence().firstOrNull(String::isNotBlank)?.take(110)?.let { "\n   $it" }.orEmpty()
        return "$index. $product — $quantity$price$extra"
    }
}

@Serializable
internal data class OrderCart(val items: List<CartItem> = emptyList()) {
    fun add(item: CartItem): OrderCart = copy(items = (items + item).takeLast(12))
    fun remove(id: String): OrderCart = copy(items = items.filterNot { it.id == id })
    fun removeAt(oneBasedIndex: Int): OrderCart =
        if (oneBasedIndex in 1..items.size) copy(items = items.filterIndexed { i, _ -> i != oneBasedIndex - 1 }) else this
    fun replaceAt(oneBasedIndex: Int, item: CartItem): OrderCart =
        if (oneBasedIndex in 1..items.size) copy(items = items.mapIndexed { i, old -> if (i == oneBasedIndex - 1) item else old })
        else add(item)

    fun totalEstimateRub(): String? {
        if (items.isEmpty() || items.any { it.estimateRub == null }) return null
        val sum = items.mapNotNull { it.estimateRub?.replace(',', '.')?.toBigDecimalOrNull() }
        if (sum.size != items.size) return null
        return sum.reduce(BigDecimal::add).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }

    fun summary(): String = buildString {
        appendLine("Корзина заказа (${items.size} поз.):")
        items.forEachIndexed { idx, item -> appendLine(item.lineSummary(idx + 1)) }
        totalEstimateRub()?.let { appendLine("\nПредварительный итог по корзине: $it ₽.") }
            ?: appendLine("\nИтоговую стоимость по всем позициям подтвердит менеджер.")
    }.trim()

    fun toPendingOrder(resolvedFiles: List<TelegramAttachment>): PendingOrder {
        val title = items.joinToString(" + ") { it.product }.take(90).ifBlank { "Комплексный заказ" }
        val text = "Комплексная заявка из корзины\n\n" + items.mapIndexed { idx, item ->
            buildString {
                appendLine("${idx + 1}. Изделие: ${item.product}")
                appendLine("Тираж: ${item.quantity}")
                if (item.details.isNotBlank()) appendLine(item.details)
                item.estimateRub?.let { appendLine("Ориентир по прайсу: $it ₽") }
            }.trim()
        }.joinToString("\n\n")
        return PendingOrder(
            text = text,
            title = title,
            estimateRub = totalEstimateRub(),
            files = resolvedFiles.distinctBy { it.fileId }.take(8),
            estimateDeliveredAt = System.currentTimeMillis().takeIf { totalEstimateRub() != null }
        )
    }
}

internal fun ResponseHandler.addDraftToCart(bot: Bot, chatId: Long, draftId: String) {
    val draft = aiDrafts[chatId]?.takeIf { it.id == draftId } ?: return
    val current = orderCarts[chatId] ?: OrderCart()
    val updated = current.add(CartItem(draft.product, draft.quantity, draft.details, draft.estimateRub, draft.files))
    orderCarts[chatId] = updated
    aiDrafts.forget(chatId)
    showCart(bot, chatId, prefix = "Добавил «${draft.product}» в корзину. Можете написать следующую позицию или оформить всё сразу.\n\n")
}

internal fun ResponseHandler.showCart(bot: Bot, chatId: Long, prefix: String = "") {
    val cart = orderCarts[chatId]?.takeIf { it.items.isNotEmpty() }
    if (cart == null) {
        sendOrEditMessage(bot, chatId, "Корзина пока пуста. Опишите изделие в чате — подготовлю расчёт и черновик.",
            keyboardFactory.aiChat(), editPrevious = false, markdown = false)
        return
    }
    val buttons = buildList {
        add(listOf(orderButton("Оформить всю корзину (${cart.items.size})", "cart:checkout")))
        cart.items.forEachIndexed { idx, item ->
            add(listOf(orderButton("Убрать ${idx + 1}. ${item.product.take(24)}", "cart:del:${item.id}")))
        }
        add(listOf(orderButton("Очистить корзину", "cart:clear"), orderButton("‹ Консультация", "start_chat")))
    }
    sendOrEditMessage(bot, chatId, prefix + cart.summary(), InlineKeyboardMarkup.create(buttons), editPrevious = false, markdown = false)
}

internal fun ResponseHandler.removeCartItem(bot: Bot, chatId: Long, itemId: String) {
    val cart = orderCarts[chatId]?.remove(itemId) ?: return
    if (cart.items.isEmpty()) orderCarts.forget(chatId) else orderCarts[chatId] = cart
    showCart(bot, chatId)
}

internal fun ResponseHandler.clearCart(bot: Bot, chatId: Long) {
    orderCarts.forget(chatId)
    sendOrEditMessage(bot, chatId, "Корзина очищена. Можете начать новый расчёт.", keyboardFactory.aiChat(), editPrevious = false, markdown = false)
}

internal fun ResponseHandler.checkoutCart(bot: Bot, chatId: Long) {
    val cart = orderCarts[chatId]?.takeIf { it.items.isNotEmpty() } ?: return
    val allFileIds = cart.items.flatMap { it.files }.distinct()
    val resolved = resolveFiles(chatId, allFileIds)
    orderCarts.forget(chatId)
    beginOrder(bot, chatId, cart.toPendingOrder(resolved))
}
