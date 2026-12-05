package org.example.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal class ChatsPanel(private val archive: ChatArchive) : JPanel(BorderLayout(0, 10)) {
    private val list = JList<ChatClient>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        accessibleContext.accessibleName = "Клиенты Telegram"
    }
    private val query = field().apply { putClientProperty("JTextField.placeholderText", "Имя, @username или ID") }
    private val history = area("").apply { isEditable = false }
    private val title = label("Диалог", 18f, true)
    private var loaded = emptyList<ChatClient>()
    private var revision = -1L
    private var ticket = 0
    private var limit = 200
    private var loadingList = false
    private var updatingList = false
    private val more = action("Показать более ранние сообщения") {
        limit += 200
        refreshHistory(false)
    }.apply { isEnabled = false }

    init {
        isOpaque = false
        history.accessibleContext.accessibleName = "Переписка с клиентом"
        list.addListSelectionListener {
            if (!it.valueIsAdjusting && !updatingList) {
                limit = 200
                refreshHistory(true)
            }
        }
        query.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = filter()
            override fun removeUpdate(e: DocumentEvent?) = filter()
            override fun changedUpdate(e: DocumentEvent?) = filter()
        })
        val left = JPanel(BorderLayout(0, 10)).apply {
            add(query, BorderLayout.NORTH)
            add(scroll(list), BorderLayout.CENTER)
            preferredSize = Dimension(245, 390)
        }
        val right = JPanel(BorderLayout(0, 10)).apply {
            add(title, BorderLayout.NORTH)
            add(scroll(history), BorderLayout.CENTER)
            add(row(more), BorderLayout.SOUTH)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply {
            dividerLocation = 245
            border = BorderFactory.createEmptyBorder()
        }, BorderLayout.CENTER)
    }

    fun refresh() {
        val latest = archive.revision.get()
        if (loadingList || revision == latest) return
        loadingList = true
        object : SwingWorker<List<ChatClient>, Unit>() {
            override fun doInBackground() = archive.clients()
            override fun done() {
                loadingList = false
                val result = runCatching { get() }.getOrElse { return }
                revision = latest
                loaded = result
                val selected = list.selectedValue?.chatId
                filter()
                if (selected == list.selectedValue?.chatId) refreshHistory(true)
            }
        }.execute()
    }

    private fun filter() {
        val selected = list.selectedValue?.chatId
        val value = query.text.trim().removePrefix("@")
        val filtered = loaded.filter {
            it.name.contains(value, true) || it.preferredName?.contains(value, true) == true || it.username.contains(value, true) || it.chatId.toString().contains(value)
        }
        updatingList = true
        list.setListData(filtered.toTypedArray())
        val matching = filtered.indexOfFirst { it.chatId == selected }
        if (matching >= 0) list.selectedIndex = matching else if (filtered.isNotEmpty()) list.selectedIndex = 0
        updatingList = false
        if (selected != list.selectedValue?.chatId) {
            limit = 200
            refreshHistory(true)
        }
    }

    private fun refreshHistory(goToEnd: Boolean) {
        val selection = list.selectedValue
        val load = ++ticket
        if (selection == null) {
            title.text = "Диалог"
            history.text = if (loaded.isEmpty()) "Здесь появятся диалоги после новых сообщений боту." else ""
            more.isEnabled = false
            return
        }
        title.text = "${selection}  ·  ID ${selection.chatId}"
        val size = limit
        object : SwingWorker<Pair<List<ChatMessage>, Boolean>, Unit>() {
            override fun doInBackground() = archive.read(selection.chatId, size)
            override fun done() {
                if (load != ticket) return
                val data = runCatching { get() }.getOrElse {
                    history.text = "Не удалось прочитать переписку."
                    return
                }
                val time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())
                history.text = data.first.joinToString("\n\n") {
                    "${time.format(Instant.ofEpochMilli(it.utc))} · ${it.author.label}\n${it.text}"
                }
                history.caretPosition = if (goToEnd) history.document.length else 0
                more.isEnabled = data.second
            }
        }.execute()
    }
}
