package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

@Serializable
data class Faq(val triggers: List<String>, val answer: String, val exact: Boolean = false, val flowId: String? = null) {
    fun matches(text: String): Boolean = matchLength(text) > 0

    internal fun matchLength(text: String): Int {
        val normalized = normalizeFaqText(text)
        return triggers.mapNotNull { phrase ->
            val term = normalizeFaqText(phrase)
            val matches = if (exact) normalized.trimEnd('?', '.', '!', '…') == term.trimEnd('?', '.', '!', '…')
            else Regex("(?<![\\p{L}\\p{N}])${Regex.escape(term)}(?![\\p{L}\\p{N}])").containsMatchIn(normalized)
            term.length.takeIf { matches }
        }.maxOrNull() ?: 0
    }
}

private val faqSpacing = Regex("""[\s\p{Pd}]+""")

private fun normalizeFaqText(text: String): String = text.lowercase().replace('ё', 'е').replace(faqSpacing, " ").trim()

@Serializable
enum class FlowCategory(val title: String) {
    PRINT("Полиграфия"), BUSINESS("Для бизнеса и мероприятий"), LARGE("Вывески и широкоформатная печать"),
    GIFTS("Сувениры и фото"), PRODUCTION("Резка, печать на деталях и отделка"),
    SERVICE("Макеты и повторные заказы"), OTHER("Другие услуги");

    override fun toString() = title
}

@Serializable
data class OrderFlow(
    val name: String,
    val questions: List<FlowQuestion>,
    val id: String = UUID.randomUUID().toString().take(12),
    val price: FlowPrice? = null,
    val category: FlowCategory? = null
) {
    val menuCategory: FlowCategory get() = category ?: when (id) {
        "az-business-cards", "az-flyers", "az-booklets", "az-catalogs", "az-notebooks", "az-calendars" -> FlowCategory.PRINT
        "az-stickers", "az-bags" -> FlowCategory.BUSINESS
        "az-banners", "az-posters", "az-signs" -> FlowCategory.LARGE
        "az-badges", "az-photo" -> FlowCategory.GIFTS
        "az-cutting", "az-uv", "az-finish" -> FlowCategory.PRODUCTION
        else -> FlowCategory.OTHER
    }

    fun validate() {
        price?.validate(questions)
        require(name.isNotBlank() && name.length <= 48) { "Назовите сценарий (до 48 символов)." }
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,20}"))) { "Неверный идентификатор сценария." }
        require(questions.size in 1..12) { "В сценарии «$name» должно быть от 1 до 12 вопросов." }
        require(questions.map { it.id }.toSet().size == questions.size) { "Вопросы должны иметь разные идентификаторы." }
        questions.forEachIndexed { index, question ->
            require(question.id.matches(Regex("[a-zA-Z0-9_-]{1,20}"))) { "Неверный идентификатор вопроса." }
            require(question.prompt.isNotBlank() && question.prompt.length <= 140) {
                "Сценарий «$name», вопрос ${index + 1}. Введите текст до 140 символов."
            }
            require((question.type == QuestionType.CHOICE) == question.options.isNotEmpty()) {
                "Укажите варианты для вопроса с кнопками."
            }
            require(question.options.size <= 8 && question.options.distinct().size == question.options.size &&
                question.options.all { it.isNotBlank() && it.length <= 48 }) {
                "Для вопроса можно задать до 8 разных вариантов по 48 символов."
            }
            if (question.whenQuestion.isNotEmpty()) {
                val previous = questions.take(index).firstOrNull { it.id == question.whenQuestion }
                require(previous != null && question.whenAnswer in previous.options) {
                    "Проверьте условие вопроса ${index + 1} в сценарии «$name». Нужен вариант предыдущего вопроса."
                }
            }
        }
    }
}

@Serializable
enum class QuestionType(val label: String) {
    TEXT("Текст"), NUMBER("Число"), CHOICE("Кнопки");
    override fun toString() = label
}

@Serializable
data class FlowQuestion(
    val prompt: String,
    val type: QuestionType = QuestionType.TEXT,
    val options: List<String> = emptyList(),
    val optional: Boolean = false,
    val whenQuestion: String = "",
    val whenAnswer: String = "",
    val id: String = UUID.randomUUID().toString().take(8)
) {
    internal val expectsDimensions: Boolean
        get() = type == QuestionType.TEXT && Regex("(?iu)размер(?:ы)?.*(?:в мм|в сложенном виде)").containsMatchIn(prompt)

    fun accepts(answer: String): Boolean = when (type) {
        QuestionType.TEXT -> answer.isNotBlank() && answer.length <= 140 &&
            (!expectsDimensions || parsePrintDimensions(answer, defaultMillimetres = true) != null)
        QuestionType.NUMBER -> answer.length <= 24 &&
            answer.replace(',', '.').toBigDecimalOrNull()?.let { it > BigDecimal.ZERO && it <= BigDecimal("1000000000") && it.scale() in 0..6 } == true
        QuestionType.CHOICE -> answer in options
    }
}

class FlowRun(val flow: OrderFlow) {
    val answers = linkedMapOf<String, String>()
    val current: FlowQuestion?
        get() = flow.questions.firstOrNull {
            it.id !in answers && (it.whenQuestion.isEmpty() || answers[it.whenQuestion] == it.whenAnswer)
        }

    fun back(): Boolean {
        val last = answers.keys.lastOrNull() ?: return false
        answers.remove(last)
        return true
    }

    fun summary(): String = flow.questions.mapNotNull { question ->
        answers[question.id]?.takeIf(String::isNotEmpty)?.let { "${question.prompt}\n$it" }
    }.joinToString("\n\n").let { details ->
        val price = flow.price?.calculate(answers) ?: return@let details
        "$details\n\nПредварительная стоимость: $price ₽"
    }
}

@Serializable
data class FlowPrice(val base: String, val perUnit: String, val quantityQuestion: String = "") {
    private fun amount(value: String) = value.trim().replace(',', '.').ifBlank { "0" }.toBigDecimalOrNull()
        ?.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal("1000000000") && it.scale() in 0..2 }
        ?: throw IllegalArgumentException("Для стоимости введите число от 0 до 1 000 000 000, до двух знаков после запятой.")

    fun validate(questions: List<FlowQuestion>) {
        val fixed = amount(base)
        val unit = amount(perUnit)
        require(fixed > BigDecimal.ZERO || unit > BigDecimal.ZERO) { "Задайте фиксированную цену или цену за единицу." }
        if (unit > BigDecimal.ZERO) {
            require(questions.any {
                it.id == quantityQuestion && it.type == QuestionType.NUMBER && !it.optional && it.whenQuestion.isBlank()
            }) { "Для цены за единицу выберите обязательный числовой вопрос, который видят все клиенты." }
        }
    }

    fun calculate(answers: Map<String, String>): String? {
        val fixed = amount(base)
        val unit = amount(perUnit)
        val quantity = if (unit.signum() == 0) BigDecimal.ZERO
            else answers[quantityQuestion]?.replace(',', '.')?.toBigDecimalOrNull() ?: return null
        return (fixed + unit * quantity).setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
    }
}
