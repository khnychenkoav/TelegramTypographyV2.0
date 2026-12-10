package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal class ChatsPanel(
    private val archive: ChatArchive,
    private val canSend: () -> Boolean,
    private val openFiles: (JComponent, Long) -> Unit,
    private val send: (Long, String) -> Unit,
    private val clearContext: ((Long) -> Unit)? = null,
    private val quickReplies: () -> List<String> = { emptyList() }
) : JPanel(BorderLayout(0, 10)) {
    private val list = JList<ChatClient>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        fixedCellHeight = 42
        accessibleContext.accessibleName = "Клиенты Telegram"
    }
    private val query = field().apply {
        putClientProperty("JTextField.placeholderText", "Имя, @username или ID")
        putClientProperty("JTextField.showClearButton", true)
    }
    private val history = JTextPane().apply {
        isEditable = false
        border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
    }
    private val title = label("Диалог", 18f, true)
    private val files = action("Вложения") { list.selectedValue?.let { openFiles(this, it.chatId) } }
    private val copyDialog = action("Копировать") {
        val text = history.text
        if (text.isNotBlank()) {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
            feedback.text = "Переписка скопирована в буфер обмена."
        }
    }
    private val resetContext = action("Очистить контекст") {
        val selected = list.selectedValue ?: return@action
        val ok = JOptionPane.showConfirmDialog(
            this,
            "Очистить контекст диалога с клиентом ${selected.name.ifBlank { selected.chatId.toString() }}?",
            "Очистить контекст",
            JOptionPane.YES_NO_OPTION
        )
        if (ok == JOptionPane.YES_OPTION) {
            clearContext?.invoke(selected.chatId)
            feedback.text = "Контекст клиента очищен."
        }
    }.apply { isVisible = clearContext != null }
    private val composer = area("", 3).apply { accessibleContext.accessibleName = "Ответ клиенту" }
    private val quickReplyBox = JComboBox<String>().apply {
        preferredSize = Dimension(240, 32)
        toolTipText = "Вставить шаблон быстрого ответа"
    }
    private var updatingQuickReplies = false
    private val feedback = label("Выберите клиента, чтобы ответить.", 13f, color = muted)
    private val sendButton = action("Отправить", true) { sendReply() }
    private val drafts = mutableMapOf<Long, String>()
    private var composeFor: Long? = null
    private var requestedChat: Long? = null
    private val openedFromOrders = linkedMapOf<Long, ChatClient>()
    private var sending = false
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
                bindComposer()
            }
        }
        query.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = filter()
            override fun removeUpdate(e: DocumentEvent?) = filter()
            override fun changedUpdate(e: DocumentEvent?) = filter()
        })
        val left = JPanel(BorderLayout(0, 10)).apply {
            add(query, BorderLayout.NORTH)
            add(framedScroll(list), BorderLayout.CENTER)
            preferredSize = Dimension(245, 390)
        }
        val right = JPanel(BorderLayout(0, 10)).apply {
            isOpaque = false
            add(row(title, files, copyDialog, resetContext), BorderLayout.NORTH)
            add(framedScroll(history), BorderLayout.CENTER)
            add(JPanel(BorderLayout(0, 7)).apply {
                isOpaque = false
                add(row(more), BorderLayout.NORTH)
                add(framedScroll(composer), BorderLayout.CENTER)
                add(row(sendButton, quickReplyBox, feedback), BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }
        quickReplyBox.addActionListener {
            if (updatingQuickReplies) return@addActionListener
            val idx = quickReplyBox.selectedIndex
            if (idx > 0) {
                val items = quickReplies().filter(String::isNotBlank)
                val chosen = items.getOrNull(idx - 1)
                if (chosen != null) {
                    composer.text = if (composer.text.isBlank()) chosen else "${composer.text.trimEnd()}\n$chosen"
                    composer.requestFocusInWindow()
                }
                updatingQuickReplies = true
                quickReplyBox.selectedIndex = 0
                updatingQuickReplies = false
            }
        }
        reloadQuickReplies()
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right).apply {
            dividerLocation = 245
            border = BorderFactory.createEmptyBorder()
        }, BorderLayout.CENTER)
        composer.document.addDocumentListener(onChange { refreshComposer() })
        composer.inputMap.put(KeyStroke.getKeyStroke("control ENTER"), "sendChatReply")
        composer.actionMap.put("sendChatReply", object : AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent?) = sendReply()
        })
        refreshComposer()
    }

    fun openChat(id: Long) {
        reloadQuickReplies()
        requestedChat = id
        if (loaded.none { it.chatId == id }) openedFromOrders[id] = archive.profile(id) ?: ChatClient(id, "Клиент $id")
        query.text = ""
        filter()
        refresh()
    }

    fun refresh() {
        refreshComposer()
        if (loadingList) return
        loadingList = true
        object : SwingWorker<Pair<Long, List<ChatClient>>?, Unit>() {
            private val seen = revision
            override fun doInBackground(): Pair<Long, List<ChatClient>>? {
                val latest = archive.dataVersion()
                return if (latest == seen) null else latest to archive.clients()
            }
            override fun done() {
                loadingList = false
                val (latest, result) = runCatching { get() }.getOrNull() ?: return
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
        val target = requestedChat ?: selected
        val value = query.text.trim().removePrefix("@")
        val filtered = (loaded + openedFromOrders.values).distinctBy(ChatClient::chatId).filter {
            it.name.contains(value, true) || it.preferredName?.contains(value, true) == true || it.username.contains(value, true) || it.chatId.toString().contains(value)
        }
        updatingList = true
        list.setListData(filtered.toTypedArray())
        val matching = filtered.indexOfFirst { it.chatId == target }
        if (matching >= 0 && requestedChat == target) requestedChat = null
        if (matching >= 0) list.selectedIndex = matching else if (filtered.isNotEmpty()) list.selectedIndex = 0
        updatingList = false
        bindComposer()
        if (selected != list.selectedValue?.chatId) {
            limit = 200
            refreshHistory(true)
        }
    }

    private fun bindComposer() {
        val chatId = list.selectedValue?.chatId
        if (composeFor != chatId) {
            composeFor?.let { drafts[it] = composer.text }
            composeFor = chatId
            composer.text = drafts[chatId].orEmpty()
            feedback.text = when {
                chatId == null -> "Выберите клиента, чтобы ответить."
                !canSend() -> "Запустите бота, чтобы отправлять сообщения."
                else -> "Ctrl+Enter — отправить"
            }
        }
        refreshComposer()
    }

    private fun refreshComposer() {
        composer.isEnabled = composeFor != null && !sending
        sendButton.isEnabled = composeFor != null && canSend() && !sending && composer.text.isNotBlank()
        if (!sending && composeFor != null && !canSend()) feedback.text = "Запустите бота, чтобы отправлять сообщения."
        else if (canSend() && feedback.text.startsWith("Запустите бота")) feedback.text = "Ctrl+Enter — отправить"
    }

    private fun sendReply() {
        val chatId = composeFor ?: return
        val body = composer.text.trim()
        if (!canSend() || sending || body.isBlank()) return
        sending = true
        feedback.text = "Отправляю…"
        refreshComposer()
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() = send(chatId, body)
            override fun done() {
                sending = false
                val result = runCatching { get() }
                if (result.isSuccess) {
                    drafts.remove(chatId)
                    if (composeFor == chatId) composer.text = ""
                    feedback.text = "Сообщение отправлено."
                    refresh()
                } else {
                    feedback.text = result.exceptionOrNull()?.cause?.message ?: "Не удалось отправить сообщение."
                }
                feedback.toolTipText = feedback.text
                refreshComposer()
            }
        }.execute()
    }

    fun reloadQuickReplies() {
        updatingQuickReplies = true
        quickReplyBox.removeAllItems()
        quickReplyBox.addItem("⚡ Быстрый ответ…")
        quickReplies().filter(String::isNotBlank).forEach { tpl ->
            quickReplyBox.addItem(if (tpl.length > 44) tpl.take(44) + "…" else tpl)
        }
        quickReplyBox.selectedIndex = 0
        quickReplyBox.isVisible = quickReplyBox.itemCount > 1
        updatingQuickReplies = false
    }

    private fun refreshHistory(goToEnd: Boolean) {
        val selection = list.selectedValue
        files.isEnabled = selection != null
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
                val document = DefaultStyledDocument()
                data.first.forEach { message ->
                    val header = SimpleAttributeSet().apply {
                        StyleConstants.setBold(this, true)
                        StyleConstants.setForeground(this, when (message.author) {
                            ChatAuthor.OPERATOR -> accent
                            ChatAuthor.CLIENT -> java.awt.Color(0x28567a)
                            ChatAuthor.BOT -> muted
                        })
                    }
                    val meta = "${time.format(Instant.ofEpochMilli(message.utc))} · ${(message.managerName ?: message.author.label)}\n"
                    document.insertString(document.length, meta, header)
                    document.insertString(document.length, "${message.text}\n\n", null)
                }
                history.styledDocument = document
                history.caretPosition = if (goToEnd) history.document.length else 0
                more.isEnabled = data.second
            }
        }.execute()
    }
}
