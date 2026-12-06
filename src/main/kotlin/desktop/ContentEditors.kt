package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import javax.swing.*

internal class FaqEditor(initial: List<Faq>, private val availableFlows: () -> List<OrderFlow>) : JPanel(BorderLayout(0, 12)) {
    private val items = initial.toMutableList()
    private var shown = emptyList<Int>()
    private val list = JList<String>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        fixedCellHeight = 34
        selectionBackground = accentPale
        selectionForeground = ink
    }
    private val query = field().apply {
        columns = 22
        putClientProperty("JTextField.placeholderText", "Фраза, ответ или услуга")
    }
    private val scope = JComboBox(arrayOf("Все ответы", "Свои и изменённые", "Из комплекта"))
    private val count = label("", 13f, color = muted)
    private val details = label("Выберите автоответ", 13f, true, muted)
    private val preview = area("", 8).apply { isEditable = false; background = java.awt.Color.WHITE }
    private val editButton = action("Изменить") { edit(selected()) }
    private val removeButton = action("Удалить") {
        val index = selected()
        if (index >= 0 && JOptionPane.showConfirmDialog(this, "Удалить выбранный автоответ?",
                "Удаление автоответа", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            items.removeAt(index)
            refresh(index.coerceAtMost(items.lastIndex))
        }
    }

    init {
        isOpaque = false
        list.accessibleContext.accessibleName = "Автоответы"
        list.addListSelectionListener { if (!it.valueIsAdjusting) updatePreview() }
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(event: java.awt.event.MouseEvent) {
                if (event.clickCount == 2) edit(selected())
            }
        })
        add(column().apply {
            add(row(action("Добавить автоответ", true) { edit(-1, true) }, editButton, removeButton,
                action("Выше") { move(-1) }, action("Ниже") { move(1) }))
            space(8)
            add(row(query, scope, count))
        }, BorderLayout.NORTH)
        add(split(card(label("Фразы клиента", 16f, true), scroll(list).apply {
            preferredSize = Dimension(350, 260)
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        }),
            card(label("Ответ в Telegram", 16f, true), details, Box.createVerticalStrut(8), scroll(preview))), BorderLayout.CENTER)
        query.document.addDocumentListener(onChange { refresh(selected()) })
        scope.addActionListener { refresh(selected()) }
        refresh(0)
    }

    private fun selected() = shown.getOrNull(list.selectedIndex) ?: -1

    private fun updatePreview() {
        val faq = items.getOrNull(selected())
        val linked = faq?.flowId?.let { id -> availableFlows().firstOrNull { it.id == id }?.name }
        details.text = if (faq == null) "Выберите автоответ" else
            (if (faq.exact) "Точное совпадение" else "По фразе") + (linked?.let { " · заявка: $it" } ?: "")
        details.toolTipText = details.text
        preview.text = faq?.answer.orEmpty()
        preview.caretPosition = 0
        editButton.isEnabled = faq != null
        removeButton.isEnabled = faq != null
    }

    private fun refresh(index: Int) {
        val text = query.text.trim()
        val flows = availableFlows().associateBy(OrderFlow::id)
        shown = items.indices.filter { position ->
            val item = items[position]
            val allowed = when (scope.selectedIndex) {
                1 -> !AzarinDefaults.isPreset(item)
                2 -> AzarinDefaults.isPreset(item)
                else -> true
            }
            allowed && (item.answer.contains(text, true) || item.triggers.any { it.contains(text, true) } ||
                flows[item.flowId]?.name?.contains(text, true) == true)
        }
        list.setListData(shown.map { items[it].triggers.take(3).joinToString(" · ") }.toTypedArray())
        val row = shown.indexOf(index)
        if (shown.isNotEmpty()) list.selectedIndex = row.coerceAtLeast(0)
        count.text = "${shown.size} из ${items.size}"
        updatePreview()
    }

    private fun move(delta: Int) {
        val source = list.selectedIndex
        val index = shown.getOrNull(source) ?: return
        val destination = shown.getOrNull(source + delta) ?: return
        java.util.Collections.swap(items, index, destination)
        refresh(destination)
    }

    private data class FaqLink(val id: String?, val name: String) {
        override fun toString() = name
    }

    private fun edit(index: Int, add: Boolean = false) {
        if (index < 0 && !add) return
        val entry = items.getOrNull(index)
        val triggers = area(entry?.triggers?.joinToString("\n").orEmpty(), 4)
        val answer = area(entry?.answer.orEmpty(), 6)
        val exact = JCheckBox("Совпадение со всем сообщением", entry?.exact ?: false)
        val choices = listOf(FaqLink(null, "Без кнопки заявки")) + availableFlows().map { FaqLink(it.id, it.name) }
        val link = JComboBox(choices.toTypedArray()).apply { selectedItem = choices.firstOrNull { it.id == entry?.flowId } ?: choices.first() }
        val help = note("Одна фраза на строку. Кнопка заявки ведёт клиента к вопросам по выбранной услуге.")
        val form = pageBody(help, fields("Фразы клиента" to scroll(triggers), "Ответ" to scroll(answer),
            "Условие совпадения" to exact, "Кнопка «Оформить заявку»" to link))
        while (confirm(this, form, if (entry == null) "Новый автоответ" else "Изменить автоответ")) {
            val phrases = triggers.text.lineSequence().map(String::trim).filter(String::isNotBlank)
                .distinctBy(String::lowercase).toList()
            if (phrases.isEmpty() || answer.text.trim().length !in 1..3500) {
                warn(this, "Добавьте фразу и ответ до 3500 символов.")
                continue
            }
            val replacement = Faq(phrases, answer.text.trim(), exact.isSelected, (link.selectedItem as FaqLink).id)
            val target = if (entry == null) items.size else index
            if (entry == null) items.add(replacement) else items[index] = replacement
            refresh(target)
            if (target !in shown) {
                query.text = ""
                scope.selectedIndex = 0
                refresh(target)
            }
            return
        }
    }

    fun value() = items.toList()
}

internal class FlowEditor(initial: List<OrderFlow>) : JPanel(BorderLayout(0, 12)) {
    private val items = initial.toMutableList()
    private val list = JList<String>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val preview = area("", 10).apply { isEditable = false }

    init {
        isOpaque = false
        list.accessibleContext.accessibleName = "Сценарии заявок"
        list.addListSelectionListener {
            preview.text = items.getOrNull(list.selectedIndex)?.questions?.joinToString("\n\n") { question ->
                val type = if (question.type == QuestionType.CHOICE) question.options.joinToString(" / ") else question.type.label
                "${question.prompt}\n$type${if (question.optional) " · можно пропустить" else ""}" +
                    if (question.whenQuestion.isBlank()) "" else "\nЕсли выбрано «${question.whenAnswer}»"
            }.orEmpty()
            preview.caretPosition = 0
        }
        add(row(action("Добавить сценарий", true) { edit(-1) }, action("Из шаблонов") { addTemplate() }, action("Изменить") {
            if (list.selectedIndex >= 0) edit(list.selectedIndex)
        }, action("Пройти сценарий") {
            items.getOrNull(list.selectedIndex)?.let(::tryFlow)
        }, action("Удалить") {
            val index = list.selectedIndex
            if (index >= 0 && JOptionPane.showConfirmDialog(this, "Удалить сценарий «${items[index].name}»?",
                    "Удаление сценария", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                items.removeAt(index)
                refresh(index.coerceAtMost(items.lastIndex))
            }
        }), BorderLayout.NORTH)
        add(split(card(label("Услуги", 16f, true), scroll(list).apply { preferredSize = Dimension(330, 275) }),
            card(label("Вопросы для клиента", 16f, true), scroll(preview))), BorderLayout.CENTER)
        refresh(0)
    }

    private fun refresh(index: Int) {
        list.setListData(items.map(OrderFlow::name).toTypedArray())
        if (index in items.indices) list.selectedIndex = index else preview.text = ""
    }

    private fun addTemplate() {
        val used = items.map(OrderFlow::id).toSet()
        val names = items.map { it.name.lowercase() }.toSet()
        val available = AzarinDefaults.flows().filter { it.id !in used && it.name.lowercase() !in names }
        if (available.isEmpty()) {
            warn(this, "Все готовые сценарии уже добавлены.")
            return
        }
        val picker = JComboBox(available.map { "${it.menuCategory.title} · ${it.name}" }.toTypedArray())
        if (confirm(this, fields("Шаблон" to picker), "Добавить сценарий из шаблона")) {
            items.add(available[picker.selectedIndex])
            refresh(items.lastIndex)
        }
    }

    private fun edit(index: Int) {
        val original = items.getOrNull(index) ?: OrderFlow("", emptyList())
        val name = field(original.name)
        val category = JComboBox(FlowCategory.entries.toTypedArray()).apply { selectedItem = original.menuCategory }
        val questions = original.questions.toMutableList()
        var price = original.price
        val priceStatus = label(if (price == null) "Стоимость уточнит менеджер" else "Предварительный расчёт включён", 13f, color = muted)
        val blocks = JList<String>()
        blocks.selectionMode = ListSelectionModel.SINGLE_SELECTION
        fun refreshQuestions(selected: Int) {
            blocks.setListData(questions.mapIndexed { pos, question -> "${pos + 1}. ${question.prompt}" }.toTypedArray())
            if (selected in questions.indices) blocks.selectedIndex = selected
        }
        fun move(delta: Int) {
            val selected = blocks.selectedIndex
            val destination = selected + delta
            if (selected in questions.indices && destination in questions.indices) {
                questions.add(destination, questions.removeAt(selected))
                refreshQuestions(destination)
            }
        }

        val header = fields("Название услуги в Telegram" to name, "Раздел в Telegram" to category)
        val form = pageBody(header, row(action("Добавить вопрос") {
            askQuestion(null, questions)?.let { questions.add(it); refreshQuestions(questions.lastIndex) }
        }, action("Изменить") {
            val selected = blocks.selectedIndex
            if (selected in questions.indices) {
                askQuestion(questions[selected], questions.take(selected))?.let {
                    questions[selected] = it
                    refreshQuestions(selected)
                }
            }
        }, action("Выше") { move(-1) }, action("Ниже") { move(1) }, action("Удалить") {
            val selected = blocks.selectedIndex
            if (selected >= 0) { questions.removeAt(selected); refreshQuestions(selected.coerceAtMost(questions.lastIndex)) }
        }), scroll(blocks).apply { preferredSize = Dimension(540, 200) }, row(
            action("Настроить цену") {
                price = editPrice(price, questions)
                priceStatus.text = if (price == null) "Стоимость уточнит менеджер" else "Предварительный расчёт включён"
            }, priceStatus
        ))
        refreshQuestions(0)
        while (confirm(this, form, "Сценарий заявки")) {
            val changed = original.copy(name = name.text.trim(), questions = questions.toList(), price = price,
                category = category.selectedItem as FlowCategory)
            try {
                changed.validate()
                if (index < 0) { items.add(changed); refresh(items.lastIndex) }
                else { items[index] = changed; refresh(index) }
                return
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
    }

    private data class Quantity(val id: String, val prompt: String) {
        override fun toString() = prompt
    }

    private fun editPrice(old: FlowPrice?, questions: List<FlowQuestion>): FlowPrice? {
        val base = field(old?.base.orEmpty())
        val unit = field(old?.perUnit.orEmpty())
        val enabled = JCheckBox("Показать клиенту предварительную стоимость", old != null)
        val options = listOf(Quantity("", "Не используется")) + questions.filter {
            it.type == QuestionType.NUMBER && !it.optional && it.whenQuestion.isBlank()
        }.map { Quantity(it.id, it.prompt) }
        val quantity = JComboBox(options.toTypedArray()).apply {
            selectedItem = options.firstOrNull { it.id == old?.quantityQuestion } ?: options.first()
        }
        val form = pageBody(enabled, fields("Фиксированная часть, ₽" to base, "Цена за единицу, ₽" to unit,
            "Вопрос о количестве" to quantity), note("Сумма = фиксированная часть + цена за единицу × количество. Пустое поле считается нулём."))
        while (confirm(this, form, "Предварительная стоимость")) {
            if (!enabled.isSelected) return null
            val price = FlowPrice(base.text.trim(), unit.text.trim(), (quantity.selectedItem as Quantity).id)
            try {
                price.validate(questions)
                return price
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
        return old
    }

    private data class Condition(val question: String, val answer: String, val name: String) {
        override fun toString() = name
    }

    private fun askQuestion(old: FlowQuestion?, previous: List<FlowQuestion>): FlowQuestion? {
        val original = old ?: FlowQuestion("")
        val prompt = field(original.prompt)
        val type = JComboBox(QuestionType.entries.toTypedArray()).apply { selectedItem = original.type }
        val choices = area(original.options.joinToString("\n"), 4)
        val choiceScroll = scroll(choices)
        val conditions = listOf(Condition("", "", "Всегда показывать")) + previous.flatMap { question ->
            question.options.map { Condition(question.id, it, "${question.prompt.take(45)} → $it") }
        }
        val condition = JComboBox(conditions.toTypedArray()).apply {
            selectedItem = conditions.firstOrNull { it.question == original.whenQuestion && it.answer == original.whenAnswer }
                ?: conditions.first()
        }
        val optional = JCheckBox("Разрешить пропустить", original.optional)
        val form = fields("Что спросить" to prompt, "Формат ответа" to type,
            "Варианты для кнопок, по одному на строку" to choiceScroll, "Когда показать вопрос" to condition, "Ответ" to optional)
        while (confirm(this, form, "Вопрос для клиента")) {
            val kind = type.selectedItem as QuestionType
            val options = if (kind == QuestionType.CHOICE) choices.text.lineSequence()
                .map(String::trim).filter(String::isNotBlank).toList() else emptyList()
            if (prompt.text.trim().length !in 1..140 || (kind == QuestionType.CHOICE &&
                    (options.size !in 1..8 || options.distinct() != options || options.any { it.length > 48 }))) {
                warn(this, "Введите вопрос до 140 символов. Для кнопок нужны 1–8 разных вариантов по 48 символов.")
                continue
            }
            val rule = condition.selectedItem as Condition
            return original.copy(prompt = prompt.text.trim(), type = kind, options = options, optional = optional.isSelected,
                whenQuestion = rule.question, whenAnswer = rule.answer)
        }
        return null
    }

    private fun tryFlow(flow: OrderFlow) {
        val run = FlowRun(flow)
        while (true) {
            val question = run.current ?: break
            val input = field()
            val choices = JComboBox(question.options.toTypedArray())
            val component = if (question.type == QuestionType.CHOICE) choices else input
            val actions = if (question.optional) arrayOf("Дальше", "Пропустить", "Выйти") else arrayOf("Дальше", "Выйти")
            when (JOptionPane.showOptionDialog(this, fields(question.prompt to component), flow.name,
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, actions, actions.first())) {
                0 -> {
                    val answer = if (component === choices) choices.selectedItem?.toString().orEmpty() else input.text.trim()
                    if (question.accepts(answer)) run.answers[question.id] = answer else warn(this, "Проверьте формат ответа.")
                }
                1 -> if (question.optional) run.answers[question.id] = "" else return
                else -> return
            }
        }
        JOptionPane.showMessageDialog(this, scroll(area(run.summary(), 10).apply { isEditable = false }),
            "Предпросмотр заявки", JOptionPane.PLAIN_MESSAGE)
    }

    fun value() = items.toList()
}

internal fun confirm(parent: Component, content: JComponent, title: String): Boolean =
    JOptionPane.showConfirmDialog(parent, content, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION

internal fun warn(parent: Component, text: String) {
    JOptionPane.showMessageDialog(parent, text, "Панель типографии", JOptionPane.WARNING_MESSAGE)
}
