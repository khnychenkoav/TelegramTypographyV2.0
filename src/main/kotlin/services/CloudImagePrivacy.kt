package com.azarin.typography.services

import kotlinx.coroutines.CancellationException

/** Reconstructs a design brief from fixed labels. User text and model-generated prose never become an API prompt. */
internal object CloudImageProjection {
    private val subjects = listOf(
        "цветы и листья" to "цвет(?:ок|к|ы|ам|ов|оч)|листь|растен|флорист",
        "горы и пейзаж" to "гор[ыа]|пейзаж|ландшафт",
        "морские мотивы" to "море|морск|океан|волн",
        "кофе и чашка" to "кофе|чашк|кофейн",
        "кошка" to "кошк|кот[а-я]*",
        "собака" to "собак|п[её]с",
        "космические мотивы" to "космос|планет|зв[её]зд|лун",
        "геометрический узор" to "абстрак|геометр|фигур|узор",
        "праздничные мотивы" to "праздник|празднич|конфетти|новогод|гирлянд",
        "игровые мотивы" to "игров|кибер|гейм|пиксел",
        "лес и деревья" to "лес|деревь|лесн",
        "силуэт птицы" to "птиц|вороб|голуб[ьи]"
    ).map { (label, pattern) -> label to Regex("""(?iuU)\b(?:$pattern)\p{L}*\b""") }
    private val styles = mapOf("минимализм" to "минимал", "плоская иллюстрация" to "вектор|плоск",
        "акварель" to "акварел", "ретро-иллюстрация" to "ретро|винтаж", "неоновая иллюстрация" to "неон")
    private val colors = mapOf("синий" to "син|голуб", "зелёный" to "зел", "красный" to "красн",
        "белый" to "бел", "чёрный" to "ч[её]рн", "оранжевый" to "оранж", "фиолетовый" to "фиолет",
        "жёлтый" to "ж[её]лт", "розовый" to "розов", "золотистый" to "золот")

    fun compile(prompt: String): String? {
        val source = CloudRequestFilter.prepareForDetection(prompt) ?: return null
        val objects = subjects.filter { it.second.containsMatchIn(source) }.map { it.first }.take(3)
        if (objects.isEmpty()) return null
        fun select(dictionary: Map<String, String>, max: Int) = dictionary.filterValues {
            Regex("""(?iuU)\b(?:$it)\p{L}*\b""").containsMatchIn(source)
        }.keys.take(max).joinToString(", ")
        return listOf("Концепт для печати. Мотивы: ${objects.joinToString(", ")}.",
            select(styles, 2).takeIf(String::isNotBlank)?.let { "Стиль: $it." },
            select(colors, 4).takeIf(String::isNotBlank)?.let { "Палитра: $it." },
            "Без надписей, логотипов, портретов, номеров и реквизитов.").filterNotNull().joinToString(" ")
    }
}

internal class ProtectedCloudImage(
    private val cloud: LlmService,
    private val judge: LocalPrivacyJudge,
    private val redact: (String) -> String?,
    private val spans: (String) -> Boolean?,
    private val decision: suspend (String) -> Boolean
) : LlmService {
    override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
        newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String = throw CloudPrivacyBlocked()

    override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? {
        val safe = try {
            val cleaned = CloudRequestFilter.prepareForDetection(prompt)?.let(redact)
            cleaned?.let(CloudImageProjection::compile)?.takeIf {
                spans(it) == false && judge.assess(it) == PrivacyVerdict.CLEAR && decision(it)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: throw CloudPrivacyBlocked()
        return cloud.generateImage(safe, onUsage)
    }
}
