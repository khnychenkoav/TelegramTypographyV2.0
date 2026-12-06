package org.example.desktop

import java.awt.BorderLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*

internal class JournalPanel(private val journal: DiagnosticJournal, private val feedback: (String) -> Unit) :
    JPanel(BorderLayout(0, 12)) {
    private val time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault())
    private var revision = -1L
    private var entries = emptyList<JournalEntry>()
    private val filter = JComboBox(arrayOf("Все события", "Предупреждения и ошибки", "Только ошибки"))
    private val output = area("", 12).apply {
        isEditable = false
        accessibleContext.accessibleName = "Записи диагностического журнала"
    }
    private val copy = action("Копировать записи") {
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(output.text), null) }
            .onSuccess { feedback("Записи журнала скопированы.") }
            .onFailure { feedback("Буфер обмена недоступен. Выделите текст и попробуйте ещё раз.") }
    }

    init {
        isOpaque = false
        filter.accessibleContext.accessibleName = "Уровень событий"
        filter.addActionListener { render() }
        add(row(filter, copy), BorderLayout.NORTH)
        add(scroll(output), BorderLayout.CENTER)
        refresh()
    }

    fun refresh() {
        if (output.selectionStart != output.selectionEnd) return
        val (current, snapshot) = journal.changesSince(revision) ?: return
        revision = current
        entries = snapshot
        render()
    }

    private fun render() {
        val shown = when (filter.selectedIndex) {
            1 -> entries.filter { it.level != JournalLevel.INFO }
            2 -> entries.filter { it.level == JournalLevel.ERROR }
            else -> entries
        }
        val text = shown.asReversed().joinToString("\n") {
            "${time.format(Instant.ofEpochMilli(it.timestamp))}  ·  ${it.level.label}  ·  ${it.source}\n${it.detail}\n"
        }
        output.text = text.ifBlank { "Здесь появятся записи по выбранному фильтру." }
        output.caretPosition = 0
        copy.isEnabled = shown.isNotEmpty()
    }
}
