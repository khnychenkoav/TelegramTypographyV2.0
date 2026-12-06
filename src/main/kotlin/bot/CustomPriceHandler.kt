package com.azarin.typography.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.serialization.Serializable
import com.azarin.typography.desktop.CustomPriceItem
import com.azarin.typography.desktop.DialogState
import com.azarin.typography.desktop.LocalDatabase
import java.math.BigDecimal

internal class CustomPriceHandler(private val items: List<CustomPriceItem>, db: LocalDatabase? = null, scope: String = "") {
    private data class Selection(val item: CustomPriceItem, val page: Int, val quantity: BigDecimal? = null)
    @Serializable private data class Snapshot(val item: String, val page: Int, val quantity: String?)
    private val picks = DialogState(db, scope, "custom-price", Snapshot.serializer())

    private fun load(chat: Long): Selection? {
        val saved = picks[chat] ?: return null
        val item = items.firstOrNull { it.id == saved.item } ?: return null
        return Selection(item, saved.page, saved.quantity?.toBigDecimalOrNull())
    }

    private fun save(chat: Long, selected: Selection) {
        picks[chat] = Snapshot(selected.item.id, selected.page, selected.quantity?.toPlainString())
    }

    fun clear(chat: Long) {
        picks.forget(chat)
    }

    fun callback(chat: Long, data: String, show: (String, InlineKeyboardMarkup) -> Unit, beginOrder: (PendingOrder) -> Unit): Boolean {
        if (!data.startsWith("price:")) return false
        val args = data.split(':')
        when (args.getOrNull(1)) {
            "list" -> {
                clear(chat)
                showPage(args.getOrNull(2)?.toIntOrNull() ?: 0, show)
            }
            "item" -> {
                val item = items.firstOrNull { it.id == args.getOrNull(2) } ?: return true
                val page = args.getOrNull(3)?.toIntOrNull() ?: 0
                val selection = Selection(item, page, BigDecimal.ONE.takeIf { item.isFixed })
                save(chat, selection)
                render(selection, show)
            }
            "order" -> {
                val selected = load(chat)?.takeIf { it.item.id == args.getOrNull(2) } ?: return true
                val quantity = selected.quantity ?: return true
                beginOrder(PendingOrder("Новая заявка по прайсу\n\n${selected.item.quote(quantity)}",
                    estimateRub = selected.item.amount(quantity).toPlainString()))
            }
        }
        return true
    }

    fun text(chat: Long, body: String, show: (String, InlineKeyboardMarkup) -> Unit, onQuote: () -> Unit): Boolean {
        val selected = load(chat) ?: return false
        if (selected.item.isFixed) return false
        val quantity = selected.item.quantity(body)
        if (quantity == null) {
            render(selected, show, if (selected.item.isWhole) "Введите целое положительное число."
                else "Введите положительное число с точностью до трёх знаков после запятой.")
        } else {
            val updated = selected.copy(quantity = quantity)
            save(chat, updated)
            onQuote()
            render(updated, show)
        }
        return true
    }

    private fun showPage(requested: Int, show: (String, InlineKeyboardMarkup) -> Unit) {
        val pages = items.chunked(4)
        if (pages.isEmpty()) return
        val page = requested.coerceIn(pages.indices)
        val options = buildList {
            pages[page].forEach { add(button(it.name, "price:item:${it.id}:$page")) }
            if (page > 0) add(button("Предыдущие позиции", "price:list:${page - 1}"))
            if (page < pages.lastIndex) add(button("Следующие позиции", "price:list:${page + 1}"))
            add(main())
        }
        show("Выберите позицию прайса · ${page + 1}/${pages.size}", buttons(options))
    }

    private fun render(selection: Selection, show: (String, InlineKeyboardMarkup) -> Unit, hint: String = "") {
        val item = selection.item
        val actions = buildList {
            if (selection.quantity != null) add(button("Отправить заявку", "price:order:${item.id}"))
            add(button("К списку позиций", "price:list:${selection.page}"))
            add(main())
        }
        val detail = selection.quantity?.let(item::quote) ?: listOf(
            item.name, item.description, "${item.price} ₽ / ${item.unitLabel}", item.quantityHint
        ).filter(String::isNotBlank).joinToString("\n\n")
        show(listOf(hint, detail).filter(String::isNotBlank).joinToString("\n\n"), buttons(actions))
    }

    private fun button(label: String, data: String) = InlineKeyboardButton.CallbackData(label, data)
    private fun buttons(rows: List<InlineKeyboardButton>) = InlineKeyboardMarkup.create(rows.map(::listOf))
    private fun main() = button("‹ Услуги и цены", "menu:shop")
}
