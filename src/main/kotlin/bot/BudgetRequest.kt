package com.azarin.typography.bot

private val budgetPrompt = Regex("""(?iuU)\b(?:до|бюджет(?:ом)?\s*[:—-]?|не (?:дороже|больше)|максимум|уложиться\s+в|предел)\s+(\d(?:[\d \u00a0]*\d)?|одн[ойау]|дв[ау]х?|тр[еиё]х?|четыр[её]х?|пят[ьи]|шест[ьи]|сем[ьи]|восьм[ьи]|девят[ьи])\s*(тыс\.?|тысяч\p{L}*|₽|руб\p{L}*\.?)?""")
private val selects = Regex("""(?iuU)\b(?:подбер|подбира|выбер|выбира|предлож|посовет|порекоменду)\p{L}*|сам\p{L}*\s+(?:деш[её]в|бюджет|выбери|подбери)|поэконом|подешевле""")
private val keyrings = Regex("""(?iuU)\bбрел(?:ок|к)\p{L}*""")
private val acrylic = Regex("""(?iuU)\bакрил\p{L}*""")
private val keyringCount = Regex("""(?iuU)(\d{1,5})\s*(?:шт\.?\s*)?брел(?:ок|к)\p{L}*|брел(?:ок|к)\p{L}*.{0,30}?(\d{1,5})\s*(?:шт\b|штук)""")

internal fun customerBudget(text: String): Int? {
    val match = budgetPrompt.findAll(text).lastOrNull() ?: return null
    val raw = match.groupValues[1].lowercase().filterNot(Char::isWhitespace)
    val unit = match.groupValues[2].lowercase()
    if (unit.isBlank() && Regex("""(?iuU)^\s*(?:шт\b|штук|экз|см\b|мм\b|час|дн|процент)""")
            .containsMatchIn(text.substring(match.range.last + 1))) return null
    val base = raw.toIntOrNull() ?: when {
        raw.startsWith("одн") -> 1
        raw.startsWith("дв") -> 2
        raw.startsWith("тр") -> 3
        raw.startsWith("четыр") -> 4
        raw.startsWith("пят") -> 5
        raw.startsWith("шест") -> 6
        raw.startsWith("сем") -> 7
        raw.startsWith("восьм") -> 8
        raw.startsWith("девят") -> 9
        else -> return null
    }
    if (unit.isBlank() && base < 100) return null
    return (base.toLong() * if (unit.startsWith("тыс")) 1000 else 1).takeIf { it in 1..100_000_000 }?.toInt()
}

internal fun delegatesChoices(text: String) = selects.containsMatchIn(text)

internal data class AcrylicKeyringRequest(val quantity: Int, val budget: Int?, val dimensions: com.azarin.typography.desktop.PrintDimensions?)

internal fun acrylicKeyringRequest(text: String, recent: List<String>): AcrylicKeyringRequest? {
    if (!delegatesChoices(text) && customerBudget(text) == null) return null
    val source = (recent + text).lastOrNull { keyrings.containsMatchIn(it) && acrylic.containsMatchIn(it) } ?: return null
    val next = (recent + text).dropWhile { it != source }
    if (next.any { it != source && Regex("""(?iu)нов\p{L}*\s+(?:проект|заказ)|(?:вместо|не нужны)\s+брел""").containsMatchIn(it) }) return null
    val count = next.asReversed().firstNotNullOfOrNull {
        keyringCount.find(it)?.groupValues?.drop(1)?.firstOrNull { part -> part.isNotBlank() }?.toIntOrNull()
    }?.takeIf { it > 0 } ?: return null
    val dimensionalTurn = next.lastOrNull {
        Regex("""(?iu)\d+\s*[xх×]\s*\d+|(?:диаметр|круг)\s*[:—-]?\s*\d+|(?:Ø|⌀)\s*\d+""").containsMatchIn(it)
    }
    val dimensions = dimensionalTurn?.let { com.azarin.typography.desktop.parsePrintDimensions(it, defaultMillimetres = true) }
    return AcrylicKeyringRequest(count, next.mapNotNull(::customerBudget).lastOrNull(), dimensions)
}
