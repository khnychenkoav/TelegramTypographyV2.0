package org.example.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import org.example.desktop.FlowRun
import org.example.desktop.FlowCategory
import org.example.desktop.OrderFlow
import org.example.desktop.QuestionType

class FlowHandler(private val flows: List<OrderFlow>) {
    private val active = java.util.concurrent.ConcurrentHashMap<Long, FlowRun>()

    fun clear(chat: Long) {
        active.remove(chat)
    }

    private val sections = flows.groupBy(OrderFlow::menuCategory)
    private val pageSize = 8

    private fun showCatalog(show: (String, InlineKeyboardMarkup) -> Unit) {
        val single = sections.keys.singleOrNull()
        if (single != null) {
            showSection(single, 0, show)
            return
        }
        val buttons = FlowCategory.entries.filter { it in sections }.map { groupButton(it, 0, it.title) }
        show("Выберите раздел услуг.", keyboard(buttons + mainMenu()))
    }

    private fun showSection(section: FlowCategory, page: Int, show: (String, InlineKeyboardMarkup) -> Unit) {
        val available = sections[section] ?: return
        if (page !in 0..available.lastIndex / pageSize) return
        val buttons = buildList {
            addAll(available.drop(page * pageSize).take(pageSize).map { button(it.name, "flow:open:${it.id}") })
            if (page > 0) add(groupButton(section, page - 1, "Предыдущие услуги"))
            if ((page + 1) * pageSize < available.size) add(groupButton(section, page + 1, "Ещё услуги"))
            if (sections.size > 1) add(button("Все разделы", "flow:menu"))
            add(mainMenu())
        }
        show("${section.title}\n\nВыберите услугу, чтобы оставить заявку.", keyboard(buttons))
    }

    private fun groupButton(section: FlowCategory, page: Int, label: String) =
        button(label, "flow:group:${section.name}:$page")

    fun callback(
        chat: Long, data: String, show: (String, InlineKeyboardMarkup) -> Unit,
        beginOrder: (String) -> Unit
    ): Boolean {
        if (!data.startsWith("flow:")) return false
        if (data == "flow:menu") {
            clear(chat)
            showCatalog(show)
            return true
        }
        if (data.startsWith("flow:group:")) {
            val (category, page) = data.removePrefix("flow:group:").split(':').takeIf { it.size == 2 } ?: return true
            val section = FlowCategory.entries.firstOrNull { it.name == category } ?: return true
            clear(chat)
            showSection(section, page.toIntOrNull() ?: return true, show)
            return true
        }
        if (data.startsWith("flow:open:")) {
            flows.firstOrNull { it.id == data.substringAfterLast(':') }?.let {
                val run = FlowRun(it)
                active[chat] = run
                render(run, show)
            }
            return true
        }
        val run = active[chat] ?: return true
        val question = run.current
        when {
            data == "flow:back" -> {
                if (run.back()) render(run, show)
                else {
                    clear(chat)
                    val section = run.flow.menuCategory
                    val index = sections.getValue(section).indexOf(run.flow)
                    showSection(section, index / pageSize, show)
                }
            }
            question?.optional == true && data == "flow:skip:${question.id}" -> {
                run.answers[question.id] = ""
                render(run, show)
            }
            data == "flow:send" && question == null -> {
                beginOrder("Новая заявка · ${run.flow.name}\n\n${run.summary()}")
            }
            question?.type == QuestionType.CHOICE && data.startsWith("flow:pick:${question.id}:") -> {
                val choice = data.substringAfterLast(':').toIntOrNull()?.let(question.options::getOrNull)
                if (choice != null) {
                    run.answers[question.id] = choice
                    render(run, show)
                }
            }
        }
        return true
    }

    fun text(chat: Long, text: String, show: (String, InlineKeyboardMarkup) -> Unit): Boolean {
        val run = active[chat] ?: return false
        val question = run.current
        val answer = text.trim()
        if (question != null && question.type != QuestionType.CHOICE && question.accepts(answer)) {
            run.answers[question.id] = answer
            render(run, show)
        } else {
            val help = when (question?.type) {
                QuestionType.TEXT -> if (question.expectsDimensions) "Укажите размер, например 105×148 мм, А6 или Ø50 мм." else "Напишите, пожалуйста, ответ до 140 символов."
                QuestionType.NUMBER -> "Для этого шага подойдёт число. Например, 25."
                QuestionType.CHOICE -> "Для этого вопроса можно выбрать один из вариантов ниже."
                null -> "Проверьте ответы и нажмите «Отправить заявку»."
            }
            render(run, show, help)
        }
        return true
    }

    private fun render(run: FlowRun, show: (String, InlineKeyboardMarkup) -> Unit, notice: String = "") {
        val question = run.current
        val buttons = buildList {
            if (question == null) add(button("Отправить заявку", "flow:send"))
            if (question?.type == QuestionType.CHOICE) question.options.forEachIndexed { index, label ->
                add(button(label, "flow:pick:${question.id}:$index"))
            }
            if (question?.optional == true) add(button("Пропустить", "flow:skip:${question.id}"))
            add(button("Назад", "flow:back"))
            add(mainMenu())
        }
        val body = if (question == null) {
            "${run.flow.name}\nПроверьте заявку\n\n${run.summary()}\n\nМакет можно добавить после отправки заявки."
        } else {
            val step = run.answers.size + 1
            "${run.flow.name} · Шаг $step\n\n${question.prompt}"
        }
        show(listOf(notice, body).filter(String::isNotEmpty).joinToString("\n\n"), keyboard(buttons))
    }

    private fun keyboard(buttons: List<InlineKeyboardButton>) = InlineKeyboardMarkup.create(buttons.map(::listOf))
    private fun button(label: String, data: String) = InlineKeyboardButton.CallbackData(label, data)
    private fun mainMenu() = button("Главное меню", KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK)
}
