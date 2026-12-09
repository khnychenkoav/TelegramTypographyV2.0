package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.GridLayout
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JLabel
import javax.swing.JPanel

internal class OverviewPanel {
    private val live = label("Подключите Telegram, чтобы начать.", 15f)
    private val users = label("0", 25f, true)
    private val values = Metric.entries.associateWith { label("0", 17f, true) }
    private val queue = label("0", 17f, true)
    private val average = label("—", 17f, true)
    private val timeFormat = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.systemDefault())

    val panel: JPanel = run {
        val highlights = JPanel(GridLayout(1, 4, 12, 0)).apply {
            isOpaque = false
            add(metricCard("Пользователи", users, BrandIcon.SHOP))
            add(metricCard(Metric.MESSAGES.label, values.getValue(Metric.MESSAGES), BrandIcon.CHAT))
            add(metricCard(Metric.QUOTES.label, values.getValue(Metric.QUOTES), BrandIcon.PRICE))
            add(metricCard(Metric.ORDERS.label, values.getValue(Metric.ORDERS), BrandIcon.ORDERS))
        }
        val list = JPanel(GridLayout(0, 2, 20, 10)).apply {
            isOpaque = false
            fun item(name: String, value: JLabel) = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                add(label(name), BorderLayout.CENTER)
                add(value, BorderLayout.EAST)
            }
            listOf(
                Metric.FAQ, Metric.CLICKS, Metric.OPERATOR, Metric.DELIVERY_ERRORS,
                Metric.FAST, Metric.SMART, Metric.AI_ERRORS
            ).forEach { add(item(it.label, values.getValue(it))) }
            add(item("В очереди или обработке", queue))
            add(item("Средний ответ ИИ", average))
        }
        pageBody(card(live), highlights, card(list))
    }

    fun update(
        running: Boolean,
        started: Instant?,
        lastUpdate: Instant?,
        issue: String,
        userCount: Int,
        pendingCount: Long,
        metric: (Metric) -> Long
    ) {
        users.text = userCount.toString()
        values.forEach { (key, value) -> value.text = metric(key).toString() }
        queue.text = pendingCount.toString()
        val completed = metric(Metric.FAST) + metric(Metric.SMART)
        average.text = if (completed == 0L) "—" else "%.1f с".format(metric(Metric.AI_TOTAL_MS) / completed / 1000.0)
        live.text = when {
            issue.isNotEmpty() -> issue
            !running || started == null -> "Заполните подключение Telegram и нажмите «Запустить бота»."
            else -> {
                val minutes = Duration.between(started, Instant.now()).toMinutes()
                val updateText = lastUpdate?.let(timeFormat::format) ?: "ожидается"
                "В работе ${minutes / 60} ч ${minutes % 60} мин    ·    Последнее обновление: $updateText"
            }
        }
    }
}
