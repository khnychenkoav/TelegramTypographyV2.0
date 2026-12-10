package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.productName
import java.awt.BorderLayout
import java.awt.GridLayout
import java.math.BigDecimal
import java.math.RoundingMode
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal class FunnelAnalyticsPanel(
    private val loadBook: () -> OrderBook?,
    private val archive: ChatArchive,
    private val metrics: Metrics
) : JPanel(BorderLayout(0, 12)) {
    private val clientsCount = label("0", 22f, true, accent)
    private val quotesCount = label("0", 22f, true, accent)
    private val ordersCount = label("0", 22f, true, accent)
    private val completedCount = label("0", 22f, true, runningTone)
    private val conversionLabel = label("Конверсия расчёт → заказ: —", 14f, true)
    private val conversionBar = JProgressBar(0, 100).apply {
        isStringPainted = false
        preferredSize = java.awt.Dimension(320, 8)
        maximumSize = java.awt.Dimension(Int.MAX_VALUE, 8)
        foreground = accent
    }
    private val avgEstimateLabel = label("Средняя оценка заказа: —", 14f, color = muted)
    private val topModel = TopRows()
    private val topTable = JTable(topModel).apply { styleTable("Популярные изделия") }

    init {
        isOpaque = false
        val cards = JPanel(GridLayout(1, 4, 10, 0)).apply {
            isOpaque = false
            add(metricCard("Клиенты", clientsCount, BrandIcon.CLIENTS))
            add(metricCard("Расчёты ИИ", quotesCount, BrandIcon.PRICE))
            add(metricCard("Всего заявок", ordersCount, BrandIcon.ORDERS))
            add(metricCard("Завершено", completedCount, BrandIcon.SHOP))
        }
        val summary = card(
            row(conversionLabel, action("Обновить") { refresh() }),
            Box.createVerticalStrut(6),
            conversionBar,
            Box.createVerticalStrut(8),
            avgEstimateLabel
        )
        add(column().apply { add(cards); space(10); add(summary) }, BorderLayout.NORTH)
        add(framedScroll(topTable), BorderLayout.CENTER)
        add(note("Воронка строится по локальной базе заказов, клиентов и счётчикам расчётов на этом компьютере."), BorderLayout.SOUTH)
    }

    fun refresh() {
        object : SwingWorker<Unit, Unit>() {
            var clients = 0
            var quotes = 0L
            var totalOrders = 0
            var doneOrders = 0
            var avgRub: String? = null
            var top = emptyList<Triple<String, Int, Int>>()

            override fun doInBackground() {
                clients = archive.clients().size
                quotes = metrics[Metric.QUOTES]
                val all = loadBook()?.allOrders().orEmpty().filter { it.isOrder }
                totalOrders = all.size
                doneOrders = all.count { it.status == OrderStatus.COMPLETED }
                val estimates = all.mapNotNull { it.communicatedEstimate?.replace(',', '.')?.toBigDecimalOrNull() }
                if (estimates.isNotEmpty()) {
                    val sum = estimates.reduce(BigDecimal::add)
                    avgRub = sum.divide(BigDecimal.valueOf(estimates.size.toLong()), 0, RoundingMode.HALF_UP).toPlainString()
                }
                top = all.groupBy { it.productName().ifBlank { "Без названия" } }
                    .entries
                    .map { (name, list) -> Triple(name, list.size, list.count { it.status == OrderStatus.COMPLETED }) }
                    .sortedByDescending { it.second }
                    .take(20)
            }

            override fun done() {
                clientsCount.text = clients.toString()
                quotesCount.text = quotes.toString()
                ordersCount.text = totalOrders.toString()
                completedCount.text = doneOrders.toString()
                val convPct = if (quotes > 0) minOf(100.0, totalOrders * 100.0 / quotes) else 0.0
                val conv = if (quotes > 0) "%.1f%%".format(convPct) else "—"
                val closeRate = if (totalOrders > 0) "%.1f%%".format(doneOrders * 100.0 / totalOrders) else "—"
                conversionLabel.text = "Конверсия расчёт → заказ: $conv   ·   Завершение заказов: $closeRate"
                conversionBar.value = convPct.toInt()
                val toolCalls = metrics[Metric.TOOL_CALLS]
                val toolErrors = metrics[Metric.TOOL_ERRORS]
                val toolInfo = if (toolCalls > 0) "   ·   Инструменты ИИ: $toolCalls (ошибок: $toolErrors)" else ""
                avgEstimateLabel.text = "Средняя оценка заказа: " + (avgRub?.let { "$it ₽" } ?: "пока нет данных") + toolInfo
                topModel.items = top
                topModel.fireTableDataChanged()
            }
        }.execute()
    }

    private class TopRows : AbstractTableModel() {
        var items = emptyList<Triple<String, Int, Int>>()
        private val headers = listOf("Изделие / услуга", "Заявок", "Завершено")
        override fun getRowCount() = items.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String = items[row].let {
            when (column) {
                0 -> it.first
                1 -> it.second.toString()
                else -> it.third.toString()
            }
        }
    }
}
