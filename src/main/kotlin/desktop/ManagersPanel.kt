package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.OrderOwner
import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.WorkOrder
import com.azarin.typography.bot.productName
import com.azarin.typography.bot.rubleEstimate
import java.awt.BorderLayout
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.table.DefaultTableModel

internal class ManagersPanel(
    private val book: () -> OrderBook?,
    private val archive: ChatArchive,
    private val customers: CustomerRecords,
    private val openChat: (Long) -> Unit
) : JPanel(BorderLayout(0, 10)) {
    private data class ManagerRow(val owner: OrderOwner, val orders: List<WorkOrder>) {
        fun count(status: OrderStatus, from: Long = 0, to: Long = Long.MAX_VALUE) =
            orders.count { it.status == status && closer(it)?.id == owner.id && it.updatedAt in from until to }
        fun open(from: Long = 0, to: Long = Long.MAX_VALUE) =
            orders.count { !it.status.closed && it.owner?.id == owner.id && it.updatedAt in from until to }
        fun revenue(from: Long = 0, to: Long = Long.MAX_VALUE): BigDecimal =
            orders.filter { it.status == OrderStatus.COMPLETED && closer(it)?.id == owner.id && it.updatedAt in from until to }
                .mapNotNull { rubleEstimate(it.price)?.replace(',', '.')?.toBigDecimalOrNull() }
                .fold(BigDecimal.ZERO, BigDecimal::add)
        fun averageResponse(from: Long = 0, to: Long = Long.MAX_VALUE): Long? {
            val values = orders.filter { it.owner?.id == owner.id && it.updatedAt in from until to }.mapNotNull { order ->
                val start = order.createdAt.takeIf { it > 0 } ?: order.updatedAt
                order.firstResponseAt?.minus(start)?.takeIf { it in 0..MAX_RESPONSE_MS }
            }
            return values.takeIf { it.isNotEmpty() }?.average()?.toLong()
        }
    }

    private val tableModel = object : DefaultTableModel(arrayOf("Менеджер", "Завершено", "Отменено", "В работе",
        "Сумма, ₽", "Первый ответ"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JTable(tableModel).apply { styleTable("Статистика менеджеров") }
    private val orderModel = DefaultListModel<WorkOrder>()
    private val orderCell = DefaultListCellRenderer()
    private val orderList = JList(orderModel).apply {
        cellRenderer = ListCellRenderer { list, item, index, selected, focused ->
            orderCell.getListCellRendererComponent(list,
                "${item.code} · ${item.productName()} · ${item.status.label}", index, selected, focused)
        }
    }
    private val details = area("", 12).apply { isEditable = false }
    private val status = label("Статистика появится после работы менеджеров с карточками.", 13f, color = muted)
    private val open = action("Открыть чат клиента") { orderList.selectedValue?.let { openChat(it.client) } }
    private val remarks = action("Замечания") { showRemarks() }
    private val newRemark = action("Выдать замечание") { issueRemark() }
    private val export = action("CSV за месяц") { exportMonth() }
    private val date = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())
    private var data = emptyList<ManagerRow>()
    private var scope = ""
    private var loading = false
    private var selectedLoad = 0
    private var historyVersion = -1L

    init {
        isOpaque = false
        add(row(status, remarks, newRemark, export), BorderLayout.NORTH)
        val orders = JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            add(label("Карточки выбранного менеджера", 14f, true), BorderLayout.NORTH)
            add(framedScroll(orderList))
            add(row(open), BorderLayout.SOUTH)
        }
        val left = JSplitPane(JSplitPane.VERTICAL_SPLIT, framedScroll(table), orders).apply {
            resizeWeight = 0.45
            dividerLocation = 190
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, framedScroll(details)).apply {
            resizeWeight = 0.46
            dividerLocation = 380
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) renderOrders() }
        orderList.addListSelectionListener { if (!it.valueIsAdjusting) renderDetails() }
        renderDetails()
    }

    fun refresh() {
        if (loading) return
        loading = true
        object : SwingWorker<Triple<String, List<ManagerRow>, Long>, Unit>() {
            override fun doInBackground(): Triple<String, List<ManagerRow>, Long> {
                val current = book() ?: return Triple("", emptyList(), 0L)
                val orders = current.allOrders()
                val byManager = orders.flatMap { order ->
                    listOfNotNull(order.owner?.id, closer(order)?.id).distinct().map { it to order }
                }.groupBy({ it.first }, { it.second })
                val authored = archive.managerOrders(current.scope)
                val byNumber = orders.associateBy(WorkOrder::number)
                val rows = current.roster().map { manager ->
                    val mentioned = authored[manager.id].orEmpty().mapNotNull(byNumber::get)
                    ManagerRow(manager, (byManager[manager.id].orEmpty() + mentioned)
                        .distinctBy(WorkOrder::number).sortedByDescending(WorkOrder::updatedAt))
                }.sortedWith(compareByDescending<ManagerRow> { it.count(OrderStatus.COMPLETED) }.thenBy { it.owner.name })
                return Triple(current.scope, rows, archive.dataVersion())
            }

            override fun done() {
                loading = false
                val (newScope, rows, version) = runCatching { get() }.getOrElse {
                    status.text = "Не удалось загрузить статистику."
                    return
                }
                val historyChanged = historyVersion != version
                historyVersion = version
                if (scope == newScope && data == rows) {
                    if (historyChanged && orderList.selectedValue != null) renderDetails()
                    return
                }
                val manager = selectedManager()?.owner?.id
                val order = orderList.selectedValue?.number
                scope = newScope
                data = rows
                tableModel.rowCount = 0
                rows.forEach { tableModel.addRow(arrayOf(it.owner.name, it.count(OrderStatus.COMPLETED),
                    it.count(OrderStatus.CANCELLED), it.open(), it.revenue().stripTrailingZeros().toPlainString(),
                    formatResponse(it.averageResponse()))) }
                status.text = if (rows.isEmpty()) "Пока нет менеджеров с активностью." else
                    "Менеджеров: ${rows.size} · учтены заказы за всё время. CSV выгружает текущий месяц."
                val index = rows.indexOfFirst { it.owner.id == manager }.takeIf { it >= 0 } ?: 0
                if (rows.isNotEmpty()) table.setRowSelectionInterval(index, index) else renderOrders()
                (0 until orderModel.size()).firstOrNull { orderModel[it].number == order }?.let { orderList.selectedIndex = it }
            }
        }.execute()
    }

    private fun selectedManager() = data.getOrNull(table.selectedRow)

    private fun renderOrders() {
        orderModel.clear()
        selectedManager()?.orders.orEmpty().forEach(orderModel::addElement)
        if (!orderModel.isEmpty) orderList.selectedIndex = 0 else renderDetails()
    }

    private fun renderDetails() {
        val version = ++selectedLoad
        val order = orderList.selectedValue
        val manager = selectedManager()?.owner
        val currentScope = scope
        open.isEnabled = order != null
        remarks.isEnabled = manager != null
        newRemark.isEnabled = manager != null
        if (order == null || manager == null) {
            details.text = "Выберите менеджера и карточку, чтобы посмотреть условия и отправленные сообщения."
            return
        }
        val description = order.managerSummary() + if (order.status.closed) {
            "\n\nЗакрыл: ${closer(order)?.name ?: "автор неизвестен"} · ${date.format(Instant.ofEpochMilli(order.updatedAt))}"
        } else ""
        details.text = description
        object : SwingWorker<List<ChatMessage>, Unit>() {
            override fun doInBackground() = archive.managerMessages(manager.id, currentScope, order.number)
            override fun done() {
                if (version != selectedLoad) return
                val messages = runCatching { get() }.getOrNull()
                val transcript = when {
                    messages == null -> "Не удалось загрузить сообщения."
                    messages.isEmpty() -> "В архиве этой карточки нет сообщений с подтверждённым автором. Старую переписку можно посмотреть в чате клиента."
                    else -> messages.joinToString("\n\n") { "${date.format(Instant.ofEpochMilli(it.utc))} · ${it.managerName}\n${it.text}" }
                }
                details.text = "$description\n\nСообщения менеджера\n\n$transcript"
                details.caretPosition = 0
            }
        }.execute()
    }

    private fun showRemarks() {
        val manager = selectedManager()?.owner ?: return
        val currentScope = scope
        object : SwingWorker<List<ManagerRemark>, Unit>() {
            override fun doInBackground() = customers.remarks(currentScope, manager.id)
            override fun done() {
                val rows = runCatching { get() }.getOrNull()
                val report = when {
                    rows == null -> "Не удалось открыть журнал замечаний."
                    rows.isEmpty() -> "Замечаний пока нет."
                    else -> rows.joinToString("\n\n") { remark ->
                        listOfNotNull(
                            "${date.format(Instant.ofEpochMilli(remark.created))} · ${remark.origin}" +
                                (remark.order?.let { " · AZ-" + it.toString().padStart(6, '0') } ?: ""),
                            remark.detail,
                            remark.evidence?.let { "Реплика: $it" }
                        ).joinToString("\n")
                    }
                }
                val reportArea = area(report, 15).apply { isEditable = false; columns = 52; caretPosition = 0 }
                JOptionPane.showMessageDialog(this@ManagersPanel, framedScroll(reportArea), "Замечания · ${manager.name}",
                    JOptionPane.PLAIN_MESSAGE)
            }
        }.execute()
    }

    private fun formatResponse(ms: Long?): String = when {
        ms == null -> "—"
        ms < 60_000 -> "${ms / 1000} с"
        ms < 3_600_000 -> "${ms / 60_000} мин"
        else -> "${ms / 3_600_000} ч ${(ms % 3_600_000) / 60_000} мин"
    }

    private fun cell(value: Any?) = value.toString().replace(';', ',').replace('\n', ' ').replace('\r', ' ')

    private fun exportMonth() {
        val rows = data
        if (rows.isEmpty()) {
            status.text = "Нет данных для выгрузки."
            return
        }
        val zone = ZoneId.systemDefault()
        val month = YearMonth.now(zone)
        val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val orders = rows.flatMap { it.orders }.distinctBy(WorkOrder::number).filter { it.updatedAt in start until end }
        if (orders.isEmpty()) {
            status.text = "За $month нет заказов для выгрузки."
            return
        }
        val chooser = JFileChooser().apply {
            dialogTitle = "Выгрузка KPI и заказов"
            selectedFile = java.io.File("typography-kpi-$month.csv")
            fileFilter = FileNameExtensionFilter("CSV", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val selected = chooser.selectedFile.toPath()
        val path = if (selected.fileName.toString().endsWith(".csv", true)) selected
        else selected.resolveSibling(selected.fileName.toString() + ".csv")
        val csv = buildString {
            append('\uFEFF')
            appendLine("KPI за $month")
            appendLine("Менеджер;Завершено;Отменено;В работе;Сумма закрытых, ₽;Средний первый ответ")
            rows.forEach { row ->
                appendLine(listOf(
                    cell(row.owner.name),
                    row.count(OrderStatus.COMPLETED, start, end),
                    row.count(OrderStatus.CANCELLED, start, end),
                    row.open(start, end),
                    row.revenue(start, end).stripTrailingZeros().toPlainString(),
                    formatResponse(row.averageResponse(start, end))
                ).joinToString(";"))
            }
            appendLine()
            appendLine("Заказы")
            appendLine("Номер;Создан;Обновлён;Статус;Менеджер;Клиент;Изделие;Цена;Первый ответ")
            orders.sortedBy(WorkOrder::number).forEach { order ->
                appendLine(listOf(
                    cell(order.code),
                    cell(order.createdAt.takeIf { it > 0 }?.let { date.format(Instant.ofEpochMilli(it)) } ?: "—"),
                    cell(date.format(Instant.ofEpochMilli(order.updatedAt))),
                    cell(order.status.label),
                    cell(order.owner?.name.orEmpty()),
                    cell(order.client),
                    cell(order.productName()),
                    cell(order.price.orEmpty()),
                    cell(order.firstResponseAt?.let { date.format(Instant.ofEpochMilli(it)) }.orEmpty())
                ).joinToString(";"))
            }
        }
        runCatching { Files.writeString(path, csv, Charsets.UTF_8) }
            .onSuccess { status.text = "Выгружено: ${path.fileName}" }
            .onFailure { warn(this, "Не удалось сохранить CSV: ${it.message}") }
    }

    private fun issueRemark() {
        val manager = selectedManager()?.owner ?: return
        val order = orderList.selectedValue
        val currentScope = scope
        val detail = area("", 5).apply { columns = 48 }
        val link = JCheckBox(order?.let { "Связать с ${it.code}" } ?: "", false)
        val form = column().apply {
            add(note("Опишите факт и что нужно исправить. Замечание сохраняется во внутреннем журнале."))
            add(framedScroll(detail))
            if (order != null) add(link)
        }
        while (confirm(this, form, "Замечание · ${manager.name}")) {
            val text = detail.text.trim()
            if (text.isBlank() || text.length > 1500) {
                warn(this, "Введите замечание до 1500 символов.")
                continue
            }
            val linked = order.takeIf { link.isSelected }
            val ownerName = manager.name
            object : SwingWorker<Boolean, Unit>() {
                override fun doInBackground() = customers.remark(currentScope, manager.id, linked?.client, linked?.number, text)
                override fun done() {
                    if (runCatching { get() }.getOrDefault(false)) status.text = "Замечание сохранено · $ownerName"
                    else warn(this@ManagersPanel, "Не удалось сохранить замечание.")
                }
            }.execute()
            return
        }
    }

    private companion object {
        const val MAX_RESPONSE_MS = 30L * 24 * 60 * 60 * 1000
        fun closer(order: WorkOrder) = if (order.status.closed) order.closedBy ?: order.owner else null
    }
}
