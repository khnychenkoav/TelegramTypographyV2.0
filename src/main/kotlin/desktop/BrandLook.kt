package com.azarin.typography.desktop

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.roundToInt

internal class BrandSurface(
    private val first: Color? = null,
    private val last: Color? = first,
    private val radius: Float = 14f,
    private val edge: Color? = null,
    private val shadow: Boolean = false,
    private val ornament: Boolean = false,
    private val useLineEdge: Boolean = true
) : JPanel() {
    init { isOpaque = false }

    override fun paintComponent(context: Graphics) {
        super.paintComponent(context)
        if (width < 2 || height < 2) return
        val g = context.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val h = height - if (shadow) 3f else 1f
            if (shadow) {
                g.color = Color(15, 23, 42, 10)
                g.fill(RoundRectangle2D.Float(1f, 3f, width - 2f, h, radius + 1, radius + 1))
            }
            val c1 = first ?: surface
            val c2 = last ?: c1
            val shape = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, h, radius, radius)
            if (c1 == c2) {
                g.color = c1
            } else {
                g.paint = GradientPaint(0f, 0f, c1, width.toFloat(), height.toFloat(), c2)
            }
            g.fill(shape)
            val borderColor = edge ?: if (useLineEdge) line else null
            if (borderColor != null) {
                g.color = borderColor
                g.draw(shape)
            }
        } finally {
            g.dispose()
        }
    }
}

internal val runningTone = Color(0x16a34a)

internal class StateDot(private val size: Int = 9) : Icon {
    override fun getIconWidth() = size + 4
    override fun getIconHeight() = size + 4

    override fun paintIcon(component: Component, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val tone = component.foreground
            g.color = Color(tone.red, tone.green, tone.blue, 27)
            g.fillOval(x, y, iconWidth, iconHeight)
            g.color = tone
            g.fillOval(x + 2, y + 2, size, size)
        } finally {
            g.dispose()
        }
    }
}

internal class BrandTab(text: String, icon: Icon) : JToggleButton(text, icon) {
    private var emphasis = 0f
    private val motion = Timer(15) { animate() }
    var badgeCount: Int = 0
        set(value) {
            if (field != value) {
                field = value
                repaint()
            }
        }

    init {
        isOpaque = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        isRolloverEnabled = true
        horizontalAlignment = SwingConstants.LEFT
        iconTextGap = 11
        foreground = sidebarMuted
        margin = Insets(6, 12, 6, 12)
        border = BorderFactory.createEmptyBorder(0, 14, 0, 10)
        alignmentX = Component.LEFT_ALIGNMENT
        preferredSize = Dimension(204, 36)
        minimumSize = Dimension(160, 32)
        maximumSize = Dimension(Int.MAX_VALUE, 37)
        addItemListener {
            foreground = if (isSelected) Color.WHITE else sidebarMuted
            font = font.deriveFont(if (isSelected) Font.BOLD else Font.PLAIN)
        }
        model.addChangeListener {
            if (!isShowing || java.lang.Boolean.getBoolean("typography.reduceMotion")) {
                motion.stop()
                emphasis = target()
                repaint()
            } else if (abs(emphasis - target()) > 0.01f && !motion.isRunning) {
                motion.start()
            }
        }
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(event: java.awt.event.FocusEvent?) = repaint()
            override fun focusLost(event: java.awt.event.FocusEvent?) = repaint()
        })
    }

    private fun target() = when {
        isSelected -> 1f
        model.isRollover -> 0.38f
        else -> 0f
    }

    private fun animate() {
        val next = target()
        emphasis += (next - emphasis) * 0.35f
        if (abs(emphasis - next) < 0.025f) {
            emphasis = next
            motion.stop()
        }
        repaint()
    }

    override fun removeNotify() {
        motion.stop()
        super.removeNotify()
    }

    override fun paintComponent(context: Graphics) {
        val g = context.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val shape = RoundRectangle2D.Float(1f, 2f, width - 2f, height - 4f, 10f, 10f)
            if (emphasis > 0.01f) {
                val alpha = (emphasis * 255).roundToInt().coerceIn(0, 255)
                g.color = if (isSelected) Color(accent.red, accent.green, accent.blue, (alpha * 0.24f).roundToInt().coerceIn(0, 255))
                    else Color(255, 255, 255, (alpha * 0.14f).roundToInt().coerceIn(0, 255))
                g.fill(shape)
                if (isSelected) {
                    g.color = Color(accent.red, accent.green, accent.blue, alpha)
                    g.fill(RoundRectangle2D.Float(2f, 8f, 3.5f, height - 16f, 4f, 4f))
                }
            }
            if (hasFocus()) {
                g.color = Color(accent.red, accent.green, accent.blue, 160)
                g.draw(shape)
            }
        } finally {
            g.dispose()
        }
        super.paintComponent(context)
        if (badgeCount > 0) {
            val bg = context.create() as Graphics2D
            try {
                bg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                bg.font = font.deriveFont(Font.BOLD, 11f)
                val txt = if (badgeCount > 99) "99+" else badgeCount.toString()
                val fm = bg.fontMetrics
                val pw = (fm.stringWidth(txt) + 12).coerceAtLeast(22)
                val ph = 18
                val px = width - pw - 8
                val py = (height - ph) / 2
                bg.color = accent
                bg.fillRoundRect(px, py, pw, ph, ph, ph)
                bg.color = Color.WHITE
                bg.drawString(txt, px + (pw - fm.stringWidth(txt)) / 2, py + fm.ascent + (ph - fm.height) / 2)
            } finally {
                bg.dispose()
            }
        }
    }
}

internal enum class BrandIcon : Icon {
    OVERVIEW, ORDERS, MANAGERS, CLIENTS, CHAT, PRICE, FAQ, FLOW, TELEGRAM, MODEL, IMAGE, SHOP, JOURNAL, CONSENT;

    override fun getIconWidth() = 17
    override fun getIconHeight() = 17

    override fun paintIcon(component: Component, context: Graphics, x: Int, y: Int) {
        val g = context.create() as Graphics2D
        try {
            g.translate(x, y)
            g.scale(17.0 / 24, 17.0 / 24)
            g.color = component.foreground
            g.stroke = BasicStroke(1.65f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) = g.draw(Line2D.Float(x1, y1, x2, y2))
            fun box(x1: Float, y1: Float, w: Float, h: Float, r: Float = 3f) =
                g.draw(RoundRectangle2D.Float(x1, y1, w, h, r, r))
            fun circle(x1: Float, y1: Float, size: Float) = g.draw(Ellipse2D.Float(x1, y1, size, size))
            fun path(vararg points: Pair<Float, Float>) = g.draw(Path2D.Float().apply {
                moveTo(points[0].first, points[0].second)
                points.drop(1).forEach { lineTo(it.first, it.second) }
            })
            when (this) {
                OVERVIEW -> {
                    box(3f, 3f, 18f, 18f)
                    line(8f, 16f, 8f, 12f)
                    line(12f, 16f, 12f, 7f)
                    line(16f, 16f, 16f, 10f)
                }
                ORDERS -> {
                    path(12f to 3f, 21f to 7.5f, 21f to 16.5f, 12f to 21f, 3f to 16.5f, 3f to 7.5f, 12f to 3f)
                    path(3f to 7.5f, 12f to 12f, 21f to 7.5f)
                    line(12f, 12f, 12f, 21f)
                    line(7.5f, 5.25f, 16.5f, 9.75f)
                }
                MANAGERS -> {
                    box(3f, 7f, 18f, 13f)
                    path(8f to 7f, 8f to 4f, 16f to 4f, 16f to 7f)
                    line(3f, 12.5f, 21f, 12.5f)
                    line(12f, 11f, 12f, 14.5f)
                }
                CLIENTS -> {
                    circle(5f, 4f, 6f)
                    circle(14.5f, 6f, 4.5f)
                    g.draw(Path2D.Float().apply {
                        moveTo(2.5f, 19.5f)
                        curveTo(2.5f, 12f, 13.5f, 12f, 13.5f, 19.5f)
                        moveTo(15f, 13.5f)
                        curveTo(18f, 12.5f, 21.5f, 15f, 21.5f, 18.5f)
                    })
                }
                CHAT -> {
                    path(4f to 4f, 20f to 4f, 20f to 16f, 10f to 16f, 4f to 20f, 4f to 4f)
                    line(8f, 9f, 16f, 9f)
                    line(8f, 12f, 13f, 12f)
                }
                PRICE -> {
                    path(4f to 5f, 13f to 5f, 21f to 13f, 13f to 21f, 4f to 12f, 4f to 5f)
                    circle(7.5f, 7.5f, 2.5f)
                }
                FAQ -> {
                    box(4f, 3f, 16f, 18f)
                    path(9f to 8f, 13f to 7f, 15f to 9f, 12f to 12f)
                    circle(11f, 15.5f, 1.5f)
                }
                FLOW -> {
                    box(9f, 3f, 6f, 5f)
                    box(3f, 15f, 7f, 5f)
                    box(14f, 15f, 7f, 5f)
                    line(12f, 8f, 12f, 12f)
                    path(6.5f to 15f, 6.5f to 12f, 17.5f to 12f, 17.5f to 15f)
                }
                TELEGRAM -> {
                    path(3f to 10f, 21f to 4f, 16f to 21f, 11f to 15f, 3f to 10f)
                    line(11f, 15f, 21f, 4f)
                }
                MODEL -> {
                    box(6f, 6f, 12f, 12f)
                    box(10f, 10f, 4f, 4f, 1f)
                    line(12f, 3f, 12f, 6f)
                    line(12f, 18f, 12f, 21f)
                    line(3f, 12f, 6f, 12f)
                    line(18f, 12f, 21f, 12f)
                }
                IMAGE -> {
                    box(3f, 4f, 18f, 16f)
                    circle(7f, 7f, 3f)
                    path(4f to 17f, 10f to 12f, 13f to 15f, 16f to 11f, 21f to 16f)
                }
                SHOP -> {
                    box(4f, 5f, 16f, 15f)
                    line(4f, 10f, 20f, 10f)
                    box(10f, 13f, 4f, 7f, 1f)
                }
                CONSENT -> {
                    path(12f to 3f, 20f to 6f, 20f to 12f, 18f to 16.5f,
                        12f to 21f, 6f to 16.5f, 4f to 12f, 4f to 6f, 12f to 3f)
                    path(8f to 12f, 10.75f to 14.75f, 16f to 9.5f)
                }
                JOURNAL -> {
                    box(5f, 3f, 14f, 18f)
                    line(8f, 8f, 16f, 8f)
                    line(8f, 12f, 16f, 12f)
                    line(8f, 16f, 13f, 16f)
                }
            }
        } finally {
            g.dispose()
        }
    }
}
