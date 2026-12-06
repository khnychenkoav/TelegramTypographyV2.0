package org.example.desktop

import kotlinx.serialization.json.*
import kotlinx.serialization.builtins.ListSerializer
import org.example.calculation.PriceListProvider
import org.example.utils.TextProvider
import kotlin.io.path.exists
import kotlin.io.path.readText
import java.nio.file.Path

data class PriceRow(val document: String, val path: List<String>, val group: String, val name: String,
                    val range: String, val unit: String, val value: String)

class PriceCatalog(val documents: JsonObject) {
    val customItems = documents["custom_items"]?.let { AppFiles.json.decodeFromJsonElement(customSerializer, it) }.orEmpty()

    val customUnits = documents["custom_units"]?.let { AppFiles.json.decodeFromJsonElement(unitSerializer, it) }.orEmpty()

    fun withCustomUnits(units: List<CustomPriceUnit>): PriceCatalog {
        require(units.size <= 50 && units.map { it.name.lowercase() }.distinct().size == units.size) { "Проверьте список единиц измерения." }
        units.forEach(CustomPriceUnit::validate)
        return PriceCatalog(JsonObject(documents +
            ("custom_units" to AppFiles.json.encodeToJsonElement(unitSerializer, units))))
    }

    fun withCustomItems(items: List<CustomPriceItem>): PriceCatalog {
        require(items.size <= 100 && items.map { it.id }.distinct().size == items.size) { "Проверьте список дополнительных позиций." }
        items.forEach(CustomPriceItem::validate)
        return PriceCatalog(JsonObject(documents +
            ("custom_items" to AppFiles.json.encodeToJsonElement(customSerializer, items))))
    }

    fun edit(rows: List<PriceRow>): PriceCatalog {
        val updated = rows.fold(documents as JsonElement) { catalog, row ->
            val number = row.value.trim().replace(',', '.').toDoubleOrNull()
            require(number != null && number.isFinite() && number in 0.0..1_000_000_000.0 &&
                (row.unit != "×" || number > 0)) { "Проверьте значение для «${row.name}» (${row.range})." }
            replace(catalog, listOf(row.document) + row.path, JsonPrimitive(number))
        }.jsonObject
        PriceListProvider(updated)
        return PriceCatalog(updated)
    }

    private fun replace(node: JsonElement, path: List<String>, value: JsonPrimitive): JsonElement {
        if (path.isEmpty()) return value
        val current = path.first()
        val rest = path.drop(1)
        return when (node) {
            is JsonObject -> JsonObject(node + (current to replace(node.getValue(current), rest, value)))
            is JsonArray -> JsonArray(node.mapIndexed { index, item ->
                if (index.toString() == current) replace(item, rest, value) else item
            })
            else -> error("Строка прайса не найдена.")
        }
    }

    fun rows(): List<PriceRow> = buildList {
        val texts = TextProvider("messages_ru.properties")
        documents.filterKeys { it in setOf("products", "materials", "operations") }.forEach { (document, root) ->
            fun visit(value: JsonElement, path: List<String>, range: String = "") {
                when (value) {
                    is JsonObject -> value.forEach { (key, child) ->
                        if (key !in setOf("comment", "from", "to")) visit(child, path + key, range)
                    }
                    is JsonArray -> value.forEachIndexed { index, child ->
                        val tier = child.jsonObject
                        val from = tier.getValue("from").jsonPrimitive.content
                        val to = tier.getValue("to").jsonPrimitive.content
                        val label = if (from == to) from else "$from–$to"
                        val unit = when {
                            document != "products" -> "мм"
                            path.firstOrNull() == "digital_printing" -> "лист."
                            else -> "шт."
                        }
                        visit(tier, path + index.toString(), "$label $unit")
                    }
                    is JsonPrimitive -> if (!value.isString && value.doubleOrNull != null) {
                        val group = when (document) {
                            "products" -> if (path.first() == "badges") "Значки" else "Цифровая печать"
                            "materials" -> "Материалы"
                            else -> "Работы и наценки"
                        }
                        val key = path.last()
                        val name = if (document == "materials") texts.get("material.$key").takeUnless { it.startsWith("[") }
                            ?: label(key) else path.filter { it.toIntOrNull() == null && it !in structural }
                                .joinToString(" · ", transform = ::label)
                        val unit = when {
                            key == "wood_surface_multiplier" -> "×"
                            key in setOf("price", "price_per_meter") -> "₽/м"
                            document == "products" -> if (path.first() == "badges") "₽/шт." else "₽/лист"
                            document == "materials" || "prices" in path -> "₽/м²"
                            else -> "₽"
                        }
                        add(PriceRow(document, path, group, name, range, unit, value.jsonPrimitive.double.toString()))
                    }
                }
            }
            visit(root, emptyList())
        }
    }

    fun save(file: Path) = AppFiles.write(file, AppFiles.json.encodeToString(JsonObject.serializer(), documents))

    companion object {
        private val unitSerializer = ListSerializer(CustomPriceUnit.serializer())
        private val customSerializer = ListSerializer(CustomPriceItem.serializer())
        private val structural = setOf("badges", "digital_printing", "types", "paper_type", "general_rules",
            "cutting", "printing", "prices_by_material", "prices", "surcharges", "price_per_item", "price", "price_per_meter")
        private val names = mapOf(
            "frezernaya" to "Фрезерная резка", "plotternaya" to "Плоттерная резка", "uv_flatbed" to "УФ-печать",
            "plywood" to "фанера", "mdf" to "МДФ", "acrylic" to "акрил", "pvc" to "ПВХ",
            "composite" to "композит", "polyethylene_foam" to "пенополиэтилен",
            "color_or_white_or_varnish_1_layer" to "1 слой", "color_with_white_2_layers" to "2 слоя",
            "color_with_white_and_varnish_3_layers" to "3 слоя", "wood_surface_multiplier" to "Наценка за дерево",
            "min_order_one_machine" to "Минимум для резки", "min_order_multi_machine" to "Минимум для резки с печатью"
        )

        private fun label(key: String) = names[key] ?: key.replace('_', ' ').replaceFirstChar(Char::uppercase)

        fun load(file: Path): PriceCatalog = if (file.exists()) {
            val catalog = PriceCatalog(AppFiles.json.parseToJsonElement(file.readText()).jsonObject)
            PriceListProvider(catalog.documents)
            catalog
        } else defaults()

        fun defaults() = PriceCatalog(JsonObject(listOf("products", "materials", "operations").associateWith { key ->
            val source = requireNotNull(PriceCatalog::class.java.getResource("/pricelist/$key.json"))
            AppFiles.json.parseToJsonElement(source.readText(Charsets.UTF_8))
        }))
    }
}
