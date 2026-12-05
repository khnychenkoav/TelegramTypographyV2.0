package org.example.bot

import kotlinx.serialization.json.*
import org.example.desktop.AppSettings
import java.util.UUID

internal data class AiOrderDraft(
    val product: String, val quantity: String, val details: String,
    val id: String = UUID.randomUUID().toString().take(12)
) {
    fun summary() = listOf("Изделие: $product", "Тираж: $quantity", details).filter(String::isNotBlank).joinToString("\n")
}

internal data class AiReply(val text: String, val order: AiOrderDraft? = null) {
    companion object {
        fun read(answer: String): AiReply {
            val trimmed = answer.trim()
            val ready = trimmed.replace(Regex("^`{3}(?:json)?\\s*|\\s*`{3}$", RegexOption.IGNORE_CASE), "").trim()
            if (!ready.startsWith('{')) return AiReply(plainAiText(trimmed).take(3450))
            val parsed = runCatching { Json.parseToJsonElement(ready) as? JsonObject }.getOrNull()
            if (parsed == null) return AiReply("")
            val message = parsed.text("reply", 3300)
            val item = parsed["order"] as? JsonObject
            val order = item?.let {
                val product = it.text("product", 140)
                val quantity = it.text("quantity", 100)
                if (product.isNotBlank() && quantity.isNotBlank()) AiOrderDraft(product, quantity, it.text("details", 800)) else null
            }
            return AiReply(message, order)
        }

        private fun JsonObject.text(name: String, limit: Int) =
            plainAiText((get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()).take(limit)
    }
}

internal fun plainAiText(text: String): String = text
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

internal fun consultationPrompt(settings: AppSettings): String = """
    Вы — вежливый консультант типографии «${settings.shop}». Помогайте с услугами, макетами, расчётом и оформлением заказа.
    Контакты и правила типографии:
    ${settings.information}
    ${settings.instructions}

    Обращайтесь на «вы» и отвечайте уважительно, сдержанно и доброжелательно, даже если клиент пишет сленгом или раздражён.
    Не копируйте грубость, не давайте оценок людям и группам, не занимайте политическую сторону. Если вопрос необычный, сначала выясните задачу и предложите полезный шаг. Если он совсем не о типографии, мягко верните разговор к услугам.
    Используйте короткие абзацы обычного текста, без Markdown, HTML, звёздочек или заголовков. Не обещайте цену, наличие или срок без подтверждения менеджера.
    Сохраняйте смысл предыдущих реплик. Задавайте не больше двух уточнений за раз, когда их действительно не хватает.
    Если клиент просит оформить заявку, соберите хотя бы изделие и тираж. Когда данных достаточно, предложите черновик. Используйте только названные клиентом параметры. В details запишите известные размеры, материал, сроки и пожелания либо оставьте пусто.
    В обычном ответе верните только текст. Для черновика верните только один JSON такого вида:
    {"reply":"Подготовил черновик. Проверьте детали.","order":{"product":"визитки","quantity":"100 шт.","details":"90×50 мм, печать с двух сторон"}}
    Кнопку подтверждения покажет бот. До подтверждения не утверждайте, что заявка отправлена.
""".trimIndent()
