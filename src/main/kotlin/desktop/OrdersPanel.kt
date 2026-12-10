package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.PanelStatusUpdate
import com.azarin.typography.bot.WorkOrder
import com.azarin.typography.bot.panelOrderStatuses
import com.azarin.typography.bot.productName
import java.awt.BorderLayout
import java.awt.Dimension
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class OrdersPanel(
    private val loadOrders: () -> Pair<String, List<WorkOrder>>?,
    private val openFiles: (JComponent, List<TelegramAttachment>) -> Unit,
    private val canChangeStatus: () -> Boolean,
    private val changeStatus: (PanelStatusUpdate) -> String,
    private val feedback: (String) -> Unit,
    private val openChat: (Long) -> Unit,
    private val slaMinutes: () -> Int = { 30 }
) : JPanel(BorderLayout(0, 12)) {
    private val viewMode = JComboBox(arrayOf("Таблица", "Канбан-доска"))
    private val viewCards = java.awt.CardLayout()
    private val viewHolder = JPanel(viewCards).apply { isOpaque = false }
    private var kanbanSelected: WorkOrder? = null
    private val kanban = KanbanBoardPanel(
        onSelect = { order ->
            kanbanSelected = order
            val idx = model.items.indexOfFirst { it.number == order.number }
            if (idx >= 0) table.setRowSelectionInterval(idx, idx)
            showSelected()
        },
        onOpenChat = openChat,
        onMove = { order, target -> applyStatusTransition(order, target) },
        slaMinutes = slaMinutes
    )
    private val search = field().apply {
        columns = 22
        putClientProperty("JTextField.placeholderText", "Номер, услуга, менеджер или контакт")
        putClientProperty("JTextField.showClearButton", true)
    }
    private val group = JComboBox(arrayOf("Все заказы", "Открытые", "Закрытые"))
    private val count = label("", 13f, color = muted)
    private val detail = area("", 7).apply { isEditable = false }
    private val model = Rows()
    private val table = JTable(model).apply { styleTable("Заказы Telegram") }
    private var data = emptyList<WorkOrder>()
    private var loading = false
    private var initialized = false
    private var orderScope: String? = null
    private var savingStatus = false
    private val date = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())
    private val open = action("Открыть чат клиента", true) { selected()?.let { openChat(it.client) } }
    private val files = action("Вложения") { selected()?.let { openFiles(this, it.attachments()) } }
    private val editStatus = action("Изменить статус") { chooseStatus() }
    private val exportCsv = action("Экспорт CSV") { exportToCsv() }
    private val state = label("Выберите заказ", 17f, true)

    init {
        isOpaque = false
        add(row(viewMode, group, search, exportCsv, count), BorderLayout.NORTH)
        val sidebar = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
            add(state, BorderLayout.NORTH)
            add(framedScroll(detail), BorderLayout.CENTER)
            add(column().apply {
                add(row(editStatus))
                space(6)
                add(row(open, files))
            }, BorderLayout.SOUTH)
        }
        viewHolder.add(framedScroll(table), "table")
        viewHolder.add(kanban, "kanban")
        viewMode.addActionListener {
            viewCards.show(viewHolder, if (viewMode.selectedIndex == 1) "kanban" else "table")
            render()
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, viewHolder, sidebar).apply {
            resizeWeight = 0.72
            dividerLocation = 650
            minimumSize = Dimension(580, 280)
            border = BorderFactory.createEmptyBorder()
        }, BorderLayout.CENTER)
        table.columnModel.getColumn(1).preferredWidth = 170
        table.setDefaultRenderer(Any::class.java, object : javax.swing.table.DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): java.awt.Component {
                val component = super.getTableCellRendererComponent(table, value, selected, focus, row, column) as JLabel
                component.border = BorderFactory.createEmptyBorder(0, 10, 0, 10)
                if (column == 2) {
                    val st = model.items[row].status
                    component.text = "● ${st.label}"
                    component.font = component.font.deriveFont(java.awt.Font.BOLD)
                    if (!selected) {
                        component.foreground = when (st) {
                            OrderStatus.NEW -> java.awt.Color(0x2563eb)
                            OrderStatus.IN_WORK, OrderStatus.WAITING_CLIENT -> java.awt.Color(0xd97706)
                            OrderStatus.CONFIRMED, OrderStatus.PRODUCTION -> java.awt.Color(0x7c3aed)
                            OrderStatus.READY -> java.awt.Color(0x16a34a)
                            OrderStatus.COMPLETED -> java.awt.Color(0x059669)
                            OrderStatus.CANCELLED -> java.awt.Color(0xdc2626)
                            else -> muted
                        }
                    }
                } else {
                    component.font = component.font.deriveFont(if (column == 0) java.awt.Font.BOLD else java.awt.Font.PLAIN)
                    if (!selected) component.foreground = ink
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
        refreshStatusButton()
        if (loading || savingStatus) return
        loading = true
        object : SwingWorker<Pair<String, List<WorkOrder>>?, Unit>() {
            override fun doInBackground() = loadOrders()
            override fun done() {
                loading = false
                val result = runCatching { get() }.getOrElse {
                    count.text = "Не удалось открыть карточки. См. журнал."
                    return
                }
                val scope = result?.first
                val current = result?.second.orEmpty()
                if (!initialized || current != data || scope != orderScope) {
                    initialized = true
                    orderScope = scope
                    data = current
                    render()
                }
            }
        }.execute()
    }

    private fun selected() = if (viewMode.selectedIndex == 1) {
        kanbanSelected?.let { sel -> model.items.firstOrNull { it.number == sel.number } } ?: model.items.getOrNull(table.selectedRow)
    } else model.items.getOrNull(table.selectedRow)

    private fun render() {
        val selected = selected()?.number
        val term = search.text.trim()
        val openCount = data.count { !it.status.closed }
        val sla = slaMinutes()
        val overdueCount = if (sla > 0) {
            val cutoff = System.currentTimeMillis() - sla * 60_000L
            data.count { it.status == OrderStatus.NEW && it.updatedAt <= cutoff }
        } else 0
        count.text = buildString {
            append("Открыто $openCount · закрыто ${data.size - openCount}")
            if (overdueCount > 0) append(" · ⏰ просрочено $overdueCount")
        }
        model.items = data.filter { order ->
            val stage = group.selectedIndex == 0 || (group.selectedIndex == 2) == order.status.closed
            stage && listOfNotNull(order.code, order.productName(), order.brief, order.contact, order.owner?.name)
                .any { it.contains(term, ignoreCase = true) }
        }
        model.fireTableDataChanged()
        val restored = model.items.indexOfFirst { it.number == selected }
        if (restored >= 0) table.setRowSelectionInterval(restored, restored)
        kanban.render(model.items, selected)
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
        refreshStatusButton()
    }

    private fun refreshStatusButton() {
        val order = selected()
        editStatus.isEnabled = !savingStatus && orderScope != null && canChangeStatus() &&
            order?.let { panelOrderStatuses(it).isNotEmpty() } == true
        editStatus.toolTipText = when {
            !canChangeStatus() -> "Запустите бота, чтобы менять статусы и уведомлять клиентов."
            order?.awaitingEstimate == true -> "Для взятия в работу сначала сообщите клиенту ориентировочную стоимость."
            order?.status?.closed == true -> "Карточка закрыта."
            else -> null
        }
    }

    private data class StatusChoice(val status: OrderStatus) {
        override fun toString() = status.label
    }

    private fun chooseStatus() {
        val order = selected() ?: return
        val scope = orderScope ?: return
        if (!canChangeStatus() || savingStatus) return
        val choices = panelOrderStatuses(order).map(::StatusChoice).toTypedArray()
        if (choices.isEmpty()) return
        val hint = if (order.awaitingEstimate) "\nДля взятия в работу сначала сообщите клиенту оценку." else ""
        val choice = JOptionPane.showInputDialog(this,
            "${order.code} · ${order.productName()}\nТекущий статус — ${order.status.label}.$hint",
            "Изменить статус заказа", JOptionPane.PLAIN_MESSAGE, null, choices, choices.first()) as? StatusChoice ?: return
        val status = choice.status
        applyStatusTransition(order, status)
    }

    private fun applyStatusTransition(order: WorkOrder, status: OrderStatus) {
        val scope = orderScope ?: return
        if (!canChangeStatus() || savingStatus) {
            warn(this, "Запустите бота, чтобы менять статусы и уведомлять клиентов.")
            return
        }
        val allowed = panelOrderStatuses(order)
        if (status !in allowed) {
            warn(this, if (order.awaitingEstimate) "Для взятия в работу сначала сообщите клиенту ориентировочную стоимость."
                else "Переход ${order.status.label} → ${status.label} недоступен для этой карточки.")
            return
        }
        if (status.closed && JOptionPane.showConfirmDialog(this,
                "Закрыть ${order.code} со статусом «${status.label}»? Клиент получит уведомление.",
                "Подтвердите закрытие заказа", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        val update = PanelStatusUpdate(scope, order.number, order.updatedAt, order.status, status)
        savingStatus = true
        feedback("Сохраняю статус ${order.code}…")
        refreshStatusButton()
        object : SwingWorker<String, Unit>() {
            override fun doInBackground() = changeStatus(update)
            override fun done() {
                savingStatus = false
                runCatching { get() }.onSuccess(feedback).onFailure {
                    val message = it.cause?.message ?: "Не удалось изменить статус заказа."
                    feedback(message)
                    warn(this@OrdersPanel, message)
                }
                refresh()
            }
        }.execute()
    }

    private fun exportToCsv() {
        if (model.items.isEmpty()) {
            warn(this, "Нет заказов для экспорта по текущему фильтру.")
            return
        }
        val chooser = JFileChooser().apply {
            selectedFile = java.io.File("orders.csv")
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("CSV таблица", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile.let { if (it.name.endsWith(".csv", true)) it else java.io.File(it.parentFile, "${it.name}.csv") }
        fun csvCell(value: String) = "\"" + value.replace("\"", "\"\"") + "\""
        val lines = buildString {
            append('\uFEFF')
            appendLine("Номер;Изделие;Статус;Оценка;Менеджер;Контакт;Точка выдачи;Обновлён")
            model.items.forEach { order ->
                appendLine(listOf(
                    order.code,
                    order.productName(),
                    order.status.label,
                    order.communicatedEstimate.orEmpty(),
                    order.owner?.name.orEmpty(),
                    order.contact.orEmpty(),
                    order.pickupAddress.orEmpty(),
                    date.format(Instant.ofEpochMilli(order.updatedAt))
                ).joinToString(";", transform = ::csvCell))
            }
        }
        runCatching { file.writeText(lines, Charsets.UTF_8) }
            .onSuccess { feedback("Экспортировано заказов: ${model.items.size} → ${file.name}") }
            .onFailure { warn(this, "Не удалось сохранить CSV: ${it.message.orEmpty()}") }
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
