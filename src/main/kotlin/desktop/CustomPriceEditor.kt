package org.example.desktop

import java.awt.BorderLayout
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class CustomPriceEditor(items: List<CustomPriceItem>) : JPanel(BorderLayout(0, 12)) {
    private val values = items.toMutableList()
    private val model = object : AbstractTableModel() {
        private val headers = listOf("Позиция", "Единица", "Цена, ₽", "Подробности")
        override fun getRowCount() = values.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String = values[row].let {
            when (column) {
                0 -> it.name
                1 -> it.unit.label
                2 -> it.price
                else -> it.description
            }
        }
    }
    private val table = JTable(model).apply {
        rowHeight = 32
        fillsViewportHeight = true
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
    }

    init {
        isOpaque = false
        add(row(action("Добавить позицию", true) { edit(-1) }, action("Изменить") {
            if (table.selectedRow >= 0) edit(table.selectedRow)
        }, action("Удалить") {
            val index = table.selectedRow
            if (index >= 0 && JOptionPane.showConfirmDialog(this, "Удалить «${values[index].name}» из прайса?",
                    "Удаление позиции", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                values.removeAt(index)
                model.fireTableRowsDeleted(index, index)
            }
        }), BorderLayout.NORTH)
        add(scroll(table), BorderLayout.CENTER)
        add(note("Клиенты увидят эти позиции в Telegram в разделе «Рассчитать стоимость → Прайс типографии»."), BorderLayout.SOUTH)
    }

    fun value() = values.toList()

    private fun edit(index: Int) {
        if (index < 0 && values.size >= 100) {
            warn(this, "В прайс можно добавить до 100 позиций.")
            return
        }
        val original = values.getOrNull(index) ?: CustomPriceItem("", PriceUnit.PIECE, "")
        val name = field(original.name)
        val unit = JComboBox(PriceUnit.entries.toTypedArray()).apply { selectedItem = original.unit }
        val price = field(original.price)
        val description = area(original.description)
        val form = fields("Название для клиентов" to name, "Единица расчёта" to unit, "Цена за единицу, ₽" to price,
            "Описание и условия (по желанию)" to scroll(description))
        while (JOptionPane.showConfirmDialog(this, form, "Позиция прайса", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            val item = original.copy(name = name.text.trim(), unit = unit.selectedItem as PriceUnit,
                price = price.text.trim(), description = description.text.trim())
            try {
                item.validate()
                if (index < 0) values.add(item) else values[index] = item
                model.fireTableDataChanged()
                val updated = if (index < 0) values.lastIndex else index
                table.setRowSelectionInterval(updated, updated)
                return
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
    }
}
