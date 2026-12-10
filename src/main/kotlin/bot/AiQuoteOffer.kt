package com.azarin.typography.bot

import kotlinx.serialization.Serializable

@Serializable
internal data class AiQuoteOffer(
    val amount: String,
    val summary: String,
    val quantity: String?,
    val lines: List<PricingLine> = emptyList(),
    val at: Long = System.currentTimeMillis(),
    val reusable: Boolean = true
) {
    fun appliesTo(draft: AiOrderDraft): Boolean {
        if (quantity == null || quantity != numericQuantity(draft.quantity)) return false
        val sides = lines.firstNotNullOfOrNull { it.sides }
        val oneSide = Regex("""(?iu)односторон|с одной стороны""").containsMatchIn(draft.details)
        val bothSides = Regex("""(?iu)двусторон|двухсторон|с двух сторон""").containsMatchIn(draft.details)
        return !(sides == 1 && bothSides || sides == 2 && oneSide)
    }
}

private val accepts = Regex("""(?iuU)\b(?:соглас(?:ен|на|ны)|устраива\p{L}*|подходит|оформля(?:ем|йте)|делаем|беру|бер[её]м|газ|погнали)\b""")
private val harmlessIdioms = Regex("""(?iuU)(?:на\s+)?100\s*%|\b(?:ничего\s+не\s+(?:меня\p{L}*|надо\s+менять)|не\s+меня(?:ем|й|йте)|без\s+изменений)\b""")
private val changes = Regex("""(?iuU)\b(?:не|но|дорог\p{L}*|дешев\p{L}*|вместо|если|измен\p{L}*|друг\p{L}*)\b|\d""")
internal fun acceptsQuote(message: String): Boolean {
    val cleaned = harmlessIdioms.replace(message, " ")
    return !changes.containsMatchIn(cleaned) &&
        (accepts.containsMatchIn(cleaned) || cleaned.trim().trimEnd('.', '!').lowercase() in setOf("да", "ок", "норм", "подходит"))
}
internal fun pausesQuote(message: String) =
    Regex("""(?iuU)^\s*(?:спасибо[,.!]?\s*)?(?:я\s+)?(?:передумал[аи]?|пока отложим|пока не надо|не оформля(?:й|йте)|давайте пока без заказа)[.! ]*$""")
        .matches(message)
internal fun numericQuantity(text: String?): String? =
    text?.let { Regex("""^\s*(\d+(?:[.,]\d+)?)""").find(it)?.groupValues?.get(1) }?.let(::rubleEstimate)
