package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import javax.swing.*

internal class UsagePanel(
    private val ledger: UsageLedger,
    private val archive: ChatArchive,
    private val scope: () -> String?,
    private val clear: (Long) -> Unit,
    private val resetLimits: (Long) -> Unit
) : JPanel(BorderLayout(0, 12)) {
    private data class Target(val client: ChatClient?) {
        override fun toString() = client?.toString() ?: "Все клиенты"
    }
    private data class Snapshot(val clients: List<ChatClient>, val points: List<UsagePoint>, val context: ContextUsage?)
    private val clients = JComboBox(arrayOf(Target(null)))
    private val period = JComboBox(UsagePeriod.entries.toTypedArray())
    private val status = label("Выберите клиента, чтобы увидеть его контекст.", 13f, color = muted)
    private val count = label("—", 13f, color = muted)
    private val tokens = Bars("Токены", false)
    private val photos = Bars("Изображения", true)
    private val progress = JProgressBar(0, 24).apply { isStringPainted = true; string = "Контекст" }
    private val reset = action("Очистить контекст") { resetSelected() }.apply { isEnabled = false }
    private val limits = action("Сбросить лимиты") { resetSelected(limitsOnly = true) }.apply { isEnabled = false }
    private var snapshot = 0L
    private var loading = false
    private var replacing = false
    private var currentClients = emptyList<ChatClient>()

    init {
        isOpaque = false
        add(column().apply {
            add(row(JLabel("Период"), period, JLabel("Клиент"), clients, action("Обновить") { refresh() }))
            space(8)
            add(card(column().apply {
                add(row(progress, reset, limits))
                add(status)
            }))
            space(8)
            add(count)
        }, BorderLayout.NORTH)
        add(JPanel(GridLayout(2, 1, 0, 10)).apply {
            isOpaque = false
            add(card(tokens))
            add(card(photos))
        }, BorderLayout.CENTER)
        period.addActionListener { refresh() }
        clients.addActionListener { if (!replacing) refresh() }
    }

    private fun selected() = (clients.selectedItem as? Target)?.client

    fun refresh() {
        val scope = scope()
        val target = selected()?.chatId
        val window = period.selectedItem as UsagePeriod
        if (loading) {
            snapshot++
            return
        }
        loading = true
        val query = ++snapshot
        object : SwingWorker<Snapshot, Unit>() {
            override fun doInBackground(): Snapshot = if (scope == null) Snapshot(emptyList(), emptyList(), null) else Snapshot(
                archive.clients(),
                ledger.series(scope, window, target),
                target?.let { ledger.context(scope, it) }
            )

            override fun done() {
                loading = false
                if (query != snapshot) {
                    refresh()
                    return
                }
                val data = runCatching { get() }.getOrElse {
                    status.text = "Не удалось загрузить статистику."
                    return
                }
                if (currentClients != data.clients) {
                    currentClients = data.clients
                    replacing = true
                    clients.model = DefaultComboBoxModel((listOf(Target(null)) + data.clients.map(::Target)).toTypedArray())
                    clients.selectedItem = data.clients.firstOrNull { it.chatId == target }?.let(::Target) ?: Target(null)
                    replacing = false
                }
                show(data)
            }
        }.execute()
    }

    private fun show(data: Snapshot) {
        val context = data.context
        progress.value = context?.turns ?: 0
        progress.string = context?.let { "${it.turns}/24 обмена" } ?: "Контекст клиента"
        status.text = if (context == null) "Выберите клиента, чтобы увидеть его контекст."
            else "≈ ${context.estimatedTokens} токенов в сохранённых репликах"
        reset.isEnabled = context != null
        limits.isEnabled = context != null
        val exact = data.points.sumOf { it.tokens }
        val estimated = data.points.sumOf { it.estimated }
        val generated = data.points.sumOf { it.photos }
        count.text = "Токены провайдера: $exact · оценка: $estimated · изображений: $generated"
        tokens.points = data.points
        photos.points = data.points
    }

    private fun resetSelected(limitsOnly: Boolean = false) {
        val client = selected() ?: return
        val title = if (limitsOnly) "Сбросить суточные лимиты" else "Очистить контекст"
        if (JOptionPane.showConfirmDialog(this, "$title для клиента «$client»?",
                title, JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        reset.isEnabled = false
        limits.isEnabled = false
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() = if (limitsOnly) resetLimits(client.chatId) else clear(client.chatId)
            override fun done() {
                runCatching { get() }.onSuccess {
                    if (limitsOnly) JOptionPane.showMessageDialog(this@UsagePanel, "Суточные лимиты клиента сброшены.")
                }.onFailure { warn(this@UsagePanel, it.cause?.message ?: "Операция не выполнена.") }
                refresh()
            }
        }.execute()
    }

    private class Bars(private val title: String, private val images: Boolean) : JComponent() {
        var points = emptyList<UsagePoint>()
            set(value) { field = value; repaint() }

        init {
            preferredSize = Dimension(540, 155)
            toolTipText = ""
        }

        private val margin = 47
        private val knownColor = Color(0xB95529)
        private val estimatedColor = Color(0xEAA674)

        override fun getToolTipText(event: MouseEvent): String? {
            val width = width - margin - 10
            if (width <= 0 || event.x < margin) return null
            val point = points.getOrNull((event.x - margin) * points.size / width) ?: return null
            return if (images) "${point.label}. Изображений: ${point.photos}"
                else "${point.label}. Токены провайдера: ${point.tokens}, оценка: ${point.estimated}"
        }

        override fun paintComponent(context: Graphics) {
            super.paintComponent(context)
            val g = context.create() as Graphics2D
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.color = Color(0x402A22)
                g.font = font.deriveFont(java.awt.Font.BOLD, 14f)
                g.drawString(title, 0, 16)
                if (points.isEmpty()) return
                val top = 27
                val bottom = height - 23
                val span = width - margin - 10
                if (bottom <= top || span <= 0) return
                val maximum = (points.maxOfOrNull { if (images) it.photos else it.tokens + it.estimated } ?: 0).coerceAtLeast(1)
                g.font = font.deriveFont(11f)
                g.color = muted
                g.drawString(maximum.toString(), 0, top + 5)
                g.drawString("0", 0, bottom)
                g.color = Color(0xEDE1D6)
                g.drawLine(margin, top, width - 10, top)
                g.drawLine(margin, bottom, width - 10, bottom)
                val step = span.toDouble() / points.size
                val thick = (step * 0.74).toInt().coerceAtLeast(1)
                points.forEachIndexed { index, point ->
                    val x = margin + (index * step).toInt()
                    val exact = if (images) point.photos else point.tokens
                    val estimate = if (images) 0 else point.estimated
                    val h = (exact.toDouble() / maximum * (bottom - top)).toInt()
                    val e = (estimate.toDouble() / maximum * (bottom - top)).toInt()
                    g.color = knownColor
                    g.fillRect(x, bottom - h, thick, h)
                    g.color = estimatedColor
                    g.fillRect(x, bottom - h - e, thick, e)
                    if (index % (if (points.size <= 7) 1 else 5) == 0) {
                        g.color = muted
                        g.drawString(point.label, x, height - 6)
                    }
                }
            } finally { g.dispose() }
        }
    }
}
