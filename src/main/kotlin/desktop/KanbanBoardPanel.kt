package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderStatus
import com.azarin.typography.bot.WorkOrder
import com.azarin.typography.bot.productName
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.border.EmptyBorder

internal class KanbanBoardPanel(
    private val onSelect: (WorkOrder) -> Unit,
    private val onOpenChat: (Long) -> Unit,
    private val onMove: (WorkOrder, OrderStatus) -> Unit,
    private val slaMinutes: () -> Int = { 30 }
) : JPanel(BorderLayout()) {

    private data class ColumnSpec(
        val title: String,
        val color: Color,
        val statuses: Set<OrderStatus>,
        val dropTarget: OrderStatus
    )

    private val specs = listOf(
        ColumnSpec("Новые", Color(0x2563EB), setOf(OrderStatus.NEW), OrderStatus.NEW),
        ColumnSpec("В работе", Color(0xD97706), setOf(OrderStatus.IN_WORK), OrderStatus.IN_WORK),
        ColumnSpec("Ждём клиента", Color(0xEA580C), setOf(OrderStatus.WAITING_CLIENT), OrderStatus.WAITING_CLIENT),
        ColumnSpec("В печати", Color(0x7C3AED), setOf(OrderStatus.CONFIRMED, OrderStatus.PRODUCTION), OrderStatus.PRODUCTION),
        ColumnSpec("Готово", Color(0x16A34A), setOf(OrderStatus.READY), OrderStatus.READY),
        ColumnSpec("Закрыты", Color(0x64748B), setOf(OrderStatus.COMPLETED, OrderStatus.CANCELLED), OrderStatus.COMPLETED)
    )

    private val board = JPanel(GridLayout(1, specs.size, 10, 0)).apply {
        isOpaque = false
        border = EmptyBorder(4, 2, 4, 2)
    }
    private var ordersById = mapOf<Long, WorkOrder>()
    private var selectedNumber: Long? = null

    init {
        isOpaque = false
        val scroller = JScrollPane(board).apply {
            border = BorderFactory.createEmptyBorder()
            viewport.isOpaque = false
            isOpaque = false
            horizontalScrollBar.unitIncrement = 20
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_NEVER
        }
        add(scroller, BorderLayout.CENTER)
    }

    fun render(orders: List<WorkOrder>, selected: Long? = selectedNumber) {
        selectedNumber = selected
        ordersById = orders.associateBy { it.number }
        board.removeAll()
        val now = System.currentTimeMillis()
        val slaMs = slaMinutes().takeIf { it > 0 }?.let { it * 60_000L }

        for (spec in specs) {
            val colOrders = orders.filter { it.status in spec.statuses }
            board.add(buildColumn(spec, colOrders, now, slaMs))
        }
        board.revalidate()
        board.repaint()
    }

    private fun buildColumn(spec: ColumnSpec, items: List<WorkOrder>, now: Long, slaMs: Long?): JPanel {
        val listPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(6, 6, 6, 6)
        }
        items.forEach { order ->
            listPanel.add(buildCard(order, spec.color, now, slaMs))
            listPanel.add(Box.createVerticalStrut(8))
        }
        listPanel.add(Box.createVerticalGlue())

        val dropHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport): Boolean =
                support.isDataFlavorSupported(DataFlavor.stringFlavor)

            override fun importData(support: TransferSupport): Boolean {
                if (!canImport(support)) return false
                val id = runCatching {
                    support.transferable.getTransferData(DataFlavor.stringFlavor).toString().toLongOrNull()
                }.getOrNull() ?: return false
                val order = ordersById[id] ?: return false
                if (order.status in spec.statuses) return false
                onMove(order, spec.dropTarget)
                return true
            }
        }
        listPanel.transferHandler = dropHandler

        val header = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            border = EmptyBorder(8, 10, 6, 10)
            val titleLbl = JLabel("● ${spec.title}").apply {
                font = font.deriveFont(Font.BOLD, 13f)
                foreground = spec.color
            }
            val badge = JLabel(items.size.toString()).apply {
                font = font.deriveFont(Font.BOLD, 12f)
                foreground = muted
            }
            add(titleLbl, BorderLayout.WEST)
            add(badge, BorderLayout.EAST)
        }

        val scroll = JScrollPane(listPanel).apply {
            border = BorderFactory.createEmptyBorder()
            viewport.isOpaque = false
            isOpaque = false
            verticalScrollBar.unitIncrement = 16
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            transferHandler = dropHandler
        }

        return JPanel(BorderLayout()).apply {
            background = Color(0xF1F5F9)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(line, 1, true),
                EmptyBorder(2, 2, 2, 2)
            )
            preferredSize = Dimension(210, 420)
            minimumSize = Dimension(180, 260)
            transferHandler = dropHandler
            add(header, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    private fun buildCard(order: WorkOrder, accentColor: Color, now: Long, slaMs: Long?): JPanel {
        val overdue = order.status == OrderStatus.NEW && slaMs != null && (now - order.updatedAt) >= slaMs
        val isSel = order.number == selectedNumber
        val card = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = Color.WHITE
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 118)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(
                    if (isSel) 2 else 1,
                    4,
                    if (isSel) 2 else 1,
                    if (isSel) 2 else 1,
                    if (overdue) Color(0xDC2626) else if (isSel) accentColor else line
                ),
                EmptyBorder(8, 9, 8, 9)
            )
            val top = JPanel(BorderLayout()).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                add(label(order.code, 12.5f, true, ink), BorderLayout.WEST)
                if (overdue) {
                    val mins = (now - order.updatedAt) / 60_000
                    add(label("⏰ ${mins}м", 11f, true, Color(0xDC2626)), BorderLayout.EAST)
                } else if (!order.communicatedEstimate.isNullOrBlank()) {
                    add(label(order.communicatedEstimate.take(16), 11.5f, true, Color(0x059669)), BorderLayout.EAST)
                }
            }
            add(top)
            add(Box.createVerticalStrut(4))
            add(label(order.productName().take(34), 12.5f, false, ink).apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(3))
            val sub = order.contact?.take(26) ?: order.owner?.name?.take(26) ?: "Без ответственного"
            add(label(sub, 11f, false, muted).apply { alignmentX = Component.LEFT_ALIGNMENT })
        }

        card.transferHandler = object : TransferHandler() {
            override fun getSourceActions(c: JComponent?) = MOVE
            override fun createTransferable(c: JComponent?): Transferable = StringSelection(order.number.toString())
        }
        val mouse = object : MouseAdapter() {
            private var pressedAt: Point? = null
            override fun mousePressed(e: MouseEvent) {
                pressedAt = e.point
                selectedNumber = order.number
                onSelect(order)
            }
            override fun mouseDragged(e: MouseEvent) {
                val p = pressedAt ?: return
                if (p.distance(e.point) > 6) {
                    card.transferHandler.exportAsDrag(card, e, TransferHandler.MOVE)
                    pressedAt = null
                }
            }
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) onOpenChat(order.client)
            }
        }
        card.addMouseListener(mouse)
        card.addMouseMotionListener(mouse)
        return card
    }
}
