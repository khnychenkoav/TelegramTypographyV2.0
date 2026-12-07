package com.azarin.typography.services

import com.azarin.typography.bot.WorkOrder
import com.azarin.typography.bot.productName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.text.Normalizer
import java.util.Locale

/** Nothing supplied by a customer is interpolated as text. Only known enums and bounded
 * numerical print parameters can cross this boundary. Raw dialogs never reach cloud APIs. */
internal object CloudRequestFilter {
    private enum class Product(val label: String, val match: Regex) {
        LEAFLETS("листовки", Regex("листов(?:к\\p{L}*|ок)|флаер\\p{L}*")),
        CARDS("визитки", Regex("визит(?:к\\p{L}*|ок)")), POSTCARDS("открытки", Regex("открыт(?:к\\p{L}*|ок)")),
        POSTERS("плакаты", Regex("плакат\\p{L}*|постер\\p{L}*")),
        STICKERS("наклейки", Regex("наклейк\\p{L}*|стикер\\p{L}*")),
        BOOKLETS("буклеты", Regex("буклет\\p{L}*|брошюр\\p{L}*")),
        BADGES("значки", Regex("значк\\p{L}*")), BANNERS("баннеры", Regex("баннер\\p{L}*")),
        SIGNS("таблички", Regex("табличк\\p{L}*|вывеск\\p{L}*")),
        KEYRINGS("брелоки", Regex("брел[оь][кч]\\p{L}*")),
        PRINT("печать", Regex("печат\\p{L}*"))
    }

    private enum class Topic(val label: String, val marker: Regex) {
        QUOTE("расчёт стоимости", Regex("рассч|стоимост|сколько сто|узна\\p{L}* цен|цена|цену|прайс|оцен\\p{L}* цен|посчита")),
        FILES("подготовка макета", Regex("макет|формат файл|разрешен|вылет|обрез|dpi|cmyk|pdf")),
        MATERIAL("выбор материала", Regex("какую бумаг|плотност|материа|покрыти|плёнк|пленк|грунт|что лучше")),
        FINISH("обработка после печати", Regex("ламинац|тиснени|фальцов|фольг|отделк|резк")),
        SERVICES("общий вопрос об услугах типографии", Regex("что (?:вы )?(?:печатаете|делаете|умеете)|какие (?:услуги|изделия|типы печати)|чем (?:вы )?(?:занимаетесь|можете помочь)|как (?:оформить|сделать|разместить) заказ|с чего начать")),
        GUIDE("выбор параметров печати", Regex("совету|порекомен|как выб|какие |подбери|чем отлич|хочу|можно ли|интересу"))
    }

    // Only reusable public concepts, never a matched piece of customer text.
    private enum class Subject(val label: String, val marker: Regex) {
        BLEED("вылеты под обрез", Regex("вылет|припуск")),
        COLOR("CMYK", Regex("cmyk|цмик")),
        RGB("RGB", Regex("rgb")),
        PDF("PDF", Regex("pdf")),
        DPI("разрешение изображения", Regex("dpi|разрешени\\p{L}* (?:изображени|фотограф)|пиксел")),
        FONTS("шрифты в макете", Regex("шрифт|в кривые")),
        COATED("мелованная бумага", Regex("(?<!не)мелован")),
        OFFSET("офсетная бумага или печать", Regex("офсет")),
        DIGITAL("цифровая печать", Regex("цифров")),
        KRAFT("крафт-бумага", Regex("крафт")),
        MATTE("матовое покрытие", Regex("матов")),
        GLOSS("глянцевое покрытие", Regex("глянц")),
        LAMINATION("ламинация", Regex("ламинац")),
        FOLD("фальцовка", Regex("фальцов|сгиб")),
        FOIL("фольгирование", Regex("фольг")),
        EMBOSS("тиснение", Regex("тиснен"))
    }

    private val comparison = Regex("чем отлич|в ч[её]м разниц|разниц[аыу] между|сравни|что лучше|или")
    private val shopSpecific = Regex("режим работ|часы работ|вы работаете|до скольки|где (?:вы|находитесь|забрать)|самовывоз|срок готовност|когда (?:будет|готов)|успеете|как связаться|ваш (?:адрес|телефон)|со скольки|принимаете ли оплату")
    private enum class PaperSize(val w: Int, val h: Int) {
        A3(297, 420), A4(210, 297), A5(148, 210), A6(105, 148)
    }

    private val privateIntent = Regex("""(?U)(?:паспорт|\bснилс\b|\bинн\b|\bфио\b|дата рождения|номер (?:заказ|заявк)|личн\w* данн|персональн\w* данн|истори\w* переписк|адрес доставки|отгрузк|контакт\w* менеджер|поменяй заказ|мой заказ)""")
    private val privateFields = listOf(
        Regex("""(?iuU)\b[\p{L}\d._%+\-]+@[\p{L}\d.-]+\.[\p{L}]{2,}\b"""),
        Regex("""(?iu)(?<![\p{L}\d])@[\p{L}\d_]{3,}"""),
        Regex("""(?iuU)\b(?:https?://|t\.me/|www\.)\S+"""),
        Regex("""(?<!\d)(?:\+?\d[ \u00a0().\-]*){10,19}(?!\d)"""),
        Regex("""(?iuU)\b(?:телефон|тел\.|почта|e-?mail|фио|паспорт|снилс|инн|адрес)\s*[:=]\s*[^;\n]+""")
    )
    private val quantityAfter = Regex("""(?U)\bтираж(?:ом|а)?\s*[:=]?\s*(\d{1,5})(?!\d)(?:\s*шт)?""")
    private val quantityBefore = Regex("""(?U)(?<![\p{L}\d])([1-9]\d{0,4})\s*(?:(?:одно[ -]?сторон\p{L}*|дву(?:х)?[ -]?сторон\p{L}*|цветн\p{L}*)\s+){0,2}(?:шт\b|экз\b|лист(?:овок|а|ов)\b|флаер(?:ов)?\b|визиток\b|открыток\b|плакатов\b)""")
    private val standardCoated = Regex("""(?U)мелован\p{L}*(?:\s+бумаг\p{L}*)?\s*(?:200\s*[-–—]\s*300|200|250|300)\s*(?:г(?:\s*/\s*м2)?|gsm)\b""")
    private val weights = Regex("""(?U)(?<!\d)(\d{2,3})\s*(?:г(?:\s*/\s*м2)?|gsm)\b""")
    private val otherPaper = Regex("""офсет|крафт|н[её]мелован|дизайнер|не\s+(?:на\s+)?мелован|самокле|пл[её]нк""")
    private val sidesOne = Regex("""одно[ -]?сторон|с одной стороны|4\s*[+/]\s*0|1 сторона""")
    private val sidesTwo = Regex("""дву(?:х)?[ -]?сторон|с двух сторон|4\s*[+/]\s*4|2 стороны""")
    private val namedFormat = Regex("""(?<![\p{L}\d])[aа]([3-6])(?![\p{L}\d])""")
    private val unsupportedPrice = Regex("""ч[её]рно[ -]?бел|широкоформат|наклей|доставк|дизайн|с макетом|фольг|резк|тиснени|ламинац|фальцов""")

    internal data class Request(val publicText: String, val localQuote: JsonObject? = null)

    private val lexicalGroups = """
        как|какой|какая|какие|какую|что|почему|можно|нужно|лучше|подходит|подойдёт|выбрать|проверить|подготовить|сделать|объясните|между|без|или|для|при|если|после|перед|не|чтобы|чем|отличаются|влияет
        размер|размеры|форма|формат|результат|качество|срок|сроки|готовность|стадия|статус|готов|готово|заказ|заказа|оплата|оплаты|стоимость|цена|доплата|выдача|выдачи|забрать|получить|проверка|действие
        печать|печати|напечатать|копирование|сканирование|тираж|экземпляры|пробный|образец|проба|разворот|упаковка|конверт|этикетка|книга|журнал|каталог|упаковку|обложка|переплёт|переплет|пружина|блокнот|скоба|скрепка|биговка|биговать|вырубка|лазер|гравировка|плоттер
        бумага|бумагу|бумаги|картон|плёнка|пленка|мелованная|немелованная|офсетная|крафт|матовая|глянцевая|фактура|цвет|цвета|белый|чёрный|черный|белила|прозрачная|прозрачной|плотность|толщина|влагостойкость|износ|сгиб|трещины
        вылеты|вылетов|обрез|метки|поля|рамки|рамка|макет|макета|файл|файлы|изображение|картинки|фото|шрифты|текст|растр|растровый|вектор|векторный|контур|контуры|слой|слои|тени|прозрачность|градиент|плашка|заливка|разрешение|пиксели|читаемость|искажения|полосы|совмещение
        pdf|svg|tiff|jpeg|png|dpi|cmyk|rgb|pantone|icc|оверпринт|цветопроба|профиль|профили|ламинация|ламинацию|тиснение|фольга|фольгирование|фальцовка|лицевая|оборот|двусторонняя|односторонняя|цифровая|офсет|дуплекс|принтер|подложка|клеевой|пигмент|краска|высыхание|текстура|лак|лаком|уф
    """.trimIndent().split(Regex("""[|\s]+""")).filter(String::isNotBlank).associateWith { it }
    private val syntax = setOf("как", "какой", "какая", "какие", "какую", "что", "почему", "можно", "нужно", "лучше",
        "выбрать", "проверить", "подготовить", "сделать", "объясните", "между", "без", "или", "для", "при", "если", "после",
        "перед", "не", "чтобы", "чем", "отличаются", "влияет")
    private val wordTokens = Regex("""[\p{L}\p{M}\p{N}]+""")
    private val secrets = listOf(
        Regex("""(?iuU)\b(?:имя|фамилия|компания|организация|сотрудник|получатель|клиент|контакт|плательщик|проект|бренд|называется)\s*[:=]\s*[^;
]+"""),
        Regex("""(?iuU)\b(?:меня зовут|мо[её] имя|мо[яе] фамилия)\s+[^;
.!?]+"""),
        Regex("""(?iuU)\b(?:AZ[- ]?\d+|\d{1,2}[./-]\d{1,2}[./-]\d{2,4})\b"""),
        Regex("""«[^»]*»|"[^"]*"|„[^“]*“""")
    )
    // Extended patterns run locally before token projection; broken-up numbers, addresses and
    // handle spellings do not become print quantities or seemingly innocent fragments of the question.
    private val secondaryRedactions = listOf(
        Regex("""(?iuU)\b(?:vk\.com|vk\.ru|ok\.ru|t\.me|telegram\.me|wa\.me|instagram\.com)(?:/[^\s,;!?]+)?"""),
        Regex("""(?iuU)\b[\p{L}\d._-]+\s*(?:\[\s*собака\s*]|\(\s*собака\s*\)|\s+собака\s+|\s+at\s+)\s*[\p{L}\d.-]+\s*(?:\.|\s+точка\s+|\s+dot\s+)\s*[\p{L}]{2,12}\b"""),
        Regex("""(?iuU)\b(?:ул\.|улица|проспект|переулок|бульвар|шоссе|дом|квартира|подъезд)\s+[\p{L}\d.-]+(?:\s+[\p{L}-]+){0,3}(?:\s*[,№]?\s*\d{1,5}[\p{L}/\d-]*)?"""),
        Regex("""(?iuU)\b(?:карта|карты|сч[её]т|сч[её]та|полис|телеграм|telegram|whatsapp)\s*[:=№]\s*[^;\n]+"""),
        Regex("""(?iuU)(?:(?:ноль|один|два|три|четыре|пять|шесть|семь|восемь|девять)[, .()-]+){6,}(?:ноль|один|два|три|четыре|пять|шесть|семь|восемь|девять)\b""")
    )
    private val detailedRedactions = listOf(
        Regex("""(?iuU)\b(?:снилс|инн|огрн(?:ип)?|кпп|паспорт|бик|полис\s+омс|swift|iban|номер\s+(?:сч[её]та|карты|паспорта)|дата\s+рождения)\s*[:=№#]?\s*(?:[a-zа-я]{0,3}[- ]?)?\d[\d .()/\-]{2,36}\d"""),
        Regex("""(?iuU)\b(?:пароль|код\s+подтверждения|секрет|api[ _-]?key|токен|логин|password)\s*[:=№#]\s*[^;\n]+"""),
        Regex("""(?iuU)\b(?:индекс|почтовый\s+индекс|номер\s+доставки|трек(?:инг)?[ -]?номер)\s*[:=№#]?\s*[\p{L}\d-]*\d[\p{L}\d-]{3,30}\b"""),
        Regex("""(?iuU)\b(?:скриншот|вложение|файл|архив)\s*[:=]\s*[^;\n]+"""),
        Regex("""(?iuU)\b(?:bk|mail|ya|yandex|gmail)\s*[.(\[]?\s*(?:ru|com)\b""")
    )
    private val actionRequest = Regex("""(?iuU)\b(?:отмени(?:те|ть)?|измените|поменяй(?:те)?|замените|оформите|удалите|пришлите файл|повторите заказ)\b""")
    private val accountQuestion = Regex("""(?iuU)\b(?:мой заказ|моего заказа|этот заказ|этого заказа|по заказу|наша заявка|(?:заказ\p{L}*|заявк\p{L}*)\s*(?:№|номер\s+)\s*\d+|аз[- ]?\d+|az[- ]?\d+)\b""")

    /** Composes a question from public words, without a topic requirement. Unknown words and all
     * numbers disappear here; individually validated print parameters may be attached separately. */
    private fun safeQuestion(clean: String): String? {
        val words = wordTokens.findAll(clean).mapNotNull { lexicalGroups[it.value] }.take(45).toList()
        return words.takeIf { it.count { word -> word !in syntax } >= 2 }?.joinToString(" ")
    }

    private fun normalizedText(message: String): String? {
        if (message.isBlank() || message.length > 2400) return null
        return Normalizer.normalize(message, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("""[\p{Cf}\p{Cc}&&[^
]]"""), "")
    }

    private val properNamePhrase = Regex("""(?U)\b\p{Lu}\p{Ll}{1,30}(?:\s+\p{Lu}\p{Ll}{1,30}){1,3}\b""")
    private fun cleanup(normalized: String, knownPrivate: List<String>): String {
        val prefiltered = (detailedRedactions + privateFields + secrets + secondaryRedactions).fold(normalized) { s, rule -> rule.replace(s, " ") }
        val denied = knownPrivate.flatMap { value ->
            wordTokens.findAll(Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT))
                .map { it.value }.filter { it.length >= 2 }.take(30).toList()
        }.distinct().toSet()
        return wordTokens.replace(prefiltered) { token -> if (token.value in denied) " " else token.value }
    }

    fun prepareForDetection(message: String, knownPrivate: List<String> = emptyList()): String? =
        normalizedText(properNamePhrase.replace(message, " "))?.let { cleanup(it, knownPrivate) }
            ?.takeIf { it.any(Char::isLetter) }

    fun referencesOwnedOrder(message: String): Boolean =
        normalizedText(message)?.let(accountQuestion::containsMatchIn) ?: false

    /** Independently validate the exact serialized body, regardless of which path produced it. */
    fun verifiedOutbound(payload: String, order: Boolean): Boolean {
        if (payload.length !in 10..1200) return false
        val body = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return false
        if (body.toString() != payload || "задача" !in body) return false
        val productLabels = Product.entries.map { it.label }
        val subjectLabels = Subject.entries.map { it.label }
        fun literal(value: JsonElement, allowed: Collection<String>) =
            value is JsonPrimitive && value.isString && value.content in allowed
        fun integer(value: JsonElement, range: IntRange) =
            value is JsonPrimitive && !value.isString && value.intOrNull?.let { it in range } == true
        fun flags(value: JsonElement) = value is JsonPrimitive && !value.isString && value.booleanOrNull != null
        fun labels(value: JsonElement, allowed: Collection<String>, max: Int): Boolean =
            value is JsonArray && value.size in 1..max && value.distinct().size == value.size &&
                value.all { literal(it, allowed) }
        fun publicWording(value: JsonElement): Boolean =
            value is JsonPrimitive && value.isString && value.content.length in 3..480 &&
                value.content.split(' ').let { words ->
                    words.size in 2..45 && words.all { it in lexicalGroups } &&
                        words.count { it !in syntax } >= 2
                }
        val orderIntent = setOf("пояснить порядок выдачи", "пояснить сведения о стоимости и оплате",
            "пояснить текущую стадию заказа", "консультация о технических деталях уже оформленного заказа")
        if (order && "стадия" !in body) return false
        return body.all { (key, value) ->
            when (key) {
                "задача" -> literal(value, if (order) orderIntent else Topic.entries.map { it.label })
                "вопрос" -> publicWording(value)
                "стадия" -> order && literal(value, com.azarin.typography.bot.OrderStatus.entries
                    .filter { it != com.azarin.typography.bot.OrderStatus.PENDING }.map { it.label })
                "тип изделия" -> order && literal(value, productLabels)
                "место выдачи указано", "время выдачи указано", "оценка стоимости указана" -> order && flags(value)
                "изделие" -> !order && literal(value, productLabels)
                "изделия" -> !order && labels(value, productLabels, 3)
                "темы" -> !order && labels(value, subjectLabels, 4)
                "действие" -> !order && literal(value, setOf("сравнить и объяснить выбор"))
                "формат" -> !order && literal(value, PaperSize.entries.map { it.name })
                "тираж" -> !order && integer(value, 1..10_000)
                "сторон" -> !order && integer(value, 1..2)
                "бумага" -> !order && literal(value, setOf("мелованная 200–300 г/м²"))
                else -> false
            }
        }
    }

    /** A veto only permits another attempt if we actually remove the optional lexical question.
     * The remaining fixed print concepts carry the requested topic; no paraphrase/relabeling. */
    fun withoutOptionalWording(payload: String): String? {
        if (!verifiedOutbound(payload, order = false)) return null
        val body = Json.parseToJsonElement(payload).jsonObject
        if ("темы" !in body || "вопрос" !in body) return null
        return JsonObject(body.filterKeys { it != "вопрос" }).toString()
    }

    fun forOrder(message: String, order: WorkOrder, knownPrivate: List<String> = emptyList()): CloudOrderQuestion? {
        val clean = prepareForDetection(message, knownPrivate + listOfNotNull(order.contact, order.owner?.name, order.pickupAddress))
            ?: return null
        if (order.status == com.azarin.typography.bot.OrderStatus.PENDING ||
            privateIntent.findAll(clean).any { it.value !in setOf("мой заказ", "номер заказ", "номер заявк") } ||
            actionRequest.containsMatchIn(clean)) return null
        val question = safeQuestion(clean)
        val topic = when {
            Regex("забр|выдач|самовывоз").containsMatchIn(clean) -> "пояснить порядок выдачи"
            Regex("оплат|стоимост|цен[ауеы]|сколько").containsMatchIn(clean) -> "пояснить сведения о стоимости и оплате"
            Regex("статус|готов|когда|что с|где сейчас").containsMatchIn(clean) -> "пояснить текущую стадию заказа"
            else -> null
        }
        if (topic == null && question == null) return null
        // No ID, title, raw parameters, client-provided strings, free-form status, exact prices or timestamps.
        val projected = buildJsonObject {
            put("задача", topic ?: "консультация о технических деталях уже оформленного заказа")
            question?.let { put("вопрос", it) }
            put("стадия", order.status.label)
            val products = Product.entries.filter { it != Product.PRINT && it.match.containsMatchIn(order.productName().lowercase(Locale.ROOT)) }
            products.singleOrNull()?.let { put("тип изделия", it.label) }
            if (topic == "пояснить порядок выдачи") {
                put("место выдачи указано", !order.pickupAddress.isNullOrBlank())
                put("время выдачи указано", !order.pickupTime.isNullOrBlank())
            }
            if (topic == "пояснить сведения о стоимости и оплате")
                put("оценка стоимости указана", order.communicatedEstimate != null)
        }
        return CloudOrderQuestion(projected.toString())
    }

    fun compile(message: String, knownPrivate: List<String> = emptyList()): Request? {
        val normalized = normalizedText(message) ?: return null
        // Explicit references must be resolved only through the customer-scoped local order lookup.
        if (accountQuestion.containsMatchIn(normalized)) return null
        val clean = prepareForDetection(message, knownPrivate) ?: return null
        if (privateIntent.containsMatchIn(clean) || shopSpecific.containsMatchIn(clean) ||
            actionRequest.containsMatchIn(clean)) return null
        val wording = safeQuestion(clean)
        val subjects = Subject.entries.filter { it.marker.containsMatchIn(clean) }
        val topics = Topic.entries.filter { it.marker.containsMatchIn(clean) }
        val products = Product.entries.filter { it.match.containsMatchIn(clean) }
            .let { matches -> if (matches.size > 1) matches.filter { it != Product.PRINT } else matches }
        val compared = comparison.containsMatchIn(clean)
        val topic = topics.firstOrNull() ?: Topic.GUIDE.takeIf { subjects.isNotEmpty() || wording != null } ?: return null
        if (topic == Topic.QUOTE && products.size != 1) return null
        if (topic == Topic.GUIDE && products.isEmpty() && subjects.isEmpty() && wording == null) return null
        if (products.size > 1 && (!compared || products.size > 3)) return null
        if (subjects.size > 4) return null
        val product = products.singleOrNull()
        val size = namedFormat.findAll(clean).map { PaperSize.valueOf("A" + it.groupValues[1]) }.distinct().toList().singleOrNull()
        val quantity = sequenceOf(quantityAfter, quantityBefore).flatMap { it.findAll(clean) }
            .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { n -> n in 1..10_000 } }
            .distinct().toList().singleOrNull()
        val one = sidesOne.containsMatchIn(clean)
        val two = sidesTwo.containsMatchIn(clean)
        val sides = if (one.xor(two)) if (two) 2 else 1 else null
        val stock = standardCoated.containsMatchIn(clean) && !otherPaper.containsMatchIn(clean) &&
            weights.findAll(clean).all { it.groupValues[1].toIntOrNull() in setOf(200, 250, 300) }

        // No arbitrary money, identifiers, address fragments, history, file metadata, user/system text or catalog records.
        val synthetic = buildJsonObject {
            put("задача", topic.label)
            wording?.let { put("вопрос", it) }
            product?.let { put("изделие", it.label) }
            if (products.size > 1) putJsonArray("изделия") { products.forEach { add(it.label) } }
            if (subjects.isNotEmpty()) putJsonArray("темы") { subjects.forEach { add(it.label) } }
            if (compared && products.size + subjects.size >= 2) put("действие", "сравнить и объяснить выбор")
            size?.let { put("формат", it.name) }
            quantity?.let { put("тираж", it) }
            sides?.let { put("сторон", it) }
            if (stock) put("бумага", "мелованная 200–300 г/м²")
        }
        val price = if (topic == Topic.QUOTE) {
            if (product !in setOf(Product.LEAFLETS, Product.POSTCARDS, Product.POSTERS, Product.PRINT) ||
                !stock || size == null || quantity == null || sides == null ||
                unsupportedPrice.containsMatchIn(clean)) return null
            buildJsonObject {
                put("type", "digital_printing"); put("code", "мелованная_200-300г"); put("quantity", quantity.toString())
                put("width_mm", size.w); put("height_mm", size.h); put("sides", sides)
            }
        } else null
        return Request(synthetic.toString(), price)
    }
}

/** Constructed by the projection above, never from a serialized local order. */
class CloudOrderQuestion internal constructor(internal val publicText: String)

internal class CloudPrivacyBlocked : IllegalStateException("Запрос нельзя отправить в облако без клиентских данных.")

internal enum class PrivacyVerdict { CLEAR, SENSITIVE, UNAVAILABLE }

internal class LocalPrivacyJudge(private val verifier: LlmService?, private val timeoutMs: Long = 12_000) {
    suspend fun assess(candidate: String): PrivacyVerdict {
        val local = verifier ?: return PrivacyVerdict.UNAVAILABLE
        val output = try {
            withTimeoutOrNull(timeoutMs) {
                local.generateWithHistory(DECISION_PROMPT, emptyList(), candidate) {}
            }?.trim()?.uppercase(Locale.ROOT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return PrivacyVerdict.UNAVAILABLE
        }
        return when (output) {
            "NO" -> PrivacyVerdict.CLEAR
            "YES" -> PrivacyVerdict.SENSITIVE
            else -> PrivacyVerdict.UNAVAILABLE
        }
    }

    private companion object {
        const val DECISION_PROMPT = "You classify a Russian text for personal data. Extract personal identifiers silently. " +
            "Output YES for a person name or surname, email, phone, street address, private code, personal account, payment data, password, or a specific order reference. " +
            "Output NO if it has no such identifiers; for example, requests about printing methods, products, quantity, or paper format and generic order stage are NO. " +
            "Output exactly YES or NO without explaining."
    }
}

internal class ProtectedCloudText(
    private val cloud: LlmService,
    private val fallback: LlmService?,
    private val enabled: Boolean,
    private val waitMs: Long = 30_000L,
    private val judge: LocalPrivacyJudge = LocalPrivacyJudge(null),
    private val redact: (String) -> String? = { null },
    private val hasSpans: (String) -> Boolean? = { null },
    private val decisionModel: suspend (String) -> Boolean = { false }
) : LlmService {
    private suspend fun allowed(candidate: String, order: Boolean): Boolean {
        if (!CloudRequestFilter.verifiedOutbound(candidate, order)) return false
        return try {
            hasSpans(candidate) == false && judge.assess(candidate) == PrivacyVerdict.CLEAR &&
                decisionModel(candidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private fun redactSafely(text: String): String? = try {
        redact(text)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                             newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String =
        generate(systemPrompt, history, newUserPrompt, false, onUsage = onUsage)

    suspend fun generate(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String,
                         allowCloud: Boolean, decision: (String) -> Unit = {}, knownPrivate: List<String> = emptyList(), onUsage: (TokenUsage) -> Unit): String {
        val safe = if (enabled && allowCloud && !CloudRequestFilter.referencesOwnedOrder(newUserPrompt))
            CloudRequestFilter.prepareForDetection(newUserPrompt, knownPrivate)?.let(::redactSafely)
                ?.let { CloudRequestFilter.compile(it, knownPrivate) }
        else null
        if (safe == null) {
            decision(if (fallback == null) "Облачный вызов не выполнен." else "Облачный вызов не выполнен; использован локальный резерв.")
            return fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage) ?: throw CloudPrivacyBlocked()
        }
        var outbound = safe.publicText
        if (!allowed(outbound, order = false)) {
            // Fixed local pricing need not go through an AI call at all when cloud is vetoed.
            safe.localQuote?.let {
                decision("Проверка закрыла облачный маршрут. Стоимость рассчитана на компьютере.")
                return localPricingReply(it)
            }
            val reduced = CloudRequestFilter.withoutOptionalWording(outbound)
            if (reduced == null || !allowed(reduced, order = false)) {
                decision("Локальная проверка не разрешила облачную отправку.")
                return fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage) ?: throw CloudPrivacyBlocked()
            }
            decision("Из запроса убрана необязательная формулировка; оставшиеся параметры заново проверены всеми слоями.")
            outbound = reduced
        }
        decision("Запрос прошёл проверку формата и локальный вердикт перед облачной отправкой.")
        return try {
            val answer = withTimeoutOrNull(waitMs) {
                cloud.generateWithHistory(CLOUD_SYSTEM, emptyList(), outbound, onUsage)
            } ?: error("Облачная модель не ответила вовремя.")
            // Cloud never controls price, drafts, handoffs, file actions, or lookups.
            val harmless = answer.trim().takeIf {
                it.isNotBlank() && it.length <= 960 && !UNSAFE_REPLY.containsMatchIn(it)
            } ?: error("Облачная модель вернула неподходящий ответ.")
            safe.localQuote?.let(::localPricingReply) ?: buildJsonObject { put("reply", harmless) }.toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (fallback == null) throw failure
            decision("Облако не дало подходящего ответа; использован локальный резерв.")
            fallback.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
        }
    }

    private fun localPricingReply(line: JsonObject): String = buildJsonObject {
        put("reply", "Расчёт по указанному формату, тиражу и бумаге.")
        putJsonObject("pricing") { putJsonArray("lines") { add(line) } }
    }.toString()

    suspend fun answerOrder(question: CloudOrderQuestion, decision: (String) -> Unit = {}, onUsage: (TokenUsage) -> Unit): String? {
        if (!enabled || !allowed(question.publicText, order = true)) {
            decision("Локальная проверка не разрешила облачную отправку. Карточка отображается без облачного пояснения.")
            return null
        }
        decision("Очищенный вопрос о заказе прошёл локальную проверку перед отправкой.")
        val reply = withTimeoutOrNull(waitMs) {
            cloud.generateWithHistory(ORDER_SYSTEM, emptyList(), question.publicText, onUsage)
        }?.trim() ?: return null
        return reply.takeIf { it.length in 5..750 && !UNSAFE_REPLY.containsMatchIn(it) }
    }

    override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null

    private companion object {
        const val CLOUD_SYSTEM = "Ты консультант по печати. Получишь только общую тему и распознанные параметры. Ответь по-русски кратко, обычным текстом: объясни, сравни варианты или подскажи следующий шаг. Если не хватает важного параметра, задай один вопрос без личных данных. Не утверждай, что конкретная типография оказывает услугу, и не выдумывай её правила или наличие материалов. Не называй цену или сроки, не проси и не приводи контакты, адреса, данные людей и ссылки. Не создавай заказ. Для задачи расчёта коротко подтверди, какие параметры даны: цену посчитает отдельный калькулятор."
        const val ORDER_SYSTEM = "Ты консультант по печати. Ответь на очищенный вопрос об уже оформленном заказе обычным текстом по-русски. Карточка со статусом, точной ценой и выдачей отображается отдельно. Не дублируй и не придумывай реквизиты, сроки или адреса. Не говори, что заказ изменён, что его можно забрать, что он оплачен или отправлен: таких действий и данных у тебя нет. Не проси личные данные. Если деталей не хватает, поясни, что можно уточнить у штатного менеджера. Объясняй технические понятия, а не принимай решения по заказу."
        val UNSAFE_REPLY = Regex("""(?iuU)[{}<>`]|₽|\bруб(?:ль|ля|лей|\.)|https?://|(?:^|\s)@|(?:\d[ .()+-]*){9,}|(?:телефон|почта|email|паспорт|адрес)\s*[:=]""")
    }
}
