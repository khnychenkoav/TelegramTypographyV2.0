package com.azarin.typography.desktop

internal data class PrintDimensions(val widthMm: Double?, val heightMm: Double?, val diameterMm: Double?)

private const val NUMBER = """\d{1,6}(?:[.,]\d{1,3})?"""
private const val UNIT = "(мм|см|mm|cm)"
private val rectangle = Regex("""($NUMBER)\s*(?:[xх×*]\s*|\s+)($NUMBER)\s*$UNIT?""", RegexOption.IGNORE_CASE)
private val circle = Regex("""(?:[Ø⌀]|диаметр\s*)?\s*($NUMBER)\s*$UNIT?""", RegexOption.IGNORE_CASE)
private val paperFormat = Regex("[aа]([0-8])", RegexOption.IGNORE_CASE)
private val formats = listOf(841 to 1189, 594 to 841, 420 to 594, 297 to 420, 210 to 297, 148 to 210, 105 to 148, 74 to 105, 52 to 74)

internal fun parsePrintDimensions(text: String, defaultMillimetres: Boolean): PrintDimensions? {
    fun size(input: String, unit: String): Double? {
        val scale = if (unit.equals("см", true) || unit.equals("cm", true) || unit.isEmpty() && !defaultMillimetres) 10 else 1
        return (input.replace(',', '.').toDouble() * scale).takeIf { it in 0.1..100_000.0 }
    }
    val value = text.trim()
    paperFormat.matchEntire(value)?.let {
        val (w, h) = formats[it.groupValues[1].toInt()]
        return PrintDimensions(w.toDouble(), h.toDouble(), null)
    }
    rectangle.matchEntire(value)?.let {
        val (w, h, unit) = it.destructured
        return PrintDimensions(size(w, unit) ?: return null, size(h, unit) ?: return null, null)
    }
    circle.matchEntire(value)?.let {
        val (diameter, unit) = it.destructured
        return PrintDimensions(null, null, size(diameter, unit) ?: return null)
    }
    return null
}
