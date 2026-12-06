package com.azarin.typography.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.serialization.Serializable
import com.azarin.typography.desktop.DialogState
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.FlowRun
import com.azarin.typography.desktop.FlowCategory
import com.azarin.typography.desktop.OrderFlow
import com.azarin.typography.desktop.QuestionType

internal class FlowHandler(private val flows: List<OrderFlow>, db: LocalDatabase? = null, scope: String = "") {
    @Serializable private data class Snapshot(val flow: String, val answers: Map<String, String>)
    private val active = DialogState(db, scope, "scenario", Snapshot.serializer())

    private fun load(chat: Long): FlowRun? {
        val saved = active[chat] ?: return null
        val flow = flows.firstOrNull { it.id == saved.flow } ?: return null
        return FlowRun(flow).apply {
            flow.questions.forEach { question ->
                val answer = saved.answers[question.id] ?: return@forEach
                if (question.optional && answer.isEmpty() || question.accepts(answer)) answers[question.id] = answer
            }
        }
    }

    private fun save(chat: Long, run: FlowRun) {
        active[chat] = Snapshot(run.flow.id, run.answers.toMap())
    }

    fun clear(chat: Long) {
        active.forget(chat)
    }

    private val sections = flows.groupBy(OrderFlow::menuCategory)
    private val pageSize = 4

    private fun showCatalog(show: (String, InlineKeyboardMarkup) -> Unit) {
        val single = sections.keys.singleOrNull()
        if (single != null) {
            showSection(single, 0, show)
            return
        }
        val buttons = FlowCategory.entries.filter { it in sections }.map { groupButton(it, 0, it.title) }
        show("Выберите раздел услуг.", InlineKeyboardMarkup.create(buttons.chunked(2) + listOf(listOf(mainMenu()))))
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
        beginOrder: (PendingOrder) -> Unit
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
                save(chat, run)
                render(run, show)
            }
            return true
        }
        val run = load(chat) ?: return true
        val question = run.current
        when {
            data == "flow:back" -> {
                if (run.back()) {
                    save(chat, run)
                    render(run, show)
                }
                else {
                    clear(chat)
                    val section = run.flow.menuCategory
                    val index = sections.getValue(section).indexOf(run.flow)
                    showSection(section, index / pageSize, show)
                }
            }
            question?.optional == true && data == "flow:skip:${question.id}" -> {
                run.answers[question.id] = ""
                save(chat, run)
                render(run, show)
            }
            data == "flow:send" && question == null -> {
                beginOrder(PendingOrder("Новая заявка · ${run.flow.name}\n\n${run.summary()}",
                    estimateRub = run.flow.price?.calculate(run.answers)))
            }
            question?.type == QuestionType.CHOICE && data.startsWith("flow:pick:${question.id}:") -> {
                val choice = data.substringAfterLast(':').toIntOrNull()?.let(question.options::getOrNull)
                if (choice != null) {
                    run.answers[question.id] = choice
                    save(chat, run)
                    render(run, show)
                }
            }
        }
        return true
    }

    fun text(chat: Long, text: String, show: (String, InlineKeyboardMarkup) -> Unit): Boolean {
        val run = load(chat) ?: return false
        val question = run.current
        val answer = text.trim()
        if (question != null && question.type != QuestionType.CHOICE && question.accepts(answer)) {
            run.answers[question.id] = answer
            save(chat, run)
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
    private fun mainMenu() = button("‹ Услуги и цены", "menu:shop")
}
