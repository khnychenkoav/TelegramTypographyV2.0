package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.WorkOrder
import com.azarin.typography.bot.productName
import java.awt.BorderLayout
import java.awt.Dimension
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class OrdersPanel(
    private val loadOrders: () -> List<WorkOrder>,
    private val openFiles: (JComponent, List<TelegramAttachment>) -> Unit,
    private val openChat: (Long) -> Unit
) : JPanel(BorderLayout(0, 12)) {
    private val search = field().apply {
        columns = 22
        putClientProperty("JTextField.placeholderText", "Номер, услуга, менеджер или контакт")
    }
    private val group = JComboBox(arrayOf("Все заказы", "Открытые", "Закрытые"))
    private val count = label("", 13f, color = muted)
    private val detail = area("", 7).apply { isEditable = false; background = java.awt.Color.WHITE }
    private val model = Rows()
    private val table = JTable(model).apply { styleTable("Заказы Telegram") }
    private var data = emptyList<WorkOrder>()
    private var loading = false
    private var initialized = false
    private val date = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())
    private val open = action("Открыть чат клиента", true) { selected()?.let { openChat(it.client) } }
    private val files = action("Вложения") { selected()?.let { openFiles(this, it.attachments()) } }
    private val state = label("Выберите заказ", 17f, true)

    init {
        isOpaque = false
        add(row(group, search, count), BorderLayout.NORTH)
        val sidebar = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
            add(state, BorderLayout.NORTH)
            add(framedScroll(detail), BorderLayout.CENTER)
            add(row(open, files), BorderLayout.SOUTH)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, framedScroll(table), sidebar).apply {
            resizeWeight = 0.63
            dividerLocation = 570
            minimumSize = Dimension(580, 280)
            border = BorderFactory.createEmptyBorder()
        }, BorderLayout.CENTER)
        table.columnModel.getColumn(1).preferredWidth = 170
        table.setDefaultRenderer(Any::class.java, object : javax.swing.table.DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): java.awt.Component {
                val component = super.getTableCellRendererComponent(table, value, selected, focus, row, column)
                if (column == 2 && !selected) {
                    foreground = when (model.items[row].status) {
                        OrderStatus.COMPLETED -> java.awt.Color(0x356747)
                        OrderStatus.CANCELLED -> muted
                        else -> accent
                    }
                }
                return component
            }
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        group.addActionListener { render() }
        search.document.addDocumentListener(onChange(::render))
        render()
    }

    fun refresh() {
        if (loading) return
        loading = true
        object : SwingWorker<List<WorkOrder>, Unit>() {
            override fun doInBackground() = loadOrders()
            override fun done() {
                loading = false
                val result = runCatching { get() }.getOrElse {
                    count.text = "Не удалось открыть карточки. См. журнал."
                    return
                }
                if (!initialized || result != data) {
                    initialized = true
                    data = result
                    render()
                }
            }
        }.execute()
    }

    private fun selected() = model.items.getOrNull(table.selectedRow)

    private fun render() {
        val selected = selected()?.number
        val term = search.text.trim()
        val openCount = data.count { !it.status.closed }
        count.text = "Открыто $openCount · закрыто ${data.size - openCount}"
        model.items = data.filter { order ->
            val stage = group.selectedIndex == 0 || (group.selectedIndex == 2) == order.status.closed
            stage && listOfNotNull(order.code, order.productName(), order.brief, order.contact, order.owner?.name)
                .any { it.contains(term, ignoreCase = true) }
        }
        model.fireTableDataChanged()
        val restored = model.items.indexOfFirst { it.number == selected }
        if (restored >= 0) table.setRowSelectionInterval(restored, restored)
        showSelected()
    }

    private fun showSelected() {
        val order = selected()
        state.text = order?.let { "${it.code} · ${it.status.label}" } ?: "Выберите заказ"
        detail.text = order?.let {
            "Обновлён ${date.format(Instant.ofEpochMilli(it.updatedAt))}\n\n${it.managerSummary()}"
        } ?: if (model.items.isEmpty()) "По выбранному фильтру заказов нет." else "Откройте строку, чтобы увидеть условия и контакт."
        detail.caretPosition = 0
        open.isEnabled = order != null
        files.isEnabled = !order?.attachments().isNullOrEmpty()
        files.text = order?.attachments()?.size?.takeIf { it > 0 }?.let { "Вложения ($it)" } ?: "Вложения"
    }

    private class Rows : AbstractTableModel() {
        var items = emptyList<WorkOrder>()
        private val headers = listOf("№ заказа", "Изделие", "Статус", "Менеджер")
        override fun getRowCount() = items.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String = items[row].let {
            when (column) {
                0 -> it.code
                1 -> it.productName()
                2 -> it.status.label
                else -> it.owner?.name ?: "Свободен"
            }
        }
    }
}
