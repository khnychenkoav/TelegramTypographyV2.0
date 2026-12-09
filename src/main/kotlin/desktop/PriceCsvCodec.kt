package com.azarin.typography.desktop

import java.nio.file.Files
import java.nio.file.Path

internal data class PriceCsvImportResult(val added: Int, val updated: Int, val skipped: Int)

internal object PriceCsvCodec {
    private const val HEADER = "Раздел;Название;Единица;Цена;Описание"

    fun templateCsv(): String = buildString {
        append('\uFEFF')
        appendLine(HEADER)
        appendLine("Свои позиции;Ламинация матовая А4;за шт.;25;Защитная матовая плёнка с одной стороны")
        appendLine("Свои позиции;Широкоформатная печать на бумаге;за м²;650;Постеры А2/А1/А0, постерная бумага 150 г")
        appendLine("Свои позиции;Разработка макета визитки;за заказ;1500;Базовый дизайн по логотипу и тексту клиента")
    }

    fun exportCsv(catalog: PriceCatalog): String = buildString {
        append('\uFEFF')
        appendLine(HEADER)
        catalog.rows().forEach { row ->
            val label = listOf(row.name, row.range).filter(String::isNotBlank).joinToString(" · ")
            appendLine(listOf(row.group, label, row.unit, row.value.replace('.', ','), if (row.provisional) "Ориентир" else "")
                .joinToString(";", transform = ::escape))
        }
        catalog.customItems.forEach { item ->
            appendLine(listOf("Свои позиции", item.name, item.unitLabel, item.price.replace('.', ','), item.description)
                .joinToString(";", transform = ::escape))
        }
    }

    fun importCustomItems(csvText: String, existing: List<CustomPriceItem>, units: MutableList<CustomPriceUnit>): Pair<List<CustomPriceItem>, PriceCsvImportResult> {
        val lines = csvText.removePrefix("\uFEFF").lineSequence().map(String::trim).filter(String::isNotBlank).toList()
        if (lines.size <= 1) return existing to PriceCsvImportResult(0, 0, 0)
        val result = existing.toMutableList()
        var added = 0
        var updated = 0
        var skipped = 0
        for (line in lines.drop(1)) {
            val cols = parseCsvLine(line)
            if (cols.size < 4) { skipped++; continue }
            val section = cols[0].trim()
            if (section.isNotBlank() && !section.equals("Свои позиции", true) && !section.equals("custom", true)) {
                skipped++
                continue
            }
            val name = cols[1].trim()
            val unitText = cols[2].trim()
            val price = cols[3].trim().replace(',', '.')
            val desc = cols.getOrNull(4)?.trim().orEmpty()
            if (name.isBlank() || price.toBigDecimalOrNull() == null) { skipped++; continue }
            val (baseUnit, customUnit) = resolveUnit(unitText, units)
            val candidate = CustomPriceItem(name = name, unit = baseUnit, price = price, description = desc, customUnit = customUnit)
            val valid = runCatching { candidate.validate(); true }.getOrDefault(false)
            if (!valid) { skipped++; continue }
            val idx = result.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            if (idx >= 0) {
                result[idx] = candidate.copy(id = result[idx].id)
                updated++
            } else if (result.size < 100) {
                result += candidate
                added++
            } else {
                skipped++
            }
        }
        return result to PriceCsvImportResult(added, updated, skipped)
    }

    fun writeUtf8(path: Path, content: String) {
        Files.writeString(path, content, Charsets.UTF_8)
    }

    private fun resolveUnit(label: String, units: MutableList<CustomPriceUnit>): Pair<PriceUnit, CustomPriceUnit?> {
        val lower = label.lowercase()
        PriceUnit.entries.firstOrNull { it.label.equals(label, true) || it.name.equals(label, true) }?.let { return it to null }
        when {
            "м²" in lower || "кв" in lower || "м2" in lower -> return PriceUnit.SQUARE_METER to null
            "пог" in lower -> return PriceUnit.LINEAR_METER to null
            "лист" in lower -> return PriceUnit.SHEET to null
            "компл" in lower -> return PriceUnit.SET to null
            "заказ" in lower || "фикс" in lower -> return PriceUnit.ORDER to null
            "шт" in lower -> return PriceUnit.PIECE to null
        }
        val existing = units.firstOrNull { it.name.equals(label, true) }
        if (existing != null) return PriceUnit.PIECE to existing
        if (label.isNotBlank() && label.length <= 24 && units.size < 50) {
            val created = CustomPriceUnit(label, whole = false)
            if (runCatching { created.validate(); true }.getOrDefault(false)) {
                units.add(created)
                return PriceUnit.PIECE to created
            }
        }
        return PriceUnit.PIECE to null
    }

    private fun escape(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

    private fun parseCsvLine(line: String): List<String> {
        val sep = if (line.count { it == ';' } >= line.count { it == ',' }) ';' else ','
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inQuotes) {
                if (ch == '"' && i + 1 < line.length && line[i + 1] == '"') { cur.append('"'); i += 2; continue }
                if (ch == '"') inQuotes = false else cur.append(ch)
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    sep -> { out += cur.toString(); cur.setLength(0) }
                    else -> cur.append(ch)
                }
            }
            i++
        }
        out += cur.toString()
        return out
    }
}
