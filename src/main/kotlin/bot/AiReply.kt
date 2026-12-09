package com.azarin.typography.bot

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import com.azarin.typography.desktop.AppSettings
import java.util.UUID

@Serializable
internal data class AiOrderDraft(
    val product: String, val quantity: String, val details: String,
    val id: String = UUID.randomUUID().toString().take(12), val estimate: String? = null, val estimateRub: String? = null,
    val files: List<Long> = emptyList(), val revision: Long? = null, val revisionAt: Long? = null,
    val estimateDeliveredAt: Long? = null
) {
    fun summary() = listOf("Изделие: $product", "Тираж: $quantity", details, estimate.orEmpty()).filter(String::isNotBlank).joinToString("\n")
}

internal data class PricingOption(val label: String, val lines: List<PricingLine>, val order: AiOrderDraft?)

internal data class PrototypeRequest(val prompt: String)

internal data class CartAction(
    val action: String,
    val index: Int? = null,
    val product: String = "",
    val quantity: String = "",
    val details: String = ""
)

internal data class AiReply(
    val text: String, val order: AiOrderDraft? = null,
    val handoff: String? = null, val preferredName: String? = null, val pricing: List<PricingLine>? = null,
    val options: List<PricingOption> = emptyList(), val lookup: LookupRequest? = null,
    val checkPrice: List<PricingLine>? = null, val prototype: PrototypeRequest? = null,
    val cart: CartAction? = null,
    val malformed: Boolean = false
) {
    fun auditDetails(): String = buildList {
        if (malformed) add("Модель вернула ответ в некорректном формате.")
        if (text.isNotBlank()) add("Ответ модели:\n$text")
        checkPrice?.takeIf(List<PricingLine>::isNotEmpty)?.let { lines ->
            add("Проверила прайс:\n" + lines.joinToString("\n") {
                listOfNotNull(it.type, it.code, it.quantity,
                    it.width_mm?.let { width -> "${width}×${it.height_mm ?: "?"} мм" }, it.sides?.let { sides -> "$sides стор." })
                    .joinToString(" · ")
            })
        }
        pricing?.takeIf(List<PricingLine>::isNotEmpty)?.let { lines ->
            add("Запросила расчёт:\n" + lines.joinToString("\n") {
                listOfNotNull(it.type, it.code, it.quantity,
                    it.width_mm?.let { width -> "${width}×${it.height_mm ?: "?"} мм" }, it.sides?.let { sides -> "$sides стор." })
                    .joinToString(" · ")
            })
        }
        if (options.isNotEmpty()) add("Предложила варианты: " + options.joinToString { it.label })
        prototype?.let { add("Запросила генерацию прототипа:\n${it.prompt}") }
        cart?.let { add("Изменение корзины: ${it.action} ${it.product}".trim()) }
        order?.let { add("Предложила " + (if (it.revision != null) "изменить заявку" else "создать черновик") + ":\n" + it.summary()) }
        lookup?.let { add("Запросила поиск: " + if (it.type == "orders") "заказы" else "переписка") }
        handoff?.let { add("Предложила менеджера: $it") }
        if (preferredName != null) add("Предложила сохранить имя клиента.")
    }.joinToString("\n\n")

    companion object {
        fun read(answer: String): AiReply {
            val trimmed = hiddenThought.replace(answer.take(24_000), "").trim()
            val starts = Regex("""\{\s*"(?:reply|pricing|check_price|prototype|cart|order|lookup|handoff|preferred_name)"\s*:""")
                .findAll(trimmed).take(16).map { it.range.first }.toList()
            var parsed: JsonObject? = null
            for (start in starts) {
                val objectText = extractJsonObject(trimmed, start) ?: break
                val candidate = runCatching { Json.parseToJsonElement(objectText) as? JsonObject }.getOrNull()
                if (candidate != null) {
                    parsed = candidate
                    break
                }
            }
            if (parsed == null) {
                val containsControl = starts.isNotEmpty() || trimmed.startsWith('{') ||
                    trimmed.startsWith("```json", ignoreCase = true)
                return if (containsControl) AiReply("", malformed = true) else AiReply(plainAiText(trimmed).take(3450))
            }
            val message = parsed.text("reply", 3300)
            val order = (parsed["order"] as? JsonObject)?.draft()
            val pricing = parsed["pricing"] as? JsonObject
            val options = (pricing?.get("options") as? JsonArray).orEmpty().take(4).mapNotNull { item ->
                val option = item as? JsonObject ?: return@mapNotNull null
                val lines = AiPricing.readLines(option)?.takeIf(List<PricingLine>::isNotEmpty) ?: return@mapNotNull null
                PricingOption(option.text("label", 55), lines, (option["order"] as? JsonObject)?.draft())
            }
            val lookup = (parsed["lookup"] as? JsonObject)?.let {
                val type = it.text("type", 15)
                val number = it.text("number", 30).substringAfterLast('-').toLongOrNull()?.takeIf { id -> id > 0 }
                if (type in setOf("history", "orders")) LookupRequest(type, it.text("query", 140), number) else null
            }
            val reason = (parsed["handoff"] as? JsonObject)?.text("reason", 400)?.takeIf(String::isNotBlank)
            val name = parsed.text("preferred_name", 64).takeIf(String::isNotBlank)
            val lines = AiPricing.readLines(pricing)?.takeIf(List<PricingLine>::isNotEmpty)
            val checkLines = AiPricing.readLines(parsed["check_price"])?.takeIf(List<PricingLine>::isNotEmpty)
            val prototype = (parsed["prototype"] as? JsonObject)?.text("prompt", 1200)
                ?.takeIf(String::isNotBlank)?.let(::PrototypeRequest)
            val cart = (parsed["cart"] as? JsonObject)?.let { obj ->
                val act = obj.text("action", 20).lowercase()
                if (act in setOf("add", "replace", "remove", "clear", "show")) {
                    CartAction(
                        action = act,
                        index = (obj["index"] as? JsonPrimitive)?.intOrNull,
                        product = obj.text("product", 140),
                        quantity = obj.text("quantity", 100),
                        details = obj.text("details", 1000)
                    )
                } else null
            }
            val malformed = message.isBlank() && order == null && reason == null && name == null &&
                lines.isNullOrEmpty() && options.isEmpty() && lookup == null && checkLines.isNullOrEmpty() && prototype == null && cart == null
            return AiReply(message, order, reason, name, lines, options, lookup, checkLines, prototype, cart, malformed)
        }

        internal fun extractJsonObject(text: String, start: Int): String? {
            var depth = 0
            var quoted = false
            var escaped = false
            for (index in start until text.length) {
                val char = text[index]
                if (quoted) {
                    if (escaped) escaped = false
                    else if (char == '\\') escaped = true
                    else if (char == '"') quoted = false
                    continue
                }
                when (char) {
                    '"' -> quoted = true
                    '{' -> depth++
                    '}' -> if (--depth == 0) return text.substring(start, index + 1)
                }
            }
            return null
        }

        private fun JsonObject.draft(): AiOrderDraft? {
            val product = text("product", 140)
            val quantity = text("quantity", 100)
            val files = (get("files") as? JsonArray).orEmpty().take(8).mapNotNull { (it as? JsonPrimitive)?.longOrNull }
            val revision = text("number", 30).substringAfterLast('-').toLongOrNull()?.takeIf { it > 0 }
            return if (product.isNotBlank() && quantity.isNotBlank())
                AiOrderDraft(product, quantity, text("details", 1000), files = files, revision = revision) else null
        }

        private fun JsonObject.text(name: String, limit: Int) =
            plainAiText((get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()).take(limit)
    }
}

private val hiddenThought = Regex("""(?is)<(?:think|reasoning)>.*?(?:</(?:think|reasoning)>|$)""")

internal fun plainAiText(text: String): String = text
    .replace(hiddenThought, "")
    .replace(Regex("""\\([*_`~])"""), "$1")
    .replace(Regex("(?m)^\\s*`{3}[^\\r\\n]*$"), "")
    .replace(Regex("!?(?:\\[([^\\]\\n]*)\\])\\((https?://[^\\s)]+)\\)"), "$1 ($2)")
    .replace(Regex("(?m)^\\h{0,3}(?:#{1,6}|>)\\h*"), "")
    .replace(Regex("(?m)^\\h*[-+*]\\h+"), "• ")
    .replace(Regex("</?(?:b|strong|i|em|s|u|code|pre|span|a|blockquote)[^>]*>", RegexOption.IGNORE_CASE), "")
    .replace(Regex("(?<=\\p{Alnum})_(?=\\p{Alnum})"), "\u0001")
    .replace(Regex("[*`_~]"), "")
    .replace('\u0001', '_')
    .replace(Regex("\\n{3,}"), "\n\n").trim()
