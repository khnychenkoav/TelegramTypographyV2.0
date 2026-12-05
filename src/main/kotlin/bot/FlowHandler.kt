package org.example.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import org.example.desktop.FlowRun
import org.example.desktop.OrderFlow
import org.example.desktop.QuestionType

class FlowHandler(private val flows: List<OrderFlow>) {
    private val active = mutableMapOf<Long, FlowRun>()

    fun clear(chat: Long) {
        active.remove(chat)
    }

    fun menu(): InlineKeyboardMarkup = keyboard(
        flows.map { button(it.name, "flow:open:${it.id}") } + mainMenu()
    )

    fun callback(
        chat: Long, data: String, show: (String, InlineKeyboardMarkup) -> Unit,
        deliver: (String) -> Boolean
    ): Boolean {
        if (!data.startsWith("flow:")) return false
        if (data == "flow:menu") {
            clear(chat)
            show("Выберите услугу, чтобы оставить заявку.", menu())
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
                    show("Выберите услугу, чтобы оставить заявку.", menu())
                }
            }
            question?.optional == true && data == "flow:skip:${question.id}" -> {
                run.answers[question.id] = ""
                render(run, show)
            }
            data == "flow:send" && question == null -> {
                if (deliver("Новая заявка · ${run.flow.name}\n\n${run.summary()}")) {
                    clear(chat)
                    show("Заявка отправлена. Менеджер ответит в этом чате.", keyboard(listOf(mainMenu())))
                } else {
                    render(run, show, "Заявка пока не отправлена. Попробуйте ещё раз.")
                }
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
                QuestionType.TEXT -> "Напишите, пожалуйста, ответ до 140 символов."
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
            "${run.flow.name}\nПроверьте заявку\n\n${run.summary()}"
        } else {
            val index = run.flow.questions.indexOf(question) + 1
            "${run.flow.name} · Вопрос $index из ${run.flow.questions.size}\n\n${question.prompt}"
        }
        show(listOf(notice, body).filter(String::isNotEmpty).joinToString("\n\n"), keyboard(buttons))
    }

    private fun keyboard(buttons: List<InlineKeyboardButton>) = InlineKeyboardMarkup.create(buttons.map(::listOf))
    private fun button(label: String, data: String) = InlineKeyboardButton.CallbackData(label, data)
    private fun mainMenu() = button("Главное меню", KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK)
}
