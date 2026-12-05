package org.example.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

internal class PriceEditor(initial: PriceCatalog) : JPanel(BorderLayout(0, 12)) {
    private var catalog = initial
    private val model = Rows(initial.rows())
    private val table = JTable(model)
    private val sorter = TableRowSorter(model)
    private val group = JComboBox(arrayOf("Все разделы", "Значки", "Цифровая печать", "Материалы", "Работы и наценки"))
    private val search = field().apply { putClientProperty("JTextField.placeholderText", "Найти позицию") }

    init {
        isOpaque = false
        table.rowHeight = 32
        table.fillsViewportHeight = true
        table.putClientProperty("terminateEditOnFocusLost", true)
        table.rowSorter = sorter
        table.columnModel.getColumn(1).preferredWidth = 340
        table.columnModel.getColumn(3).preferredWidth = 90
        table.accessibleContext.accessibleName = "Прайс-лист типографии"
        add(row(group, search, action("Сбросить цены") {
            if (JOptionPane.showConfirmDialog(this, "Подставить цены из комплекта? Для применения нажмите «Сохранить».",
                    "Сброс цен", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                table.cellEditor?.cancelCellEditing()
                catalog = PriceCatalog.defaults()
                model.rows = catalog.rows().toMutableList()
                model.fireTableDataChanged()
            }
        }), BorderLayout.NORTH)
        add(scroll(table).apply { preferredSize = Dimension(500, 395) }, BorderLayout.CENTER)
        group.addActionListener { filter() }
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = filter()
            override fun removeUpdate(e: DocumentEvent?) = filter()
            override fun changedUpdate(e: DocumentEvent?) = filter()
        })
        table.columnModel.getColumn(4).headerValue = "Значение"
    }

    private fun filter() {
        val division = group.selectedItem.toString()
        val query = search.text.trim()
        sorter.rowFilter = object : RowFilter<Rows, Int>() {
            override fun include(entry: Entry<out Rows, out Int>): Boolean {
                val row = model.rows[entry.identifier]
                return (group.selectedIndex == 0 || row.group == division) &&
                    (row.name.contains(query, true) || row.range.contains(query, true))
            }
        }
    }

    fun value(): PriceCatalog {
        require(!table.isEditing || table.cellEditor.stopCellEditing()) { "Завершите редактирование цены." }
        return catalog.edit(model.rows)
    }

    private class Rows(items: List<PriceRow>) : AbstractTableModel() {
        var rows = items.toMutableList()
        private val headers = listOf("Раздел", "Позиция", "Диапазон", "Единица", "Цена")
        override fun getRowCount() = rows.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun isCellEditable(row: Int, column: Int) = column == 4
        override fun getValueAt(row: Int, column: Int): String = rows[row].let {
            when (column) {
                0 -> it.group
                1 -> it.name
                2 -> it.range
                3 -> it.unit
                else -> it.value
            }
        }
        override fun setValueAt(value: Any?, row: Int, column: Int) {
            rows[row] = rows[row].copy(value = value.toString())
            fireTableCellUpdated(row, column)
        }
    }
}
