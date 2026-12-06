package com.azarin.typography.desktop

import kotlinx.serialization.json.*
import kotlinx.serialization.builtins.ListSerializer
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.utils.TextProvider
import kotlin.io.path.exists
import kotlin.io.path.readText
import java.nio.file.Path

data class PriceRow(val document: String, val path: List<String>, val group: String, val name: String,
                    val range: String, val unit: String, val value: String, val provisional: Boolean = false)

class PriceCatalog(val documents: JsonObject) {
    private val provisional = provisionalKeys(documents)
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
        val keys = provisional.toMutableSet()
        rows.forEach { row ->
            val key = priceKey(row.document, row.path)
            if (row.provisional) keys.add(key) else keys.remove(key)
        }
        val marked = withProvisionalKeys(updated, keys)
        PriceListProvider(marked)
        return PriceCatalog(marked)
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
                        val name = if (document == "operations" && path.getOrNull(1) == "frezernaya" &&
                            path.getOrNull(3) in provisionalCutting) {
                            "Фрезерная резка · " + texts.get("material.${path[3]}")
                        } else if (document == "materials") texts.get("material.$key").takeUnless { it.startsWith("[") }
                            ?: label(key) else path.filter { it.toIntOrNull() == null && it !in structural }
                                .joinToString(" · ", transform = ::label)
                        val unit = when {
                            key == "wood_surface_multiplier" -> "×"
                            key in setOf("price", "price_per_meter") -> "₽/м"
                            document == "products" -> if (path.first() == "badges") "₽/шт." else "₽/лист"
                            document == "materials" || "prices" in path -> "₽/м²"
                            else -> "₽"
                        }
                        add(PriceRow(document, path, group, name, range, unit, value.jsonPrimitive.double.toString(),
                            provisional = priceKey(document, path) in provisional))
                    }
                }
            }
            visit(root, emptyList())
        }
    }

    fun save(file: Path) = AppFiles.write(file, AppFiles.json.encodeToString(JsonObject.serializer(), withProvisionalKeys(documents, provisional)))

    companion object {
        private val unitSerializer = ListSerializer(CustomPriceUnit.serializer())
        private val customSerializer = ListSerializer(CustomPriceItem.serializer())
        private val structural = setOf("badges", "digital_printing", "types", "paper_type", "general_rules",
            "cutting", "printing", "prices_by_material", "prices", "surcharges", "price_per_item", "price", "price_per_meter")
        internal val provisionalCutting = mapOf(
            "pet_0.5mm" to (0.5 to 50.0), "pet_0.7mm" to (0.7 to 55.0), "pet_1mm" to (1.0 to 60.0),
            "plastic_2layer_gold_silver_1.5mm" to (1.5 to 65.0), "abs_3mm" to (3.0 to 75.0)
        )
        internal val estimatedMaterialRates = mapOf("composite_gold_silver_3mm" to 5200.0)

        internal fun priceKey(document: String, path: List<String>) = (listOf(document) + path).joinToString("/")

        private fun withProvisionalKeys(documents: JsonObject, keys: Set<String>) = JsonObject(documents +
            ("provisional_prices" to JsonArray(keys.sorted().map(::JsonPrimitive))))

        internal fun provisionalKeys(documents: JsonObject): Set<String> {
            (documents["provisional_prices"] as? JsonArray)?.let { return it.map { key -> key.jsonPrimitive.content }.toSet() }
            val materials = documents["materials"]?.jsonObject.orEmpty()
            val milling = documents["operations"]?.jsonObject?.get("cutting")?.jsonObject?.get("frezernaya")?.jsonObject
                ?.get("prices_by_material")?.jsonObject.orEmpty()
            return buildSet {
                materials.filterKeys { it != "comment" }.forEach { (group, data) ->
                    estimatedMaterialRates.forEach { (material, rate) ->
                        if (data.jsonObject[material]?.jsonPrimitive?.doubleOrNull == rate) add("materials/$group/$material")
                    }
                }
                provisionalCutting.forEach { (material, rate) ->
                    milling[material]?.jsonArray?.forEachIndexed { index, tier ->
                        if (tier.jsonObject["price"]?.jsonPrimitive?.doubleOrNull == rate.second)
                            add("operations/cutting/frezernaya/prices_by_material/$material/$index/price")
                    }
                }
            }
        }

        private fun upgradeProvisionalRates(documents: JsonObject): JsonObject {
            if (documents["provisional_rates_revision"]?.jsonPrimitive?.intOrNull == 1) return documents
            val operations = documents.getValue("operations").jsonObject
            val cutting = operations.getValue("cutting").jsonObject
            val milling = cutting.getValue("frezernaya").jsonObject
            val existing = milling["prices_by_material"]?.jsonObject.orEmpty()
            val additions = provisionalCutting.filterKeys { key ->
                val row = existing[key]?.jsonArray?.singleOrNull()?.jsonObject
                (row?.get("price")?.jsonPrimitive?.doubleOrNull == 0.0 || key !in existing) &&
                    existing.keys.none { key.startsWith("${it}_") }
            }.mapValues { (_, spec) -> buildJsonArray {
                add(buildJsonObject { put("from", spec.first); put("to", spec.first); put("price", spec.second) })
            } }
            val prices = JsonObject(existing + additions)
            val updated = JsonObject(milling + ("prices_by_material" to prices))
            val materials = documents.getValue("materials").jsonObject
            val composite = materials["composite"]?.jsonObject.orEmpty()
            val key = "composite_gold_silver_3mm"
            val newComposite = if (composite[key]?.jsonPrimitive?.doubleOrNull == 700.0) {
                JsonObject(composite + (key to JsonPrimitive(estimatedMaterialRates.getValue(key))))
            } else JsonObject(composite)
            return JsonObject(documents + mapOf(
                "operations" to JsonObject(operations + ("cutting" to JsonObject(cutting + ("frezernaya" to updated)))),
                "materials" to JsonObject(materials + ("composite" to newComposite)),
                "provisional_rates_revision" to JsonPrimitive(1)
            ))
        }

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
            val catalog = PriceCatalog(upgradeProvisionalRates(AppFiles.json.parseToJsonElement(file.readText()).jsonObject))
            PriceListProvider(catalog.documents)
            catalog
        } else defaults()

        fun defaults() = PriceCatalog(upgradeProvisionalRates(JsonObject(listOf("products", "materials", "operations").associateWith { key ->
            val source = requireNotNull(PriceCatalog::class.java.getResource("/pricelist/$key.json"))
            AppFiles.json.parseToJsonElement(source.readText(Charsets.UTF_8))
        })))
    }
}
