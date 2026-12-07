package com.azarin.typography.services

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
        GUIDE("выбор параметров печати", Regex("совету|порекомен|как выб|какие |подбери|чем отлич|хочу|можно ли|интересу"))
    }

    private enum class PaperSize(val w: Int, val h: Int) {
        A3(297, 420), A4(210, 297), A5(148, 210), A6(105, 148)
    }

    private val privateIntent = Regex("""(?U)(?:паспорт|\bснилс\b|\bинн\b|\bфио\b|дата рождения|номер (?:заказ|заявк)|личн\w* данн|персональн\w* данн|истори\w* переписк|адрес доставки|отгрузк|контакт\w* менеджер|поменяй заказ|мой заказ)""")
    private val privateFields = listOf(
        Regex("""(?iu)\b[\p{L}\d._%+\-]+@[\p{L}\d.-]+\.[\p{L}]{2,}\b"""),
        Regex("""(?iu)(?<![\p{L}\d])@[\p{L}\d_]{3,}"""),
        Regex("""(?iu)\b(?:https?://|t\.me/|www\.)\S+"""),
        Regex("""(?<!\d)(?:\+?\d[ \u00a0().\-]*){10,19}(?!\d)"""),
        Regex("""(?iu)\b(?:телефон|тел\.|почта|e-?mail|фио|паспорт|снилс|инн|адрес)\s*[:=]\s*[^;\n]+""")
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

    fun compile(message: String): Request? {
        if (message.isBlank() || message.length > 2400) return null
        val normalized = Normalizer.normalize(message, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("""[\p{Cf}\p{Cc}&&[^\n]]"""), "")
        if (privateIntent.containsMatchIn(normalized)) return null
        val clean = privateFields.fold(normalized) { s, rule -> rule.replace(s, " ") }
        val topics = Topic.entries.filter { it.marker.containsMatchIn(clean) }
        val topic = topics.firstOrNull() ?: return null
        val products = Product.entries.filter { it.match.containsMatchIn(clean) }
            .let { matches -> if (matches.size > 1) matches.filter { it != Product.PRINT } else matches }
        val product = products.singleOrNull() ?: return null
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
            put("изделие", product.label)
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

internal class CloudPrivacyBlocked : IllegalStateException("Запрос нельзя отправить в облако без клиентских данных.")

internal class ProtectedCloudText(
    private val cloud: LlmService,
    private val fallback: LlmService?,
    private val enabled: Boolean,
    private val waitMs: Long = 30_000L
) : LlmService {
    override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                             newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String =
        generate(systemPrompt, history, newUserPrompt, false, onUsage = onUsage)

    suspend fun generate(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String,
                         allowCloud: Boolean, decision: (String) -> Unit = {}, onUsage: (TokenUsage) -> Unit): String {
        val safe = if (enabled && allowCloud) CloudRequestFilter.compile(newUserPrompt) else null
        if (safe == null) {
            decision(if (fallback == null) "Облачный вызов не выполнен." else "Облачный вызов не выполнен; использован локальный резерв.")
            return fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage) ?: throw CloudPrivacyBlocked()
        }
        decision("Для облака подготовлены только параметры печати, без переписки и вложений.")
        return try {
            val answer = withTimeoutOrNull(waitMs) {
                cloud.generateWithHistory(CLOUD_SYSTEM, emptyList(), safe.publicText, onUsage)
            } ?: error("Облачная модель не ответила вовремя.")
            // Cloud never controls price, drafts, handoffs, file actions, or lookups.
            val harmless = answer.trim().takeIf {
                it.isNotBlank() && it.length <= 960 && !UNSAFE_REPLY.containsMatchIn(it)
            } ?: error("Облачная модель вернула неподходящий ответ.")
            safe.localQuote?.let { line ->
                buildJsonObject {
                    put("reply", "Расчёт по указанному формату, тиражу и бумаге.")
                    putJsonObject("pricing") { putJsonArray("lines") { add(line) } }
                }.toString()
            } ?: buildJsonObject { put("reply", harmless) }.toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (fallback == null) throw failure
            decision("Облако не дало подходящего ответа; использован локальный резерв.")
            fallback.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
        }
    }

    override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null

    private companion object {
        const val CLOUD_SYSTEM = "Ты консультант по печати. Получишь только условные параметры изделия. Ответь по-русски кратко, обычным текстом. Не называй цену или сроки, не проси и не приводи контакты, адреса, данные людей и ссылки. Не создавай заказ. Для задачи расчёта коротко подтверди, какие параметры даны: цену посчитает отдельный калькулятор."
        val UNSAFE_REPLY = Regex("""(?iuU)[{}<>`]|₽|\bруб(?:ль|ля|лей|\.)|https?://|(?:^|\s)@|(?:\d[ .()+-]*){9,}|(?:телефон|почта|email|паспорт|адрес)\s*[:=]""")
    }
}
