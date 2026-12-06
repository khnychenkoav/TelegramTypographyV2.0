package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal class JournalPanel(private val journal: DiagnosticJournal, private val feedback: (String) -> Unit) :
    JPanel(BorderLayout(0, 10)) {
    private val time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault())
    private var revision = -1L
    private var entries = emptyList<JournalEntry>()
    private val filter = JComboBox(arrayOf("Все уровни", "Предупреждения и ошибки", "Только ошибки"))
    private val query = field().apply {
        columns = 15
        putClientProperty("JTextField.placeholderText", "Модель, код HTTP, запрос…")
    }
    private val count = label("", 13f, color = muted)
    private val preview = area("", 4).apply { isEditable = false; background = Color.WHITE }
    private val model = Rows()
    private val table = JTable(model).apply { styleTable("Диагностические события") }
    private val copy = action("Копировать") { selected()?.let { copy(listOf(it)) } }
    private val copyList = action("Копировать всё") { copy(model.items) }

    init {
        isOpaque = false
        filter.accessibleContext.accessibleName = "Уровень событий"
        filter.addActionListener { render() }
        query.document.addDocumentListener(onChange(::render))
        table.columnModel.getColumn(0).preferredWidth = 142
        table.columnModel.getColumn(2).preferredWidth = 155
        table.columnModel.getColumn(3).preferredWidth = 410
        table.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): java.awt.Component {
                val component = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                if (column == 1 && !isSelected) foreground = when (model.items[row].level) {
                    JournalLevel.INFO -> muted
                    JournalLevel.WARNING -> accent
                    JournalLevel.ERROR -> Color(0xa32a25)
                }
                return component
            }
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) updatePreview() }
        add(row(filter, query, copy, copyList, count), BorderLayout.NORTH)
        add(framedScroll(table), BorderLayout.CENTER)
        add(column().apply {
            add(label("Подробности события", 15f, true))
            space(5)
            add(framedScroll(preview))
        }, BorderLayout.SOUTH)
        refresh()
    }

    fun refresh() {
        if (preview.selectionStart != preview.selectionEnd) return
        val (current, snapshot) = journal.changesSince(revision) ?: return
        revision = current
        entries = snapshot
        render()
    }

    private fun selected() = model.items.getOrNull(table.selectedRow)

    private fun render() {
        val previous = selected()
        val text = query.text.trim()
        model.items = entries.asReversed().filter {
            (when (filter.selectedIndex) {
                1 -> it.level != JournalLevel.INFO
                2 -> it.level == JournalLevel.ERROR
                else -> true
            }) && (it.source.contains(text, true) || it.detail.contains(text, true))
        }
        model.fireTableDataChanged()
        val index = model.items.indexOf(previous)
        if (index >= 0) table.setRowSelectionInterval(index, index)
        else if (model.items.isNotEmpty()) table.setRowSelectionInterval(0, 0)
        count.text = "${model.rowCount} из ${entries.size}"
        copyList.isEnabled = model.items.isNotEmpty()
        updatePreview()
    }

    private fun updatePreview() {
        val entry = selected()
        preview.text = entry?.let(::format) ?: "По выбранному фильтру событий нет."
        preview.caretPosition = 0
        copy.isEnabled = entry != null
    }

    private fun format(entry: JournalEntry) =
        "${time.format(Instant.ofEpochMilli(entry.timestamp))} · ${entry.level.label} · ${entry.source}\n${entry.detail}"

    private fun copy(entries: List<JournalEntry>) {
        val body = entries.joinToString("\n\n", transform = ::format)
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(body), null) }
            .onSuccess { feedback("Записи журнала скопированы.") }
            .onFailure { feedback("Буфер обмена недоступен. Выделите текст события и попробуйте ещё раз.") }
    }

    private inner class Rows : AbstractTableModel() {
        var items = emptyList<JournalEntry>()
        private val headers = listOf("Время", "Уровень", "Источник", "Событие")
        override fun getRowCount() = items.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String = items[row].let {
            when (column) {
                0 -> time.format(Instant.ofEpochMilli(it.timestamp))
                1 -> it.level.label
                2 -> it.source
                else -> it.detail.lineSequence().first()
            }
        }
    }
}
