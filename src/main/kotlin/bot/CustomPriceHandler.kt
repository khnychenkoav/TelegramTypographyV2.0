package org.example.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import org.example.desktop.CustomPriceItem
import org.example.desktop.PriceUnit
import java.math.BigDecimal

class CustomPriceHandler(private val items: List<CustomPriceItem>) {
    private data class Selection(val item: CustomPriceItem, val page: Int, val quantity: BigDecimal? = null)
    private val picks = mutableMapOf<Long, Selection>()

    fun clear(chat: Long) {
        picks.remove(chat)
    }

    fun callback(chat: Long, data: String, show: (String, InlineKeyboardMarkup) -> Unit, deliver: (String) -> Boolean): Boolean {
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
                val selection = Selection(item, page, BigDecimal.ONE.takeIf { item.unit == PriceUnit.ORDER })
                picks[chat] = selection
                render(selection, show)
            }
            "order" -> {
                val selected = picks[chat]?.takeIf { it.item.id == args.getOrNull(2) } ?: return true
                val quantity = selected.quantity ?: return true
                if (deliver("Новая заявка по прайсу\n\n${selected.item.quote(quantity)}")) {
                    clear(chat)
                    show("Заявка отправлена. Менеджер подтвердит цену и сроки.", buttons(listOf(main())))
                } else render(selected, show, "Заявка пока не доставлена. Попробуйте ещё раз.")
            }
        }
        return true
    }

    fun text(chat: Long, body: String, show: (String, InlineKeyboardMarkup) -> Unit, onQuote: () -> Unit): Boolean {
        val selected = picks[chat] ?: return false
        if (selected.item.unit == PriceUnit.ORDER) return false
        val quantity = selected.item.quantity(body)
        if (quantity == null) {
            render(selected, show, if (selected.item.unit.isWhole) "Введите целое положительное число."
                else "Введите положительное число с точностью до трёх знаков после запятой.")
        } else {
            val updated = selected.copy(quantity = quantity)
            picks[chat] = updated
            onQuote()
            render(updated, show)
        }
        return true
    }

    private fun showPage(requested: Int, show: (String, InlineKeyboardMarkup) -> Unit) {
        val pages = items.chunked(8)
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
            item.name, item.description, "${item.price} ₽ / ${item.unit.label}", item.unit.quantityHint
        ).filter(String::isNotBlank).joinToString("\n\n")
        show(listOf(hint, detail).filter(String::isNotBlank).joinToString("\n\n"), buttons(actions))
    }

    private fun button(label: String, data: String) = InlineKeyboardButton.CallbackData(label, data)
    private fun buttons(rows: List<InlineKeyboardButton>) = InlineKeyboardMarkup.create(rows.map(::listOf))
    private fun main() = button("Главное меню", KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK)
}
