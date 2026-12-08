package com.azarin.typography.bot

import com.azarin.typography.desktop.PrintDimensions
import com.azarin.typography.desktop.parsePrintDimensions

internal enum class MaterialChoice { PAPER, FILM, BANNER }

internal data class ProjectFacts(val product: Product?, val turns: List<String>) {
    val budget get() = turns.asReversed().firstNotNullOfOrNull(::customerBudget)
    val material get() = turns.asReversed().firstNotNullOfOrNull { turn ->
        when {
            filmMaterial.containsMatchIn(turn) -> MaterialChoice.FILM
            bannerMaterial.containsMatchIn(turn) -> MaterialChoice.BANNER
            paperMaterial.containsMatchIn(turn) -> MaterialChoice.PAPER
            else -> null
        }
    }
    val mixedProducts get() = turns.any { turn -> Product.entries.count { it.pattern.containsMatchIn(turn) } > 1 }
    val quantity get() = turns.asReversed().firstNotNullOfOrNull { turn ->
        explicitQuantity.find(turn)?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)?.toIntOrNull()
            ?: product?.amount?.find(turn)?.groupValues?.get(1)?.toIntOrNull()
            ?: product?.takeIf { it.pattern.containsMatchIn(turn) && thousands.containsMatchIn(turn) }?.let { 1000 }
    }?.takeIf { it in 1..100_000 }

    fun format(allowPaperFormat: Boolean = true): Pair<String, PrintDimensions>? = turns.asReversed().firstNotNullOfOrNull { turn ->
        val token = (if (allowPaperFormat) size else cutSize).findAll(turn).lastOrNull()?.value ?: return@firstNotNullOfOrNull null
        val normalized = token.uppercase().replace('A', 'А').replace('З', '3')
        (parsePrintDimensions(normalized, defaultMillimetres = true)
            ?: circle.find(normalized)?.groupValues?.get(1)?.let { parsePrintDimensions("Ø$it", defaultMillimetres = true) })
            ?.let { normalized to it }
    }

    companion object {
        private val reset = Regex("""(?iuU)\b(?:новый|другой|отдельный)\s+(?:заказ|проект)|(?:передумал|вместо)\p{L}*\s+(?:и\s+)?(?:заказ|хочу|нуж)""")
        private val filmMaterial = Regex("""(?iu)пленк|плёнк|самокл|orajet|винил""")
        private val bannerMaterial = Regex("""(?iu)баннер|ткан""")
        private val paperMaterial = Regex("""(?iu)бумаг|мелован|офсет|картон|фотобумаг""")
        private val explicitQuantity = Regex("""(?iuU)\b(?:тираж|количество)\s*(?:на\s+|до\s+|[:—-]\s*)?([1-9]\d{0,6})\b|\b([1-9]\d{0,6})\s*(?:шт\b|штук|экз)""")
        private val thousands = Regex("""(?iuU)\bтысяч(?:а|у|и|е)\s+(?:шт\.?\s*)?(?:постер|плакат|визит|открыт|листов|буклет)""")
        private val rectangle = """\d{1,5}(?:[.,]\d+)?\s*[xх×*]\s*\d{1,5}(?:[.,]\d+)?(?:\s*(?:см|мм|cm|mm))?"""
        private val round = """(?:ø|⌀|диаметр|круг)\s*[:—-]?\s*(\d{1,5}(?:[.,]\d+)?(?:\s*(?:см|мм|cm|mm))?)"""
        private val circle = Regex(round, RegexOption.IGNORE_CASE)
        private val cutSize = Regex("$rectangle|$round", RegexOption.IGNORE_CASE)
        private val size = Regex("""(?iuU)\b[аa][0-8з]\b|$rectangle|$round""")

        fun read(current: String, recent: List<String>): ProjectFacts {
            val turns = (recent + current).takeLast(12)
            val lastNew = turns.indexOfLast(reset::containsMatchIn).coerceAtLeast(0)
            val scope = turns.drop(lastNew)
            val products = scope.map { turn -> Product.entries.firstOrNull { it.pattern.containsMatchIn(turn) } }
            val currentProduct = products.lastOrNull { it != null }
            val lastChange = products.indexOfLast { it != null && it != currentProduct }
            return ProjectFacts(currentProduct, scope.drop(lastChange + 1))
        }
    }
}

internal data class PaperPrintRequest(
    val product: Product, val quantity: Int, val format: String, val dimensions: PrintDimensions,
    val monochrome: Boolean, val sides: Int, val material: String?
)

private val ordering = Regex("""(?iu)оформ|заявк|закаж|нужен заказ|хочу заказать""")
private val monochrome = Regex("""(?iu)ч[её]рно[\s-]*бел|ч\s*/\s*б""")
private val color = Regex("""(?iuU)\bцветн\p{L}*|полноцвет\p{L}*""")
private val oneSide = Regex("""(?iu)односторон|с одной стороны""")
private val twoSides = Regex("""(?iu)двусторон|двухсторон|с двух сторон|с обеих сторон""")
private val notPaper = Regex("""(?iu)не\s+на\s+бумаг|пенокартон|винил|холст|пл[её]нк|акрил|пвх|баннерн|самокле""")
private val paperStock = Regex("""(?iu)(?:мелован|офсет|дизайнер|крафт|самая простая бумага)\p{L}*(?:\s+бумаг\p{L}*|\s+картон\p{L}*)?(?:\s+\d{2,3}\s*г(?:\s*/\s*м²)?)?""")
private val noArtwork = Regex("""(?iuU)\b(?:нет\s+(?:готового\s+)?(?:макета|дизайна)|(?:макет|дизайн)\s+(?:не готов|ещё не сделан))""")

internal fun paperPrintRequest(current: String, project: ProjectFacts): PaperPrintRequest? {
    if (project.mixedProducts || !ordering.containsMatchIn(current) && !suppliedArtwork.containsMatchIn(current)) return null
    val product = project.product?.takeIf { it.sizeHint != null && it != Product.BOOKLETS } ?: return null
    val artwork = project.turns.lastOrNull {
        suppliedArtwork.containsMatchIn(it) || asksForDesign.containsMatchIn(it) || noArtwork.containsMatchIn(it)
    } ?: return null
    if (project.turns.none(ordering::containsMatchIn) || !suppliedArtwork.containsMatchIn(artwork) ||
        noArtwork.containsMatchIn(artwork) || asksForDesign.containsMatchIn(artwork) || project.turns.any(notPaper::containsMatchIn)) return null
    val count = project.quantity ?: return null
    val (format, dimensions) = project.format() ?: return null
    if (dimensions.diameterMm != null) return null
    val latestColor = project.turns.lastOrNull { monochrome.containsMatchIn(it) || color.containsMatchIn(it) } ?: return null
    val latestSides = project.turns.lastOrNull { oneSide.containsMatchIn(it) || twoSides.containsMatchIn(it) }
    val sides = when {
        latestSides?.let(twoSides::containsMatchIn) == true -> 2
        latestSides != null || !product.needsSides -> 1
        else -> return null
    }
    val material = project.turns.asReversed().firstNotNullOfOrNull { paperStock.find(it)?.value }
    return PaperPrintRequest(product, count, format, dimensions, monochrome.containsMatchIn(latestColor), sides, material)
}
