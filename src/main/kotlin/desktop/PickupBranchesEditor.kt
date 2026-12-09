package com.azarin.typography.desktop

import java.awt.BorderLayout
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class PickupBranchesEditor(initial: List<PickupBranchConfig>) : JPanel(BorderLayout(0, 10)) {
    private val items = initial.ifEmpty { defaultPickupBranches() }.toMutableList()
    private val model = Rows()
    private val table = JTable(model).apply { styleTable("Точки выдачи и доставка") }
    private val editButton = action("Изменить") { editSelected() }
    private val removeButton = action("Удалить") { removeSelected() }

    init {
        isOpaque = false
        table.selectionModel.addListSelectionListener { updateButtons() }
        add(row(
            action("Добавить точку", true) { editItem(-1) },
            editButton,
            removeButton,
            action("По умолчанию") { resetDefaults() }
        ), BorderLayout.NORTH)
        add(framedScroll(table), BorderLayout.CENTER)
        add(note("Эти варианты показываются клиенту при оформлении заявки и используются для ссылок на карты после оценки 5/5."), BorderLayout.SOUTH)
        updateButtons()
    }

    fun value(): List<PickupBranchConfig> = items.toList()

    private fun updateButtons() {
        val selected = table.selectedRow >= 0
        editButton.isEnabled = selected
        removeButton.isEnabled = selected && items.size > 1
    }

    private fun editSelected() {
        val row = table.selectedRow
        if (row >= 0) editItem(row)
    }

    private fun editItem(index: Int) {
        if (index < 0 && items.size >= 12) {
            warn(this, "Можно добавить до 12 точек выдачи.")
            return
        }
        val original = items.getOrNull(index) ?: PickupBranchConfig("", "", "", "")
        val idField = field(original.id).apply {
            putClientProperty("JTextField.placeholderText", "Например, office1")
        }
        val labelField = field(original.label).apply {
            putClientProperty("JTextField.placeholderText", "Текст на кнопке")
        }
        val addressField = field(original.address).apply {
            putClientProperty("JTextField.placeholderText", "Полный адрес или описание доставки")
        }
        val mapField = field(original.mapQuery).apply {
            putClientProperty("JTextField.placeholderText", "Необязательно: запрос для 2ГИС и Яндекс Карт")
        }
        val form = fields(
            "Код (латиница)" to idField,
            "Название кнопки" to labelField,
            "Адрес / описание" to addressField,
            "Запрос для карт" to mapField
        )
        while (confirm(this, form, if (index < 0) "Новая точка выдачи" else "Изменить точку выдачи")) {
            val candidate = PickupBranchConfig(
                idField.text.trim().lowercase(),
                labelField.text.trim(),
                addressField.text.trim(),
                mapField.text.trim()
            )
            try {
                candidate.validate()
                require(items.withIndex().none { (i, item) -> i != index && item.id == candidate.id }) {
                    "Точка с кодом «${candidate.id}» уже существует."
                }
                if (index < 0) items.add(candidate) else items[index] = candidate
                model.fireTableDataChanged()
                updateButtons()
                return
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
    }

    private fun removeSelected() {
        val row = table.selectedRow
        if (row < 0 || items.size <= 1) return
        if (JOptionPane.showConfirmDialog(this, "Удалить «${items[row].label}»?", "Удаление точки",
                JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            items.removeAt(row)
            model.fireTableDataChanged()
            updateButtons()
        }
    }

    private fun resetDefaults() {
        if (JOptionPane.showConfirmDialog(this, "Вернуть стандартные точки выдачи?", "Сброс",
                JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            items.clear()
            items.addAll(defaultPickupBranches())
            model.fireTableDataChanged()
            updateButtons()
        }
    }

    private inner class Rows : AbstractTableModel() {
        private val headers = listOf("Код", "Кнопка", "Адрес / описание", "Поиск на картах")
        override fun getRowCount() = items.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String = items[row].let {
            when (column) {
                0 -> it.id
                1 -> it.label
                2 -> it.address
                else -> it.mapQuery
            }
        }
    }
}
