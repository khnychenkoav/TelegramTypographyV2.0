package com.azarin.typography.bot

import com.azarin.typography.calculation.digitalLayout
import com.azarin.typography.desktop.DialogState
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.parsePrintDimensions
import kotlinx.serialization.Serializable
import java.math.BigDecimal

internal val orderCode = Regex("""(?iuU)\bAZ[- ]?0*([1-9]\d{0,11})(?!\d)""")
private val productField = Regex("""(?imu)^(?:Изделие|Продукт):\h*([^\r\n]+)""")
private val countField = Regex("""(?imu)^\h*(?:Тираж|Количество):\h*(\d{1,6})\b""")
private val portrait = Regex("""(?iuU)\b(?:постер|плакат)\p{L}*\b""")
private val stockPaper = Regex("""(?iuU)\bбумаг\p{L}*|\b(?:мелованн|матов)\p{L}*\s+бумаг""")
private val differentStock = Regex("""(?iuU)\b(?:пвх|холст\p{L}*|акрил\p{L}*|пенокартон\p{L}*)\b""")
private val quantity = Regex("""(?iuU)(?<!\d)(\d{1,6})\s*(?:шт(?:уки?|ук)?|экземпляр\p{L}*)\b""")
private val bareQuantity = Regex("""(?iuU)^\s*(\d{1,6})\s*[.!]?\s*$""")
private val rectangle = Regex("""(?iuU)(?<![\d.,])\d{1,5}(?:[.,]\d+)?\s*(?:[xх×*]|на)\s*\d{1,5}(?:[.,]\d+)?\s*(?:мм|см|mm|cm)?""")
private val centimetres = Regex("""(?iuU)(?:\bсм\b|\bв\s+сантиметр\p{L}*)""")
private val format = Regex("""(?iuU)(?<![\p{L}\d])[аa][0-8](?![\p{L}\d])""")
private val asksPrice = Regex("""(?iuU)сколько|стоимост|стоить|цен[ауеы]|расч[её]т|посчит|рассчит""")
private val ownOrder = Regex("""(?iuU)\b(?:мо[йяе]|моего|этот|этого|по)\s+заказ\p{L}*""")
private val newOrder = Regex("""(?iuU)\b(?:нов\p{L}*|друг\p{L}*)\s+(?:заказ|постер|плакат)\p{L}*""")
private val keepParameters = Regex("""(?iuU)^\s*(?:сохран(?:ить|яем)\s+)?параметры[.!]?\s*$|не\s+меня(?:ть|й|йте)\s+параметры""")

internal fun WorkOrder.productName(): String =
    productField.find(confirmedDetails.orEmpty())?.groupValues?.get(1)?.trim()?.take(100)
        ?: productField.find(brief)?.groupValues?.get(1)?.trim()?.take(100)
        ?: title

internal fun refersToPrice(text: String) = asksPrice.containsMatchIn(text)

@Serializable
internal data class OrderParametersInChat(
    val number: Long,
    val product: String,
    val count: Int? = null,
    val width: Double? = null,
    val height: Double? = null,
    val stock: String? = null,
    val pricing: Boolean = false
) {
    val poster get() = portrait.containsMatchIn(product)
    val fitsSheet get() = width?.let { w -> height?.let { h -> fitsDigitalSheet(w, h) } }
    fun display() = buildString {
        append(product)
        count?.let { append(" · $it шт.") }
        if (width != null && height != null) append(" · ${size(width)}×${size(height)} мм")
        stock?.let { append(" · $it") }
    }

    private fun size(value: Double) = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}

internal fun fitsDigitalSheet(width: Double, height: Double) =
    digitalLayout(1, width, height) != null

internal class OrderDiscussion(private val orders: OrderBook, db: LocalDatabase) {
    private val active = DialogState(db, orders.scope, "quote-order-parameters", OrderParametersInChat.serializer())

    fun current(chat: Long): OrderParametersInChat? = active[chat]
    fun clear(chat: Long) = active.forget(chat)

    fun select(order: WorkOrder): OrderParametersInChat {
        val existing = active[order.client]
        if (existing?.number == order.number) return existing
        val facts = OrderParametersInChat(order.number, order.productName())
        // The illustration brief can describe a completely different object from the thing to print.
        val brief = order.brief.lineSequence().filterNot { it.startsWith("Идея:", ignoreCase = true) }.joinToString("\n")
        val params = combine(facts, brief + "\n" + order.confirmedDetails.orEmpty(), explicit = false)
        active[order.client] = params
        return params
    }

    fun understand(chat: Long, text: String, recent: List<String> = emptyList()): OrderParametersInChat? {
        val number = orderCode.find(text)?.groupValues?.get(1)?.toLongOrNull()
        val previous = active[chat].takeUnless { newOrder.containsMatchIn(text) }
        val order = when {
            number != null -> orders.get(number)?.takeIf { it.client == chat && it.isOrder } ?: return null
            previous != null && previous.number != 0L -> orders.get(previous.number)?.takeIf { it.client == chat && it.isOrder } ?: return null
            ownOrder.containsMatchIn(text) -> orders.clientOrders(chat).let { list ->
                list.singleOrNull { !it.status.closed } ?: list.singleOrNull()
            } ?: return null
            else -> null
        }
        val mixedProducts = Product.entries.count { it.pattern.containsMatchIn(text) } > 1
        var state = order?.let(::select) ?: previous ?: OrderParametersInChat(0, "Постеры")
            .takeIf { !mixedProducts && portrait.containsMatchIn(text) && refersToPrice(text) } ?: return null
        if (order != null && (previous?.number != order.number || !state.pricing && refersToPrice(text))) {
            val anchor = recent.indexOfLast { orderCode.find(it)?.groupValues?.get(1)?.toLongOrNull() == order.number }
            if (anchor >= 0) recent.drop(anchor + 1).forEach { state = combine(state, it, explicit = true) }
        }
        val next = combine(state, text, explicit = true).copy(pricing = state.pricing || refersToPrice(text))
        if (next != state || order == null && previous == null) active[chat] = next
        // Don't hijack unrelated conversations after the order card has been opened.
        val changed = next.copy(pricing = state.pricing) != state
        val followup = changed || refersToPrice(text) || keepParameters.containsMatchIn(text) ||
            portrait.containsMatchIn(text) || stockPaper.containsMatchIn(text) || ownOrder.containsMatchIn(text)
        return next.takeIf { number != null || followup }
    }

    fun order(chat: Long, number: Long) = orders.get(number)?.takeIf { it.client == chat && it.isOrder }

    private fun combine(state: OrderParametersInChat, text: String, explicit: Boolean): OrderParametersInChat {
        val size = rectangle.find(text)?.value
            ?.replace(Regex("""(?iuU)\s+на\s+"""), "×")
            ?.trim()
            ?: format.find(text)?.value
        val dimensions = size?.let { parsePrintDimensions(it, defaultMillimetres = !centimetres.containsMatchIn(text)) }
        val count = if (explicit) quantity.find(text) ?: bareQuantity.matchEntire(text).takeIf { state.pricing } else countField.find(text) ?: quantity.find(text)
        val product = if (explicit && portrait.containsMatchIn(text) && !state.poster) "Постеры" else state.product
        val paper = stockPaper.containsMatchIn(text)
        val other = differentStock.find(text)?.value
        val stock = when {
            paper && other == null -> "бумага"
            !paper && other != null -> other
            else -> state.stock
        }
        return state.copy(product = product, count = count?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: state.count,
            width = dimensions?.widthMm ?: state.width, height = dimensions?.heightMm ?: state.height, stock = stock)
    }
}
