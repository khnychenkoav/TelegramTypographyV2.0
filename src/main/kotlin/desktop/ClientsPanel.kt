package com.azarin.typography.desktop

import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.productName
import java.awt.BorderLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*

internal class ClientsPanel(
    private val archive: ChatArchive,
    private val customers: CustomerRecords,
    private val book: () -> OrderBook?,
    private val registered: () -> Set<Long>,
    private val openChat: (Long) -> Unit
) : JPanel(BorderLayout(0, 10)) {
    private data class Profile(val summary: String, val notes: String)
    private val query = field().apply { putClientProperty("JTextField.placeholderText", "Имя, @username или ID") }
    private val list = JList<ChatClient>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val title = label("Выберите клиента", 17f, true)
    private val counter = label("", 13f, color = muted)
    private val summary = area("", 8).apply { isEditable = false }
    private val notes = area("", 6).apply { accessibleContext.accessibleName = "Внутренние заметки клиента" }
    private val open = action("Открыть переписку") { list.selectedValue?.let { openChat(it.chatId) } }
    private val save = action("Сохранить заметки", true, ::saveNotes)
    private val status = label("Заметки видны в панели и в приёмной.", 13f, color = muted)
    private val drafts = mutableMapOf<Long, String>()
    private val date = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())
    private var loaded = emptyList<ChatClient>()
    private var revision = -1L
    private var loading = false
    private var selecting = false
    private var active: Long? = null
    private var ready = false
    private var selection = 0

    init {
        isOpaque = false
        val directory = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            add(query, BorderLayout.NORTH)
            add(framedScroll(list))
            add(counter, BorderLayout.SOUTH)
        }
        val right = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            add(title, BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, framedScroll(summary),
                JPanel(BorderLayout(0, 5)).apply {
                    isOpaque = false
                    add(label("Внутренние заметки", 14f, true), BorderLayout.NORTH)
                    add(framedScroll(notes))
                }).apply { resizeWeight = 0.53; dividerLocation = 225 }, BorderLayout.CENTER)
            add(row(open, save, status), BorderLayout.SOUTH)
        }
        add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, directory, right).apply {
            resizeWeight = 0.24
            dividerLocation = 240
        })
        query.document.addDocumentListener(onChange(::filter))
        list.addListSelectionListener { if (!selecting && !it.valueIsAdjusting) selectClient() }
        selectClient()
    }

    fun refresh() {
        if (loading) return
        loading = true
        val previous = revision
        object : SwingWorker<Pair<Long, List<ChatClient>>?, Unit>() {
            override fun doInBackground(): Pair<Long, List<ChatClient>>? {
                val current = archive.dataVersion()
                if (previous == current) return null
                val clients = archive.clients()
                val known = clients.mapTo(mutableSetOf(), ChatClient::chatId)
                val historic = registered().filter { it > 0 && it !in known }.sorted()
                    .map { archive.profile(it) ?: ChatClient(it, "") }
                return current to (clients + historic)
            }

            override fun done() {
                loading = false
                val result = runCatching { get() }.getOrNull() ?: return
                revision = result.first
                loaded = result.second
                filter()
                if (ready) list.selectedValue?.let { loadProfile(it, false) }
            }
        }.execute()
    }

    private fun filter() {
        val retained = list.selectedValue?.chatId
        val term = query.text.trim().removePrefix("@")
        val filtered = loaded.filter {
            it.toString().contains(term, true) || it.chatId.toString().contains(term) || it.name.contains(term, true)
        }
        selecting = true
        list.setListData(filtered.toTypedArray())
        val index = filtered.indexOfFirst { it.chatId == retained }
        if (index >= 0) list.selectedIndex = index
        selecting = false
        if (list.selectedValue?.chatId != active) selectClient()
        counter.text = "Клиенты ${filtered.size} из ${loaded.size}"
    }

    private fun selectClient() {
        active?.takeIf { ready }?.let { drafts[it] = notes.text }
        val client = list.selectedValue
        active = client?.chatId
        ready = false
        notes.text = ""
        notes.isEditable = false
        open.isEnabled = client != null
        save.isEnabled = false
        title.text = client?.toString() ?: "Выберите клиента"
        status.text = "Заметки видны в панели и в приёмной."
        summary.text = if (client == null) "Выберите клиента слева." else "Открываю историю…"
        if (client != null) loadProfile(client, true) else selection++
    }

    private fun loadProfile(client: ChatClient, fillNotes: Boolean) {
        val request = ++selection
        object : SwingWorker<Profile, Unit>() {
            override fun doInBackground(): Profile {
                val book = book()
                val orders = book?.clientOrders(client.chatId).orEmpty()
                val history = archive.read(client.chatId, 20).first
                val contact = orders.firstNotNullOfOrNull { it.contact }
                val report = buildString {
                    appendLine("Telegram ID ${client.chatId}" + (contact?.let { " · Контакт $it" } ?: ""))
                    history.lastOrNull()?.let { appendLine("Последняя активность ${date.format(Instant.ofEpochMilli(it.utc))}") }
                    appendLine("Заказы ${orders.size} · открыто ${orders.count { !it.status.closed }} · завершено ${orders.count { it.status.name == "COMPLETED" }}")
                    orders.take(5).forEach { appendLine("${it.code} · ${it.productName()} · ${it.status.label}") }
                    val excerpts = history.filter { it.author == ChatAuthor.CLIENT }.takeLast(3)
                    if (excerpts.isNotEmpty()) {
                        appendLine("\nПоследние темы")
                        excerpts.forEach { appendLine("• ${it.text.replace('\n', ' ').take(180)}") }
                    }
                    val case = book?.let { customers.openCase(it.scope, client.chatId) }
                    if (case != null) appendLine("\nЕсть открытое уточнение для команды.")
                }
                return Profile(report.trim(), if (fillNotes) customers.notes(client.chatId) else "")
            }

            override fun done() {
                if (request != selection || active != client.chatId) return
                val profile = runCatching { get() }.getOrNull() ?: run {
                    summary.text = "Не удалось открыть карточку клиента."
                    return
                }
                if (summary.text != profile.summary) {
                    summary.text = profile.summary
                    summary.caretPosition = 0
                }
                if (fillNotes) {
                    notes.text = drafts[client.chatId] ?: profile.notes
                    notes.isEditable = true
                    save.isEnabled = true
                    ready = true
                }
            }
        }.execute()
    }

    private fun saveNotes() {
        val chat = active ?: return
        val content = notes.text
        if (content.length > 8000) {
            status.text = "Сократите заметку до 8000 символов."
            return
        }
        save.isEnabled = false
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() = customers.saveNotes(chat, content)
            override fun done() {
                val success = runCatching { get() }.isSuccess
                if (success && drafts[chat] == content) drafts.remove(chat)
                if (active == chat) {
                    save.isEnabled = true
                    status.text = if (success) "Заметки сохранены." else "Не удалось сохранить заметки."
                }
            }
        }.execute()
    }
}
