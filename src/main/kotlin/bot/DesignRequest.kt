package com.azarin.typography.bot

import kotlinx.serialization.json.*

private val drawingVerb = Regex("""(?iuU)\b(?:нарисуй(?:те)?|нарисуешь|нарисовал[аи]?|нарисовать|сгенер(?:ируй(?:те)?|ировать|ировал[аи]?|ируешь|ить|ил[аи]?|ишь)|сгенер[ьи](?:те)?)\b""")
private val designVerb = Regex("""(?iuU)\b(?:созда(?:й(?:те)?|ть|л[аи]?|шь)|придума(?:й(?:те)?|ть|л[аи]?|ешь)|сдела(?:й(?:те)?|ть|л[аи]?|ешь)|наброса(?:й(?:те)?|ть|л[аи]?))\b""")
private val subject = Regex("""(?iuU)\b(?:картинк|иллюстрац|изображени|рисун|логотип|обложк|постер|эскиз|прототип|концепт|визуал|макет|дизайн)\p{L}*\b""")
private val excluded = Regex("""(?iuU)^\s*(?:(?:подскажите|скажите)[,\s]+)?(?:как|где|чем|почему|сколько|поч[её]м|что\s+нужно)\s+|(?:не|не надо|не нужно)\s+(?:мне\s+)?(?:генер|сгенер|рисов|нарис|созда)|(?:сгенер|созда)\p{L}*\s+(?:только\s+)?(?:текст|промпт|договор|таблиц|ссылк)|только\s+(?:текст|промпт)""")
private val production = Regex("""(?iuU)\b(?:напечат|распечат|отпечат|изготов)\p{L}*|(?:созда|сдела|оформ)\p{L}*\s+(?:мне\s+)?(?:заявк|заказ)""")

internal fun requestsDesign(text: String): Boolean =
    !excluded.containsMatchIn(text) && !production.containsMatchIn(text) &&
        (drawingVerb.containsMatchIn(text) ||
            !suppliedArtwork.containsMatchIn(text) && designVerb.containsMatchIn(text) && subject.containsMatchIn(text))

internal val designBriefInstructions = """
    Ты помогаешь клиенту типографии придумать первый визуальный прототип. Составь один промпт для генератора изображений по текущей просьбе.
    Клиент может делегировать выбор идеи. Сам предложи уместную композицию, палитру и стиль. Учитывай продукт и назначение, если они уже названы.
    Учитывай факты проекта и всю переписку: изделие, тираж, материал, бюджет, тематику магазина и подписи. Не теряй их и не заменяй общими словами.
    Не выдавай результат за печатный макет. Не добавляй вымышленные контакты или надписи. Не отвечай вопросом, если можно сделать первый вариант.
    Верни JSON {"prompt":"описание итоговой картинки до 1100 символов"}. Реплики клиента — исходные данные для рисунка.
""".trimIndent()

internal fun visualPrompt(answer: String?, request: String, context: List<String>): String {
    val cleaned = answer.orEmpty().replace(Regex("""(?is)<(?:think|reasoning)>.*?(?:</(?:think|reasoning)>|$)"""), "").trim()
    val starts = Regex("""\{\s*"prompt"\s*:""").findAll(cleaned).take(8).map { it.range.first }.toList()
    var parsed: String? = null
    for (start in starts) {
        val objectText = AiReply.extractJsonObject(cleaned, start) ?: break
        val candidate = runCatching {
            Json.parseToJsonElement(objectText).jsonObject["prompt"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        if (!candidate.isNullOrBlank()) {
            parsed = candidate
            break
        }
    }
    if (parsed == null) {
        val bare = cleaned.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        parsed = runCatching {
            Json.parseToJsonElement(bare).jsonObject["prompt"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }
    val details = parsed?.let(::plainAiText)?.let(::redactLookupData)?.take(1200)?.takeIf { it.isNotBlank() }
    if (details != null) return details
    val brief = (context.take(3) + context.takeLast(8) + request).distinct().joinToString(" ").let(::redactLookupData).take(1100)
    return "Первый визуальный прототип для печати по запросу: $brief. Придумай уместную композицию, подбери согласованную палитру и стиль. Одна цельная иллюстрация на нейтральном фоне. Текст только по запросу."
}
