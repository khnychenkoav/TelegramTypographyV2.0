package com.azarin.typography.bot

import com.azarin.typography.desktop.PrintDimensions
import com.azarin.typography.desktop.TelegramAttachment
import com.github.kotlintelegrambot.Bot
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

private val noPreference = Regex(
    """(?iuU)(?:ничего конкретного|без разницы|любой(?:\s+норм)?|главное[^.]{0,40}(?:красиво|бюджет)|на (?:ваше|тво[её]|твой) усмотрение|на ваш выбор|как (?:лучше|скажешь|хочешь)|что (?:посоветуешь|предложишь))"""
)
private val filmMaterialPattern = Regex("""(?iu)пленк|плёнк|самокл|orajet|винил""")
private val bannerMaterialPattern = Regex("""(?iu)баннер|ткан""")
private val filmFollowUp = Regex("""(?iu)сказал|можно|бюджет|подходит|давай|хочу""")

private val recommendationSizes = mapOf(
    Product.POSTERS to listOf(PrintDimensions(297.0, 420.0, null), PrintDimensions(210.0, 297.0, null)),
    Product.LEAFLETS to listOf(
        PrintDimensions(210.0, 297.0, null),
        PrintDimensions(148.0, 210.0, null),
        PrintDimensions(105.0, 148.0, null)
    ),
    Product.POSTCARDS to listOf(PrintDimensions(105.0, 148.0, null), PrintDimensions(148.0, 210.0, null)),
    Product.CARDS to listOf(PrintDimensions(90.0, 50.0, null))
)

private fun formatLabel(dimensions: PrintDimensions): String {
    val width = dimensions.widthMm ?: return "выбранный формат"
    val height = dimensions.heightMm ?: return "выбранный формат"
    return when {
        width == 297.0 && height == 420.0 -> "A3"
        width == 210.0 && height == 297.0 -> "A4"
        width == 148.0 && height == 210.0 -> "A5"
        width == 105.0 && height == 148.0 -> "A6"
        else -> "${width.toInt()}×${height.toInt()} мм"
    }
}

private fun mmText(value: Double?): String =
    value?.let { if (it % 1.0 == 0.0) it.toInt().toString() else String.format(Locale.ROOT, "%.1f", it) } ?: "?"

internal fun ResponseHandler.localPrintAdvice(
    bot: Bot,
    chatId: Long,
    text: String,
    project: ProjectFacts,
    editing: WorkOrder?,
    activeDraft: AiOrderDraft?,
    files: List<TelegramAttachment>,
    history: MutableList<Pair<String, String>>
): Boolean {
    if (editing != null || activeDraft != null || files.isNotEmpty()) return false
    val product = project.product ?: return false
    val quantity = project.quantity ?: return false
    if (project.format() != null) return false
    val budget = project.budget
    val delegated = delegatesChoices(text) || noPreference.containsMatchIn(text)
    return when (project.material) {
        MaterialChoice.FILM -> {
            if (!delegated && !filmMaterialPattern.containsMatchIn(text) && !filmFollowUp.containsMatchIn(text)) false
            else filmAdvice(bot, chatId, text, product, quantity, budget, history)
        }
        MaterialChoice.BANNER -> if (delegated) bannerAdvice(bot, chatId, text, product, quantity, budget, history) else false
        else -> if (delegated && budget != null) paperBudgetAdvice(bot, chatId, text, project, budget, history) else false
    }
}

private fun ResponseHandler.paperBudgetAdvice(
    bot: Bot,
    chatId: Long,
    text: String,
    project: ProjectFacts,
    budget: Int,
    history: MutableList<Pair<String, String>>
): Boolean {
    val product = project.product ?: return false
    val quantity = project.quantity ?: return false
    val sizes = recommendationSizes[product] ?: return false
    val options = sizes.mapNotNull { dimensions ->
        val result = pricing.quotePaperPrint(
            OrderParametersInChat(0, product.title, quantity, dimensions.widthMm, dimensions.heightMm, "мелованная бумага 200–300 г/м²", true),
            1
        )
        val amount = result.completeAmount?.replace(',', '.')?.toBigDecimalOrNull()
        if (result.calculated && amount != null) Triple(dimensions, result, amount) else null
    }
    if (options.isEmpty()) return false
    val cap = BigDecimal.valueOf(budget.toLong())
    val fitting = options.filter { it.third <= cap }
    val chosen = fitting.maxByOrNull { (it.first.widthMm ?: 0.0) * (it.first.heightMm ?: 0.0) }
        ?: options.minByOrNull { it.third } ?: return false
    val label = formatLabel(chosen.first)
    val intro = if (chosen.third <= cap)
        "Для $quantity ${product.title} предлагаю $label (${mmText(chosen.first.widthMm)}×${mmText(chosen.first.heightMm)} мм), " +
            "мелованная бумага 200–300 г/м², полноцветная печать с одной стороны. Это укладывается в бюджет $budget ₽."
    else
        "В бюджет $budget ₽ самый близкий вариант — $label (${mmText(chosen.first.widthMm)}×${mmText(chosen.first.heightMm)} мм). " +
            "Он немного дороже; можно уменьшить формат или отказаться от отделки."
    val body = "$intro\n\n${chosen.second.text}\n\nМакет уже есть или нужен дизайн? Если формат не подходит, предложу другой."
    aiOffers[chatId] = AiQuoteOffer(chosen.third.stripTrailingZeros().toPlainString(), chosen.second.text.take(1600), quantity.toString())
    rememberTurn(chatId, history, text, body)
    audit.request(orders.scope, chatId, "Рекомендация по бюджету", body.take(2600))("Рекомендация отправлена", body.take(1200))
    sendOrEditMessage(bot, chatId, body, keyboardFactory.aiChat(), editPrevious = false, markdown = false)
    return true
}

private fun ResponseHandler.filmAdvice(
    bot: Bot,
    chatId: Long,
    text: String,
    product: Product,
    quantity: Int,
    budget: Int?,
    history: MutableList<Pair<String, String>>
): Boolean {
    val sizes = recommendationSizes[product].orEmpty().ifEmpty {
        listOf(PrintDimensions(297.0, 420.0, null), PrintDimensions(210.0, 297.0, null))
    }
    val custom = pricing.customAreaItem(filmMaterialPattern)
    val cap = budget?.let { BigDecimal.valueOf(it.toLong()) }
    val options = if (custom == null) emptyList() else sizes.mapNotNull { dimensions ->
        val width = dimensions.widthMm ?: return@mapNotNull null
        val height = dimensions.heightMm ?: return@mapNotNull null
        val quote = pricing.quoteArea(custom, width, height, quantity)
        val amount = quote.completeAmount?.replace(',', '.')?.toBigDecimalOrNull()
        if (quote.calculated && amount != null) Triple(dimensions, quote, amount) else null
    }
    if (options.isNotEmpty()) {
        val fitting = cap?.let { limit -> options.filter { it.third <= limit } } ?: options
        val chosen = (fitting.maxByOrNull { (it.first.widthMm ?: 0.0) * (it.first.heightMm ?: 0.0) }
            ?: options.minByOrNull { it.third }) ?: return false
        val body = "Для $quantity ${product.title} на самоклеящейся пленке предлагаю ${formatLabel(chosen.first)} " +
            "(${mmText(chosen.first.widthMm)}×${mmText(chosen.first.heightMm)} мм).\n\n${chosen.second.text}\n\n" +
            "Макет уже есть или нужен дизайн?"
        aiOffers[chatId] = AiQuoteOffer(chosen.third.stripTrailingZeros().toPlainString(), chosen.second.text.take(1600), quantity.toString())
        rememberTurn(chatId, history, text, body)
        audit.request(orders.scope, chatId, "Рекомендация по пленке", body.take(2600))("Рекомендация отправлена", body.take(1200))
        sendOrEditMessage(bot, chatId, body, keyboardFactory.aiChat(), editPrevious = false, markdown = false)
        return true
    }
    val dimensions = sizes.firstOrNull() ?: return false
    val width = dimensions.widthMm ?: return false
    val height = dimensions.heightMm ?: return false
    val area = pricing.materialArea(width, height, quantity).setScale(2, RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString().replace('.', ',')
    val filmKey = pricing.defaultFilmKey()
    val rate = pricing.materialRate(filmKey)
    val cost = pricing.materialCost(filmKey, width, height, quantity)
    val paper = pricing.quotePaperPrint(
        OrderParametersInChat(0, product.title, quantity, width, height, "мелованная бумага 200–300 г/м²", true),
        1
    )
    val body = buildString {
        append("Самоклеящуюся пленку можно. Для $quantity ${product.title} ${formatLabel(dimensions)} ")
        append("(${mmText(width)}×${mmText(height)} мм) нужно около $area м² пленки Orajet.")
        if (rate != null && cost != null) {
            append(" Материал по прайсу — ${mmText(rate)} ₽/м², то есть около $cost ₽ только за пленку.")
        }
        append(" Ставки печати по пленке в прайсе нет, поэтому итоговую сумму подтвердит менеджер.")
        if (budget != null && paper.calculated && paper.completeAmount != null) {
            append("\n\nДля сравнения: на мелованной бумаге ${formatLabel(dimensions)} $quantity шт. — ")
            append("${paper.completeAmount} ₽, это в бюджете.")
        }
        append("\n\nМогу передать заявку менеджеру на пленку или оформить бумажный вариант. Какой выбрать?")
    }
    aiOffers.forget(chatId)
    rememberTurn(chatId, history, text, body)
    audit.request(orders.scope, chatId, "Рекомендация по пленке", body.take(2600))("Рекомендация отправлена", body.take(1200))
    sendOrEditMessage(bot, chatId, body, keyboardFactory.aiChat(), editPrevious = false, markdown = false)
    return true
}

private fun ResponseHandler.bannerAdvice(
    bot: Bot,
    chatId: Long,
    text: String,
    product: Product,
    quantity: Int,
    budget: Int?,
    history: MutableList<Pair<String, String>>
): Boolean {
    val custom = pricing.customAreaItem(bannerMaterialPattern)
    if (custom != null) {
        val quote = pricing.quoteArea(custom, 297.0, 420.0, quantity)
        if (quote.calculated) {
            val body = "Для $quantity ${product.title} на баннерной ткани предлагаю A3 (297×420 мм).\n\n${quote.text}\n\n" +
                "Макет уже есть или нужен дизайн?"
            rememberTurn(chatId, history, text, body)
            audit.request(orders.scope, chatId, "Рекомендация по баннеру", body.take(2600))("Рекомендация отправлена", body.take(1200))
            sendOrEditMessage(bot, chatId, body, keyboardFactory.aiChat(), editPrevious = false, markdown = false)
            return true
        }
    }
    val paper = pricing.quotePaperPrint(
        OrderParametersInChat(0, product.title, quantity, 297.0, 420.0, "мелованная бумага 200–300 г/м²", true),
        1
    )
    val comparison = if (paper.calculated && paper.completeAmount != null)
        " Для сравнения, на мелованной бумаге A3 $quantity шт. — ${paper.completeAmount} ₽."
    else ""
    val body = "Баннерную ткань можно обсудить, но в прайсе нет ставки за м² для этого материала. " +
        "Могу передать параметры менеджеру для расчёта.$comparison"
    rememberTurn(chatId, history, text, body)
    audit.request(orders.scope, chatId, "Рекомендация по баннеру", body.take(2600))("Рекомендация отправлена", body.take(1200))
    sendOrEditMessage(bot, chatId, body, keyboardFactory.aiChat(), editPrevious = false, markdown = false)
    return true
}
