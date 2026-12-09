package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class AiAuditPanel(private val audit: AiAudit, private val archive: ChatArchive, private val scope: () -> String?) :
    JPanel(BorderLayout(0, 10)) {
    private data class Target(val client: ChatClient?) {
        override fun toString() = client?.toString() ?: "Все клиенты"
    }

    private val clients = JComboBox(arrayOf(Target(null)))
    private val search = field().apply {
        columns = 22
        putClientProperty("JTextField.placeholderText", "Поиск по тексту, заказу или действию")
    }
    private val preview = area("", 12).apply { isEditable = false }
    private val count = label("Запросы ИИ", 13f, color = muted)
    private val rows = Rows()
    private val table = JTable(rows).apply { styleTable("Запросы к моделям") }
    private val time = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.systemDefault())
    private var profiles = emptyList<ChatClient>()
    private var loaded = emptyList<List<AiAuditEvent>>()
    private var busy = false
    private var refreshAgain = false
    private var replacing = false

    init {
        isOpaque = false
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showRequest() }
        search.document.addDocumentListener(onChange(::render))
        clients.addActionListener { if (!replacing) refresh() }
        add(row(clients, search, action("Обновить") { refresh() }, action("Копировать") {
            val text = preview.text
            if (text.isNotBlank()) {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
                count.text = "Трассировка скопирована"
            }
        }, count), BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, framedScroll(table), framedScroll(preview)).apply {
            dividerLocation = 235
            resizeWeight = 0.4
            minimumSize = Dimension(440, 290)
            border = BorderFactory.createEmptyBorder()
        }, BorderLayout.CENTER)
    }

    fun refresh() {
        if (busy) {
            refreshAgain = true
            return
        }
        val selected = (clients.selectedItem as? Target)?.client?.chatId
        val active = scope() ?: return
        busy = true
        object : SwingWorker<Pair<List<ChatClient>, List<List<AiAuditEvent>>>, Unit>() {
            override fun doInBackground() = archive.clients() to audit.recent(active, selected)
            override fun done() {
                busy = false
                val next = runCatching { get() }.getOrNull()
                if (next != null) {
                    if (next.first != profiles) {
                        profiles = next.first
                        replacing = true
                        clients.model = DefaultComboBoxModel((listOf(Target(null)) + profiles.map(::Target)).toTypedArray())
                        clients.selectedItem = profiles.firstOrNull { it.chatId == selected }?.let(::Target) ?: Target(null)
                        replacing = false
                    }
                    if (loaded != next.second) {
                        loaded = next.second
                        render()
                    } else if (loaded.isEmpty()) showRequest()
                } else count.text = "Журнал временно недоступен."
                if (refreshAgain) {
                    refreshAgain = false
                    refresh()
                }
            }
        }.execute()
    }

    private fun selected() = rows.data.getOrNull(table.selectedRow)

    private fun render() {
        val request = selected()?.firstOrNull()?.request
        val query = search.text.trim()
        rows.data = loaded.filter { events ->
            events.any { it.details.contains(query, true) || it.stage.contains(query, true) || it.request.contains(query, true) }
        }
        rows.fireTableDataChanged()
        count.text = "Запросов: ${rows.rowCount}"
        val index = rows.data.indexOfFirst { it.first().request == request }
        if (rows.rowCount > 0) table.setRowSelectionInterval(index.coerceAtLeast(0), index.coerceAtLeast(0))
        showRequest()
    }

    private fun showRequest() {
        preview.text = selected()?.joinToString("\n\n") { "${time.format(Instant.ofEpochMilli(it.at))}  ·  ${it.stage}\n${it.details}" }
            ?: "Здесь появятся запросы и действия ИИ. Можно выбрать клиента и искать по запросу, ответу или номеру заказа."
        preview.caretPosition = 0
    }

    private inner class Rows : AbstractTableModel() {
        var data = emptyList<List<AiAuditEvent>>()
        private val headings = listOf("Время", "Клиент", "Запрос", "Последнее действие")
        override fun getRowCount() = data.size
        override fun getColumnCount() = headings.size
        override fun getColumnName(column: Int) = headings[column]
        override fun getValueAt(row: Int, column: Int): String {
            val events = data[row]
            val event = events.first()
            return when (column) {
                0 -> time.format(Instant.ofEpochMilli(event.at))
                1 -> profiles.firstOrNull { it.chatId == event.chat }?.toString() ?: event.chat.toString()
                2 -> event.details.lineSequence().first().take(170)
                else -> events.last().stage
            }
        }
    }
}
