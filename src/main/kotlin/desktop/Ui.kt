package org.example.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import javax.swing.*
import javax.swing.border.EmptyBorder

internal val ink = Color(0x172b32)
internal val muted = Color(0x53676d)
internal val accent = Color(0x006a55)
internal val paper = Color(0xf3f6f5)
internal val line = Color(0xdce6e3)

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

internal fun card(vararg components: Component): JPanel = column().apply {
    isOpaque = true
    background = Color.WHITE
    border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(line), EmptyBorder(16, 18, 16, 18))
    components.forEach {
        add(it)
        if (it is JComponent) it.alignmentX = Component.LEFT_ALIGNMENT
    }
    alignmentX = Component.LEFT_ALIGNMENT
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

internal fun pageBody(vararg controls: JComponent) = JPanel(BorderLayout()).apply {
    isOpaque = false
    add(column().apply {
        controls.forEach {
            it.alignmentX = Component.LEFT_ALIGNMENT
            add(it)
            space(12)
        }
    }, BorderLayout.NORTH)
}
