package com.azarin.typography.calculation

import kotlin.math.ceil
import kotlin.math.floor

internal data class DigitalLayout(val pieces: Int, val perSheet: Int, val widthMm: Double, val heightMm: Double) {
    val sheets get() = ceil(pieces.toDouble() / perSheet).toInt()
    val description get() = "Раскладка: $pieces изделий по ${formatMm(widthMm)}×${formatMm(heightMm)} мм, " +
        "до $perSheet на лист SRA3, потребуется $sheets листов SRA3. Поле SRA3 310×440 мм и вылеты 1,5 мм. " +
        "Отделка и технологический запас отдельно."

    private fun formatMm(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else String.format(java.util.Locale.ROOT, "%.1f", value)
}

internal fun digitalLayout(pieces: Int, widthMm: Double, heightMm: Double): DigitalLayout? {
    if (pieces <= 0 || !widthMm.isFinite() || !heightMm.isFinite() || widthMm <= 0 || heightMm <= 0) return null
    val width = widthMm + 3
    val height = heightMm + 3
    val capacity = maxOf(floor(310 / width) * floor(440 / height), floor(310 / height) * floor(440 / width)).toInt()
    return capacity.takeIf { it > 0 }?.let { DigitalLayout(pieces, it, widthMm, heightMm) }
}
