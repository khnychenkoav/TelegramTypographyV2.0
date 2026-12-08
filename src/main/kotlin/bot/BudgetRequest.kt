package com.azarin.typography.bot

private val budgetPrompt = Regex("""(?iuU)\b(?:до|бюджет(?:ом)?\s*[:—-]?|не (?:дороже|больше)|максимум|уложиться\s+в|предел)\s+(\d(?:[\d \u00a0]*\d)?|одн[ойау]|дв[ау]х?|тр[еиё]х?|четыр[её]х?|пят[ьи]|шест[ьи]|сем[ьи]|восьм[ьи]|девят[ьи])\s*(тыс\.?|тысяч\p{L}*|₽|руб\p{L}*\.?)?""")
private val selects = Regex("""(?iuU)\b(?:подбер|подбира|выбер|выбира|предлож|посовет|порекоменду)\p{L}*|сам\p{L}*\s+(?:деш[её]в|бюджет|выбери|подбери)|поэконом|подешевле|любой(?:\s+норм)?|главное[^.]{0,40}(?:красиво|бюджет)|ничего конкретного|без разницы""")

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

internal data class CuttingBudgetRequest(
    val product: Product?, val materialPrefix: String, val budget: Int?, val quantity: Int,
    val dimensions: com.azarin.typography.desktop.PrintDimensions?, val thickness: Double?,
    val noPrint: Boolean, val needsPrint: Boolean
)

private val materialPrefixes = listOf(
    Regex("двухслойн", RegexOption.IGNORE_CASE) to "plastic_2layer_",
    Regex("акрил|оргстекл", RegexOption.IGNORE_CASE) to "acrylic_",
    Regex("фанер", RegexOption.IGNORE_CASE) to "plywood_",
    Regex("мдф", RegexOption.IGNORE_CASE) to "mdf_",
    Regex("пвх", RegexOption.IGNORE_CASE) to "pvc_",
    Regex("композит", RegexOption.IGNORE_CASE) to "composite_",
    Regex("""(?iuU)\bпэт\b""") to "pet_",
    Regex("""(?iuU)\bабс\b""") to "abs_"
)

internal fun cuttingBudgetRequest(text: String, project: ProjectFacts): CuttingBudgetRequest? {
    if (project.mixedProducts || !delegatesChoices(text) && customerBudget(text) == null) return null
    val known = project.turns.joinToString("\n")
    val material = project.turns.asReversed().firstNotNullOfOrNull { turn -> materialPrefixes.firstOrNull { it.first.containsMatchIn(turn) }?.second }
        ?: return null
    if (project.product !in setOf(Product.KEYRINGS, Product.SIGNS, Product.SHAPES) &&
        !Regex("""(?iu)резк|вырез|фрезер""").containsMatchIn(known)) return null
    val count = project.quantity ?: return null
    val thickness = Regex("""(?iu)(?:толщин\p{L}*|акрил\p{L}*|фанер\p{L}*|мдф|пвх|композит\p{L}*|пэт|абс)\s*[:—-]?\s*(\d+(?:[.,]\d+)?)\s*мм""")
        .findAll(known).lastOrNull()?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
    val selectedMaterial = when {
        material == "acrylic_" && known.contains("молочн", true) -> "acrylic_milky_"
        material == "acrylic_" && (known.contains("прозрачн", true) || project.product == Product.KEYRINGS) -> "acrylic_transparent_"
        else -> material
    }
    val printIntent = project.turns.lastOrNull { Regex("""(?iu)печать|печати|напечат|печатью|только резк|только вырез""").containsMatchIn(it) }.orEmpty()
    val noPrint = Regex("""(?iu)без печати|только резк|только вырез""").containsMatchIn(printIntent)
    return CuttingBudgetRequest(project.product, selectedMaterial, project.budget, count, project.format(allowPaperFormat = false)?.second,
        thickness, noPrint, printIntent.isNotEmpty() && !noPrint)
}
