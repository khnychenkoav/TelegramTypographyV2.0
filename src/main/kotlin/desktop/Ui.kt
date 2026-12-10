package com.azarin.typography.desktop

import com.formdev.flatlaf.FlatLightLaf
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Rectangle
import javax.swing.*
import javax.swing.border.EmptyBorder

internal val ink = Color(0x0f172a)
internal val muted = Color(0x64748b)
internal var accent = Color(0x2563eb)
internal var accentHover = Color(0x1d4ed8)
internal var accentPale = Color(0xeff6ff)
internal val paper = Color(0xf4f6fa)
internal val surface = Color(0xffffff)
internal val line = Color(0xe2e8f0)
internal val sidebarBg = Color(0x0f172a)
internal val sidebarSurface = Color(0x1e293b)
internal val sidebarInk = Color(0xf1f5f9)
internal val sidebarMuted = Color(0x94a3b8)

internal fun applyBranding(branding: BrandingSettings) {
    val rawHex = if (branding.accentHex.equals("#943c12", ignoreCase = true)) "#2563eb" else branding.accentHex
    val parsed = runCatching { Color.decode(rawHex) }.getOrNull() ?: Color(0x2563eb)
    accent = parsed
    accentHover = Color(
        (parsed.red * 0.85f).toInt().coerceIn(0, 255),
        (parsed.green * 0.85f).toInt().coerceIn(0, 255),
        (parsed.blue * 0.85f).toInt().coerceIn(0, 255)
    )
    accentPale = Color(
        (parsed.red + 255 * 5) / 6,
        (parsed.green + 255 * 5) / 6,
        (parsed.blue + 255 * 5) / 6
    )
}

internal fun setupLookAndFeel(branding: BrandingSettings) {
    applyBranding(branding)
    FlatLightLaf.setup()
    UIManager.put("defaultFont", Font("Segoe UI", Font.PLAIN, 14))
    UIManager.put("Component.arc", 10)
    UIManager.put("Button.arc", 10)
    UIManager.put("TextComponent.arc", 10)
    UIManager.put("CheckBox.arc", 5)
    UIManager.put("Component.focusWidth", 1)
    UIManager.put("Component.focusColor", accent)
    UIManager.put("Component.accentColor", accent)
    UIManager.put("Component.borderColor", line)
    UIManager.put("Button.background", surface)
    UIManager.put("Button.foreground", ink)
    UIManager.put("Button.default.background", accent)
    UIManager.put("Button.default.foreground", Color.WHITE)
    UIManager.put("Button.default.focusedBackground", accentHover)
    UIManager.put("Button.default.hoverBackground", accentHover)
    UIManager.put("Button.default.pressedBackground", accentHover)
    UIManager.put("Button.default.borderColor", accent)
    UIManager.put("Button.default.borderWidth", 1)
    UIManager.put("Button.margin", Insets(7, 14, 7, 14))
    UIManager.put("Table.selectionBackground", accentPale)
    UIManager.put("Table.selectionForeground", ink)
    UIManager.put("Table.rowHeight", 40)
    UIManager.put("Table.showVerticalLines", false)
    UIManager.put("TableHeader.background", Color(0xf8fafc))
    UIManager.put("TableHeader.foreground", muted)
    UIManager.put("TableHeader.height", 38)
    UIManager.put("TableHeader.cellMargins", Insets(4, 12, 4, 12))
    UIManager.put("TabbedPane.underlineColor", accent)
    UIManager.put("TabbedPane.tabHeight", 38)
    UIManager.put("TabbedPane.showTabSeparators", false)
    UIManager.put("TabbedPane.selectedForeground", accent)
    UIManager.put("ScrollBar.width", 8)
    UIManager.put("ScrollBar.thumbArc", 999)
    UIManager.put("ScrollBar.thumbInsets", Insets(2, 2, 2, 2))
    UIManager.put("ScrollBar.thumb", Color(0xcbd5e1))
}

internal fun column() = JPanel().apply {
    isOpaque = false
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
}

internal fun row(vararg components: Component) = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 8, 0)).apply {
    isOpaque = false
    components.forEach(::add)
}

internal fun label(text: String, size: Float = 14f, strong: Boolean = false, color: Color = ink) =
    JLabel(text).apply {
        foreground = color
        font = font.deriveFont(if (strong) Font.BOLD else Font.PLAIN, size)
    }

internal fun action(text: String, primary: Boolean = false, work: () -> Unit) = JButton(text).apply {
    if (primary) {
        background = accent
        foreground = Color.WHITE
        putClientProperty("JButton.buttonType", "default")
    }
    addActionListener { work() }
}

internal fun field(value: String = "") = JTextField(value, 24)

internal fun area(value: String = "", lines: Int = 3) = JTextArea(value, lines, 38).apply {
    lineWrap = true
    wrapStyleWord = true
    border = EmptyBorder(6, 8, 6, 8)
}

internal fun card(vararg components: Component): JPanel = surfaceCard(null, null, components)

internal fun metricCard(name: String, value: JLabel, icon: Icon): JPanel {
    value.foreground = ink
    value.font = value.font.deriveFont(Font.BOLD, 28f)
    val badge = JLabel(icon).apply {
        isOpaque = true
        background = accentPale
        foreground = accent
        border = EmptyBorder(6, 8, 6, 8)
    }
    val title = label(name, 13f, true, muted)
    val head = row(badge, title)
    return surfaceCard(null, null, arrayOf(head, Box.createVerticalStrut(10), value))
}

private fun surfaceCard(first: Color?, last: Color?, components: Array<out Component>): JPanel =
    BrandSurface(first, last, radius = 14f, shadow = true).apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = EmptyBorder(16, 18, 18, 18)
        components.forEach {
            add(it)
            if (it is JComponent) it.alignmentX = Component.LEFT_ALIGNMENT
        }
        alignmentX = Component.LEFT_ALIGNMENT
    }

internal fun framedScroll(content: JComponent): JPanel = BrandSurface(null, null, radius = 14f, shadow = true).apply {
    layout = BorderLayout()
    border = EmptyBorder(6, 6, 8, 6)
    add(scroll(content).apply { viewport.background = surface }, BorderLayout.CENTER)
}

internal fun JPanel.space(height: Int = 10) {
    add(Box.createVerticalStrut(height))
}

internal fun fields(vararg entries: Pair<String, JComponent>) = column().apply {
    entries.forEach { (text, control) ->
        add(label(text, 13f, true).apply { labelFor = control })
        space(4)
        control.alignmentX = Component.LEFT_ALIGNMENT
        control.maximumSize = Dimension(Int.MAX_VALUE, control.preferredSize.height)
        add(control)
        space()
    }
}

internal fun note(text: String) = JTextArea(text).apply {
    isOpaque = false
    isEditable = false
    isFocusable = false
    lineWrap = true
    wrapStyleWord = true
    foreground = muted
    font = UIManager.getFont("Label.font")
}

internal fun scroll(content: JComponent) = JScrollPane(content).apply {
    border = EmptyBorder(0, 0, 0, 0)
    verticalScrollBar.unitIncrement = 18
}

internal fun split(first: JComponent, second: JComponent, gap: Int = 14) = JPanel(GridLayout(1, 2, gap, 0)).apply {
    isOpaque = false
    add(first)
    add(second)
}

internal fun pageBody(vararg controls: JComponent): JPanel = PageBody().apply {
    isOpaque = false
    add(column().apply {
        controls.forEach {
            it.alignmentX = Component.LEFT_ALIGNMENT
            add(it)
            space(12)
        }
    }, BorderLayout.NORTH)
}


private class PageBody : JPanel(BorderLayout()), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = 18
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height.coerceAtLeast(18) else visibleRect.width.coerceAtLeast(18)
}

internal fun onChange(action: () -> Unit) = object : javax.swing.event.DocumentListener {
    override fun insertUpdate(event: javax.swing.event.DocumentEvent?) = action()
    override fun removeUpdate(event: javax.swing.event.DocumentEvent?) = action()
    override fun changedUpdate(event: javax.swing.event.DocumentEvent?) = action()
}

internal fun JTable.styleTable(name: String) {
    accessibleContext.accessibleName = name
    rowHeight = 40
    fillsViewportHeight = true
    setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
    showHorizontalLines = true
    showVerticalLines = false
    gridColor = line
    intercellSpacing = Dimension(0, 1)
    gridColor = line
    selectionBackground = accentPale
    selectionForeground = ink
    tableHeader.reorderingAllowed = false
    tableHeader.foreground = muted
}
