package com.azarin.typography.bot

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.calculation.digitalLayout
import com.azarin.typography.calculation.models.OrderParameters
import com.azarin.typography.desktop.OrderFlow
import com.azarin.typography.desktop.CustomPriceItem
import com.azarin.typography.desktop.PriceCatalog
import com.azarin.typography.desktop.PriceUnit
import java.math.BigDecimal
import java.math.RoundingMode

@Serializable
internal data class PricingLine(
    val type: String,
    val code: String,
    val quantity: String? = null,
    val sides: Int? = null,
    val layers: Int? = null,
    val width_mm: Double? = null,
    val height_mm: Double? = null,
    val diameter_mm: Double? = null,
    val reference: Boolean = false,
    val basis: String? = null
)

internal data class PricingResult(val text: String, val calculated: Boolean, val total: String? = null, val completeAmount: String? = null)

internal class AiPricing(
    private val catalog: PriceCatalog,
    private val lists: PriceListProvider,
    private val calculator: CalculatorService,
    flows: List<OrderFlow>
) {
    private val pricedFlows = flows.filter { it.price != null }.associateBy(OrderFlow::id)
    private val custom = catalog.customItems.associateBy { it.id }

    val guide: String = buildString {
        appendLine("ПРАЙС ДЛЯ КОНСУЛЬТАЦИИ")
        appendLine("Используйте код, указанный ниже. Цены зависят от единиц и тиража.")
        lists.products.badges.types.orEmpty().forEach { (key, tiers) ->
            appendLine("badge | $key | ₽/шт.: ${tiers.joinToString { "${it.from}–${it.to} → ${it.pricePerItem}" }}")
        }
        lists.products.digitalPrinting.paperType.orEmpty().forEach { (key, tiers) ->
            appendLine("digital_printing | $key | ₽/лист SRA3: " +
                listOf(tiers.oneSided, tiers.twoSided).mapIndexed { i, rows ->
                    "${i + 1} стор. ${rows.joinToString { "${it.from}–${it.to} → ${it.pricePerItem}" }}"
                }.joinToString(" / "))
        }
        val fields = com.azarin.typography.utils.TextProvider("messages_ru.properties")
        lists.allMaterials.forEach { (key, value) ->
            val title = fields.get("material.$key").takeUnless { it.startsWith("[") } ?: key
            val role = if (key.contains("film") || key.contains("scotch")) "material_check/cutting" else "cutting/cutting_and_printing"
            val note = if (key.contains("film")) " (в прайсе только стоимость материала; отдельного тарифа печати на плёнке нет — итог подтвердит менеджер)" else ""
            appendLine("$role | $key | $title | ${money(BigDecimal.valueOf(value))} ₽/м² материала${if (lists.provisionalMaterial(key)) " (ориентир)" else ""}$note")
        }
        catalog.rows().filter { it.document == "operations" }.forEach {
            val rate = if ("prices_by_material" in it.path && it.value.toDoubleOrNull() == 0.0) "тариф не задан" else "${it.value} ${it.unit}"
            appendLine("${it.name} ${it.range}: $rate${if (it.provisional) " (ориентир)" else ""}")
        }
        custom.values.forEach { appendLine("custom | ${it.id} | ${it.name} | ${it.price} ₽/${it.unitLabel} | ${it.description.take(160)}") }
        pricedFlows.values.forEach {
            val price = requireNotNull(it.price)
            appendLine("scenario | ${it.id} | ${it.name} | ${price.base.ifBlank { "0" }} ₽ + ${price.perUnit.ifBlank { "0" }} ₽ × количество")
        }
    }

    private data class Line(val description: String, val amount: BigDecimal? = null, val estimated: Boolean = false)

    fun cuttingOptions(request: CuttingBudgetRequest): String? {
        val textProvider = com.azarin.typography.utils.TextProvider("messages_ru.properties")
        fun displayName(key: String): String = textProvider.get("material.$key")
            .takeUnless { it.startsWith("[") } ?: key.replace('_', ' ')
        fun thicknessOf(key: String, label: String): Double? =
            Regex("""(\d+(?:[.,]\d+)?)\s*(?:mm|мм)\b""", RegexOption.IGNORE_CASE)
                .find("$key $label")?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
        val prefixTokens = request.materialPrefix.lowercase().split('_').filter { it.length >= 3 }
        val aliasMap = mapOf(
            "acrylic" to listOf("акрил", "оргстекл", "acrylic"),
            "transparent" to listOf("прозрач", "transparent"),
            "plywood" to listOf("фанер", "plywood"),
            "pvc" to listOf("пвх", "pvc"),
            "pet" to listOf("пэт", "pet")
        )
        val materials = lists.allMaterials.entries.filter { (key, _) ->
            val label = displayName(key).lowercase()
            val hay = "${key.lowercase()} $label"
            val matchedMaterial = key.startsWith(request.materialPrefix) ||
                (prefixTokens.isNotEmpty() && prefixTokens.all { tok ->
                    (aliasMap[tok] ?: listOf(tok)).any { it in hay }
                })
            val thick = thicknessOf(key, label)
            matchedMaterial && thick != null && (request.thickness == null || thick == request.thickness)
        }.sortedBy { it.value }
        val material = materials.firstOrNull()?.key ?: return null
        val dimensions = request.dimensions
        val diameter = dimensions?.diameterMm ?: 35.0.takeIf { dimensions == null && request.product == Product.KEYRINGS }
        if (dimensions == null && diameter == null) {
            return "Для ${request.quantity} шт. могу сравнить резку и печать по текущему прайсу. Какой размер одной детали в миллиметрах? Можно прислать ширину и высоту или диаметр."
        }
        val layout = if (diameter != null) "круг диаметром ${diameter.toInt()} мм"
            else "размер ${dimensions?.widthMm?.toInt()}×${dimensions?.heightMm?.toInt()} мм"
        val basic = PricingLine("cutting", material, request.quantity.toString(),
            width_mm = dimensions?.widthMm, height_mm = dimensions?.heightMm, diameter_mm = diameter)
        val cut = quote(listOf(basic)).completeAmount
        val printLine = basic.copy(type = "cutting_and_printing", layers = 1)
        val print = if (request.noPrint) null else quote(listOf(printLine)).completeAmount
        if (request.needsPrint && print == null || cut == null && print == null) return null
        val sturdier = materials.firstOrNull { thicknessOf(it.key, displayName(it.key)) == 3.0 }?.key ?: material
        val samePrice = request.product == Product.KEYRINGS && material != sturdier && cut != null && print != null &&
            quote(listOf(basic.copy(code = sturdier))).completeAmount == cut &&
            quote(listOf(printLine.copy(code = sturdier))).completeAmount == print
        val chosen = if (samePrice) sturdier else material
        val display = displayName(chosen)
        val strength = if (samePrice) " Более толстый материал жёстче, а оценка при этом тираже такая же." else ""
        val budget = request.budget?.let { " Бюджет — до $it ₽." }.orEmpty()
        val costs = buildList {
            cut?.let { add("• Материал и резка без печати — ориентир $it ₽ за весь тираж.") }
            print?.let { add("• Материал, резка и печать в один слой — ориентир $it ₽ за весь тираж.") }
        }.joinToString("\n")
        val cheapestWithPrint = print?.replace(',', '.')?.toBigDecimalOrNull()
        val beyond = request.budget?.let { cap -> cheapestWithPrint != null && cheapestWithPrint > BigDecimal.valueOf(cap.toLong()) } == true
        val comparison = if (beyond) "\nС печатью в указанный бюджет по прайсу не укладываемся. Если на макете только контур, можно оставить вариант без печати."
            else ""
        val included = when (request.product) {
            Product.KEYRINGS -> "В этих суммах нет колец и сборки. Готовый комплект по ним пока не посчитан."
            Product.SIGNS -> "Крепёж, монтаж и дополнительная обработка считаются отдельно."
            else -> "Дополнительная обработка и сборка считаются отдельно, если они понадобятся."
        }
        val next = if (request.noPrint) "Пришлите макет или контур для резки, чтобы сверить размеры и геометрию."
            else "Пришлите макет, чтобы сверить контур, печать и комплектацию."
        val name = if (request.product == Product.KEYRINGS && material.startsWith("acrylic_")) "акриловых брелоков"
            else request.product?.title ?: "деталей"
        return "На ${request.quantity} $name предложу материал «$display» и $layout.$budget$strength\n\n$costs" +
            "\n$included$comparison\n\n$next"
    }

    fun materialRate(material: String): Double? = lists.allMaterials[material]

    fun materialArea(widthMm: Double, heightMm: Double, count: Int): BigDecimal =
        BigDecimal.valueOf(widthMm).multiply(BigDecimal.valueOf(heightMm))
            .multiply(BigDecimal.valueOf(count.toLong())).movePointLeft(6)

    fun materialCost(material: String, widthMm: Double, heightMm: Double, count: Int): String? {
        val rate = materialRate(material) ?: return null
        return money(materialArea(widthMm, heightMm, count).multiply(BigDecimal.valueOf(rate)))
    }

    fun customAreaItem(pattern: Regex): CustomPriceItem? = catalog.customItems.firstOrNull {
        it.customUnit == null && it.unit == PriceUnit.SQUARE_METER && pattern.containsMatchIn(it.name)
    }

    fun quoteArea(item: CustomPriceItem, widthMm: Double, heightMm: Double, count: Int): PricingResult {
        val area = materialArea(widthMm, heightMm, count).setScale(3, RoundingMode.CEILING).stripTrailingZeros()
        return quote(listOf(PricingLine("custom", item.id, area.toPlainString(), reference = true,
            basis = "Расчёт по площади для позиции «${item.name}». Отделка и минимальный заказ уточняются отдельно.")))
    }

    fun defaultDigitalPaperKey(): String =
        lists.products.digitalPrinting.paperType?.keys?.firstOrNull() ?: "мелованная_200-300г"

    fun defaultDigitalPaperLabel(): String =
        defaultDigitalPaperKey().replace('_', ' ') + " (вариант для оценки из прайса)"

    fun defaultFilmKey(): String =
        lists.allMaterials.keys.firstOrNull { it.contains("film", ignoreCase = true) } ?: "film_orajet"

    fun quotePaperPrint(details: OrderParametersInChat, sides: Int = 1): PricingResult {
        val count = details.count ?: return PricingResult("Сколько экземпляров нужно?", false)
        val width = details.width ?: return PricingResult("Какой формат готового изделия нужен?", false)
        val height = details.height ?: return PricingResult("Какой формат готового изделия нужен?", false)
        val paperKey = defaultDigitalPaperKey()
        if (fitsDigitalSheet(width, height)) {
            return quote(listOf(PricingLine("digital_printing", paperKey, count.toString(),
                sides = sides, width_mm = width, height_mm = height, reference = true,
                basis = "Для ориентира принята печать на бумаге «${paperKey.replace('_', ' ')}», сторон: $sides.")))
        }
        if (sides == 2) return PricingResult("В прайсе нет подходящей ставки на двустороннюю широкоформатную печать.", false)
        val wide = custom.values.singleOrNull { item ->
            item.customUnit == null && item.unit == PriceUnit.SQUARE_METER &&
                item.name.contains("широкоформат", true) &&
                (item.name.contains("бумаг", true) || item.name.contains("постер", true))
        } ?: return PricingResult(
            "Для этого формата нужна широкоформатная печать на бумаге. В прайсе нет подходящей ставки. Могу передать менеджеру эти параметры для расчёта.", false)
        val area = BigDecimal.valueOf(width).multiply(BigDecimal.valueOf(height)).multiply(BigDecimal.valueOf(count.toLong()))
            .movePointLeft(6).setScale(3, RoundingMode.CEILING).stripTrailingZeros()
        return quote(listOf(PricingLine("custom", wide.id, area.toPlainString(), reference = true,
            basis = "Расчёт по площади печати на бумаге. Отделка и минимальный заказ уточняются отдельно.")))
    }

    fun knownCatalogRates(): Set<String> = buildSet {
        fun addDouble(value: Double?) {
            if (value != null && value.isFinite() && value > 0) add(money(BigDecimal.valueOf(value)))
        }
        lists.products.badges.types.orEmpty().values.flatten().forEach { addDouble(it.pricePerItem) }
        lists.products.digitalPrinting.paperType.orEmpty().values.forEach { tiers ->
            tiers.oneSided.forEach { addDouble(it.pricePerItem) }
            tiers.twoSided.forEach { addDouble(it.pricePerItem) }
        }
        lists.allMaterials.values.forEach(::addDouble)
        addDouble(lists.operations.generalRules.minOrderOneMachine)
        addDouble(lists.operations.generalRules.minOrderMultiMachine)
        lists.operations.cutting.plotternaya?.pricePerMeter?.let(::addDouble)
        lists.operations.cutting.frezernaya.pricesByMaterial.orEmpty().values.flatten().forEach { addDouble(it.price) }
        lists.operations.printing.uvFlatbed.prices.values.forEach(::addDouble)
        custom.values.forEach { add(it.price) }
        pricedFlows.values.forEach { flow ->
            flow.price?.base?.takeIf(String::isNotBlank)?.let(::add)
            flow.price?.perUnit?.takeIf(String::isNotBlank)?.let(::add)
        }
    }

    fun validateToolLines(lines: List<PricingLine>, allowRawSheets: Boolean = false): String? {
        val papers = lists.products.digitalPrinting.paperType.orEmpty().keys
        val badges = lists.products.badges.types.orEmpty().keys
        val materials = lists.allMaterials.keys
        val errors = mutableListOf<String>()
        for (line in lines) {
            when (line.type) {
                "digital_printing" -> {
                    if (line.code !in papers) {
                        errors += "Неизвестный код бумаги «${line.code}» для digital_printing. Используйте точный код бумаги из прайса: ${papers.joinToString(", ")}."
                    }
                    if (!allowRawSheets && (line.width_mm == null || line.height_mm == null)) {
                        errors += "Для digital_printing готовых изделий (листовок/визиток/открыток/постеров) обязательно передайте width_mm и height_mm в мм (А6=105×148, А5=148×210, А4=210×297, А3=297×420, визитка=50×90), иначе расчёт пойдёт в целых листах SRA3."
                    }
                }
                "badge" -> {
                    if (line.code !in badges) {
                        errors += "Неизвестный код значка «${line.code}». Доступные коды badge: ${badges.joinToString(", ")}."
                    }
                }
                "cutting", "cutting_and_printing", "material_check" -> {
                    if (line.code !in materials) {
                        errors += "Неизвестный код материала «${line.code}». Используйте точный код материала из прайса (например: ${materials.take(6).joinToString(", ")})."
                    }
                }
            }
        }
        return errors.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    fun inspectForModel(lines: List<PricingLine>): Pair<String, Set<String>> {
        val verifiedAmounts = mutableSetOf<String>()
        val entries = lines.take(8).map { line ->
            if (line.type == "material_check") {
                val width = dimension(line.width_mm)
                val height = dimension(line.height_mm)
                val qty = line.quantity?.let(::number)?.let { runCatching { it.intValueExact() }.getOrNull() }
                val rate = materialRate(line.code)
                if (width != null && height != null && qty != null && rate != null) {
                    val area = materialArea(width, height, qty).setScale(2, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString().replace('.', ',')
                    val cost = materialCost(line.code, width, height, qty)
                    val rateStr = money(BigDecimal.valueOf(rate))
                    verifiedAmounts += rateStr
                    cost?.let(verifiedAmounts::add)
                    buildJsonObject {
                        put("code", line.code)
                        put("calculated", true)
                        put("material_only", true)
                        put("area_sqm", area)
                        put("rate_rub_per_sqm", rateStr)
                        cost?.let { put("material_cost_rub", it) }
                        put("note", "В прайсе указана только стоимость материала (${rateStr} ₽/м²). Итоговую стоимость с печатью подтвердит менеджер.")
                    }
                } else {
                    buildJsonObject {
                        put("code", line.code)
                        put("calculated", false)
                        put("note", "Недостаточно данных или материал не найден в прайсе.")
                    }
                }
            } else {
                val single = quote(listOf(line))
                single.completeAmount?.let(verifiedAmounts::add)
                buildJsonObject {
                    put("type", line.type)
                    put("code", line.code)
                    put("calculated", single.calculated)
                    single.completeAmount?.let { put("total_rub", it) }
                    put("details", single.text)
                }
            }
        }
        val payload = buildJsonObject {
            put("price_check", true)
            putJsonArray("results") { entries.forEach(::add) }
        }.toString()
        return payload to verifiedAmounts
    }

    fun quote(lines: List<PricingLine>): PricingResult {
        if (lines.isEmpty()) return PricingResult("", false)
        val results = lines.take(8).map(::calculate)
        val subtotal = results.mapNotNull { it.amount }.reduceOrNull(BigDecimal::add)
        val incomplete = results.any { it.amount == null }
        val estimate = results.any(Line::estimated)
        val description = results.joinToString("\n\n") { it.description }
        if (subtotal == null) return PricingResult(description, false)
        val heading = when {
            incomplete -> "Промежуточный итог по известным позициям"
            estimate -> "Ориентировочная стоимость"
            else -> "Стоимость по текущему прайсу"
        }
        val caveat = if (estimate || incomplete) "\nРасчёт предварительный. Итог зависит от указанных допущений и работ, которые ещё нужно уточнить."
            else "\nРасчёт по указанным параметрам. Дополнительные работы учитываются отдельно."
        val total = "$heading: ${money(subtotal)} ₽."
        return PricingResult("$description\n\n$total$caveat", true, total, if (incomplete) null else rubleEstimate(subtotal.setScale(2, RoundingMode.HALF_UP).toPlainString()))
    }

    private fun calculate(line: PricingLine): Line {
        return when (line.type) {
            "custom" -> {
                val item = custom[line.code] ?: return returnMissing("Такой позиции сейчас нет в прайсе. Уточните её название.")
                val number = if (item.isFixed) BigDecimal.ONE else line.quantity?.let(item::quantity)
                    ?: return returnMissing("${item.name}. ${item.quantityHint}")
                val amount = item.amount(number)
                val units = if (item.isFixed) "за заказ" else "${number.stripTrailingZeros().toPlainString()} ${item.unitLabel} × ${item.price} ₽"
                reference(line, Line("${item.name}: $units = ${money(amount)} ₽.", amount))
            }
            "scenario" -> {
                val flow = pricedFlows[line.code] ?: return returnMissing("По этому сценарию цена пока не настроена.")
                val price = requireNotNull(flow.price)
                val quantity = line.quantity?.let(::number)
                if (price.perUnit.replace(',', '.').toBigDecimalOrNull()?.signum() == 1 && quantity == null) {
                    return returnMissing("${flow.name}. Какое количество нужно?")
                }
                val amount = price.calculate(quantity?.let { mapOf(price.quantityQuestion to it.toPlainString()) }.orEmpty())
                    ?.replace(',', '.')?.toBigDecimalOrNull() ?: return returnMissing("Уточните количество для «${flow.name}».")
                reference(line, Line("${flow.name}: ${money(amount)} ₽ по настроенному сценарию.", amount))
            }
            "badge", "digital_printing", "cutting", "cutting_and_printing" -> standard(line)
            "material_check" -> {
                val width = dimension(line.width_mm)
                val height = dimension(line.height_mm)
                val qty = line.quantity?.let(::number)?.let { runCatching { it.intValueExact() }.getOrNull() }
                val rate = materialRate(line.code)
                if (width != null && height != null && qty != null && rate != null) {
                    val area = materialArea(width, height, qty).setScale(2, RoundingMode.HALF_UP)
                        .stripTrailingZeros().toPlainString().replace('.', ',')
                    val cost = materialCost(line.code, width, height, qty)
                    Line("Материал ${line.code}: около $area м² × ${money(BigDecimal.valueOf(rate))} ₽/м² ≈ $cost ₽ (только материал, итоговую стоимость печати подтвердит менеджер).")
                } else {
                    Line("Для проверки материала укажите код материала, размеры в мм и тираж.")
                }
            }
            else -> Line("Для этой услуги нужна подходящая позиция из прайса.")
        }
    }

    private fun standard(line: PricingLine): Line {
        val quantity = line.quantity?.let(::number)?.let { runCatching { it.intValueExact() }.getOrNull() }
            ?: return returnMissing("Уточните целый тираж для расчёта.")
        val knownCodes = when (line.type) {
            "badge" -> lists.products.badges.types.orEmpty().keys
            "digital_printing" -> lists.products.digitalPrinting.paperType.orEmpty().keys
            else -> lists.allMaterials.keys
        }
        val code = if (line.code in knownCodes) line.code
            else knownCodes.singleOrNull { keyForm(it) == keyForm(line.code) }
                ?: return returnMissing("Для выбранного варианта нет точного совпадения в прайсе.")
        val width = dimension(line.width_mm)
        val height = dimension(line.height_mm)
        val diameter = dimension(line.diameter_mm)
        val needsLayout = line.type == "digital_printing" && (line.width_mm != null || line.height_mm != null)
        var units = quantity
        var note = ""
        if (needsLayout) {
            if (width == null || height == null) return returnMissing("Для оценки раскладки укажите ширину и высоту изделия в мм.")
            val layout = digitalLayout(quantity, width, height)
                ?: return returnMissing("Этот размер не помещается на печатный лист SRA3. Для бумаги такого формата нужна широкоформатная печать.")
            units = layout.sheets
            note = layout.description
        }
        val thickness = Regex("_(\\d+(?:\\.\\d+)?)mm$").find(code)?.groupValues?.get(1)?.toDoubleOrNull()
        val params = when (line.type) {
            "badge" -> OrderParameters(productType = line.type, shape = code.substringBefore('_'),
                size = code.substringAfter('_', ""), quantity = units)
            "digital_printing" -> OrderParameters(productType = line.type, material = code, quantity = units, printingSides = line.sides)
            else -> {
                if (code !in lists.allMaterials) return returnMissing("Уточните материал и толщину из действующего прайса.")
                if ((width == null || height == null) && diameter == null) {
                    return returnMissing("Уточните размеры детали или диаметр в миллиметрах.")
                }
                OrderParameters(productType = line.type, material = code, originalMaterialKey = code, quantity = units,
                    thicknessMm = thickness, widthCm = width?.div(10), heightCm = height?.div(10), diameterCm = diameter?.div(10),
                    printingLayers = line.layers)
            }
        }
        val result = calculator.calculate(params)
        if (result.items.isEmpty() || !result.finalTotalPrice.isFinite()) {
            return returnMissing(result.comments.joinToString(" ").ifBlank { "Проверьте параметры расчёта." })
        }
        val items = result.items.joinToString("\n") { item ->
            val amount = BigDecimal.valueOf(item.workPrice + item.materialPrice)
            "• ${item.description.replace('_', ' ')}: ${money(amount)} ₽"
        }
        val notices = result.comments.filter { it.contains("миним", ignoreCase = true) || it.contains("ориентировочной ставке") }.joinToString(" ")
        return reference(line, Line(listOf(items, note, notices).filter(String::isNotBlank).joinToString("\n"),
            BigDecimal.valueOf(result.finalTotalPrice), needsLayout || notices.contains("ориентировочной ставке")))
    }

    private fun reference(request: PricingLine, line: Line): Line {
        if (!request.reference || line.amount == null) return line
        val basis = plainAiText(request.basis.orEmpty()).take(220)
        return line.copy(description = "${line.description}\nОценка по аналогу${if (basis.isBlank()) "." else ": $basis"}", estimated = true)
    }

    private fun keyForm(code: String): String = code.lowercase()
        .replace('×', 'х').replace('x', 'х').filter(Char::isLetterOrDigit)

    private fun dimension(value: Double?) = value?.takeIf { it.isFinite() && it in 0.1..100_000.0 }
    private fun number(value: String) = value.trim().replace(',', '.').toBigDecimalOrNull()?.takeIf {
        it.signum() > 0 && it <= BigDecimal("1000000") && it.scale() in 0..3
    }
    private fun money(amount: BigDecimal) = amount.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().replace('.', ',')
    private fun returnMissing(description: String) = Line(description)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }
        fun readLines(value: JsonElement?): List<PricingLine>? {
            val entries = (value as? JsonObject)?.get("lines") as? JsonArray ?: return null
            return entries.take(8).mapNotNull { entry ->
                val data = entry as? JsonObject ?: return@mapNotNull null
                val quantity = (data["quantity"] as? JsonPrimitive)?.contentOrNull
                val normalized = if (quantity == null) data else JsonObject(data + ("quantity" to JsonPrimitive(quantity)))
                runCatching { json.decodeFromJsonElement<PricingLine>(normalized) }.getOrNull()
            }
        }
    }
}
