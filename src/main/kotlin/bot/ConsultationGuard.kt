package com.azarin.typography.bot

import com.azarin.typography.bot.ResponseHandler.Companion.PRICE_INTENT
import com.azarin.typography.bot.ResponseHandler.Companion.UNVERIFIED_MONEY
import java.math.BigDecimal

private fun moneyValue(text: String): BigDecimal? =
    Regex("""\d[\d\s\u00a0.,]*""").find(text)?.value
        ?.replace(Regex("""[\s\u00a0]"""), "")
        ?.replace(',', '.')
        ?.toBigDecimalOrNull()

/** A cloud reply may repeat a price that the local calculator or catalog already confirmed. */
internal fun containsUnverifiedMoney(text: String, knownAmounts: Collection<String?>): Boolean {
    val known = knownAmounts.filterNotNull().mapNotNull(::moneyValue).map { it.stripTrailingZeros() }.toSet()
    return UNVERIFIED_MONEY.findAll(text).any { match ->
        val value = moneyValue(match.value)?.stripTrailingZeros() ?: return@any true
        value !in known
    }
}

/** Keeps useful advice but removes sentences with a price that the price list did not confirm. */
internal fun stripUnverifiedMoney(text: String, knownAmounts: Collection<String?>): String =
    text.split(Regex("""(?<=[.!?])\s+|\n+"""))
        .filterNot { containsUnverifiedMoney(it, knownAmounts) }
        .joinToString(" ")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

internal fun pricingGrounded(
    project: ProjectFacts,
    turns: List<String>,
    lines: List<PricingLine>,
    options: List<PricingOption>,
    assistantTurns: List<String> = emptyList()
): Boolean {
    val all = lines + options.flatMap { it.lines }
    if (all.isEmpty()) return true
    if (all.any { it.type in setOf("custom", "scenario", "material_check") }) return true
    if (project.product != null || project.format() != null) return true
    if (Product.entries.any { product -> turns.any { product.pattern.containsMatchIn(it) } }) return true
    if (assistantTurns.isNotEmpty()) return true
    return false
}

private val corruptedAnswer = Regex(
    """(?iuU)азиатск\p{L}*\s+язык|недопустим\p{L}*\s+упоминани|[А-Яа-яЁё][A-Z]{2,}|[A-Z]{2,}[А-Яа-яЁё]"""
)

internal fun isCorruptedAnswer(text: String): Boolean = corruptedAnswer.containsMatchIn(text)

internal fun isTruncatedPlainReply(reply: AiReply): Boolean {
    if (reply.pricing != null || reply.checkPrice != null || reply.options.isNotEmpty() ||
        reply.order != null || reply.lookup != null || reply.handoff != null ||
        reply.prototype != null || reply.cart != null || reply.preferredName != null || reply.malformed) return false
    val t = reply.text.trim()
    return t.length in 1..10 && !t.endsWith('.') && !t.endsWith('!') && !t.endsWith('?')
}

private val falsePrototypePromise = Regex(
    """(?iuU)(?:готовлю|делаю|генерирую|отправляю|сейчас\s+пришлю|скоро\s+покажу|уже\s+в\s+работе)[^.\n]{0,60}(?:макет|прототип|эскиз|картинк|изображен)|(?:макет|прототип|эскиз)[^.\n]{0,40}(?:уже\s+в\s+работе|скоро\s+покажу|сейчас\s+пришлю|готовлю)"""
)

/** Detects when a text LLM pretends to be generating an image instead of invoking the prototype action. */
internal fun looksLikeFalsePrototypePromise(text: String): Boolean =
    falsePrototypePromise.containsMatchIn(text)

private val falsePricePromise = Regex(
    """(?iuU)(?:сейчас|минуту|секунду|подождите|дайте\s+секунду)[^.\n]{0,40}(?:посчита|рассчита|провер|прикин)[^.\n]{0,50}(?:стоимост|цен|прайс|расч[её]т|сумм|комплект|тираж)|(?:посчитаю|рассчитаю|проверю)\s+(?:точн\p{L}*\s+)?(?:стоимост|цен|расч[её]т)[^.\n]{0,40}(?:по\s+прайс|для\s+вас|комплект)"""
)

/** Detects when an LLM promises to calculate a price in plain text instead of calling pricing/check_price or returning figures. */
internal fun looksLikeFalsePricePromise(text: String): Boolean =
    falsePricePromise.containsMatchIn(text) && !text.contains('₽') && !Regex("""(?iu)\b\d[\d\s\u00a0]{2,}\s*(?:руб|р\.)""").containsMatchIn(text)

private val leadingGreeting = Regex(
    """(?iu)^(?:здравствуйте|добрый\s+(?:день|вечер)|доброе\s+утро)(?:,\s*[А-ЯЁ][а-яё-]+)?[!.,]\s+"""
)

/** Removes repetitive greetings in ongoing multi-turn dialogues while keeping single-word greetings intact. */
internal fun stripRepeatedGreeting(text: String, hasHistory: Boolean): String {
    if (!hasHistory || text.isBlank()) return text
    val stripped = leadingGreeting.replaceFirst(text.trimStart(), "")
    return if (stripped.length >= 12) stripped.replaceFirstChar { it.uppercaseChar() } else text
}

internal fun contextualClarification(text: String, history: MutableList<Pair<String, String>>): String {
    val previous = synchronized(history) { history.lastOrNull()?.first.orEmpty() }
    if (text.trim().equals("параметры", true)) {
        return "Хорошо, сохраним согласованные параметры. Проверю, какую технологию и цену можно предложить для них."
    }
    val wasPricing = PRICE_INTENT.containsMatchIn(previous)
    if (wasPricing || PRICE_INTENT.containsMatchIn(text)) {
        return "Продолжим расчёт. Сохраню уже названные параметры. Если есть готовый макет или выбранный материал, их можно добавить сюда."
    }
    return "Я здесь. Продолжим с текущей задачей. Могу проверить параметры, сравнить варианты или подготовить заявку."
}
