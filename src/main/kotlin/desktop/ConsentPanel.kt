package com.azarin.typography.desktop

import com.azarin.typography.bot.ConsentReceipt
import com.azarin.typography.bot.ConsentTerms
import com.azarin.typography.bot.PrivacyConsent
import java.awt.BorderLayout
import java.awt.Dimension
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.table.DefaultTableModel

internal class ConsentPanel(
    directory: Path, database: LocalDatabase, private val advertising: Boolean = false, private val botScope: () -> String?
) : JPanel(BorderLayout(0, 10)) {
    private val version = field()
    private val policy = field()
    private val document = field()
    private val body = area(lines = 5)
    private val notice = note("Сначала настройте подключение Telegram.")
    private val rows = object : DefaultTableModel(arrayOf<Any>("Telegram ID", "Принято (местное время)", "Редакция", "Статус"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JTable(rows).apply { styleTable("Журнал согласий") }
    private var displayedScope: String? = null
    private var visibleReceipts = emptyList<Pair<Long, ConsentReceipt>>()
    private var gate: PrivacyConsent? = null
    private var before = Long.MAX_VALUE
    private val back = ArrayDeque<Long>()
    private val clockFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss z").withZone(ZoneId.systemDefault())
    private val saveButton = action("Сохранить документы", true) { safe { save() } }
    private val renewButton = action("Запросить согласие заново у всех") { safe { renew() } }
    private val presetButton = action("Подставить шаблон и PDF") { safe { applyDefaults() } }
    private val olderButton = action("Более ранние") { safe {
        before = visibleReceipts.lastOrNull()?.first?.also { back.addLast(before) } ?: return@safe
        showReceipts()
    } }
    private val newerButton = action("Более новые") { safe {
        before = back.removeLastOrNull() ?: return@safe
        showReceipts()
    } }

    private val refreshContext: () -> Unit

    init {
        isOpaque = false
        add(JTabbedPane().apply {
            val docs = pageBody(
                card(note(if (advertising) "Подписка необязательна. Укажите отдельный опубликованный текст согласия на рекламу."
                    else "Текст из этого поля бот покажет перед обработкой заявки. Проверьте текст и публичные ссылки перед запуском."),
                    fields("Редакция текста" to version,
                        "Ссылка на политику (HTTPS)" to policy,
                        (if (advertising) "Ссылка на согласие на рекламу (HTTPS, обязательно)" else "Ссылка на согласие (HTTPS, необязательно)") to document,
                        "Текст отдельного согласия" to scroll(body))),
                row(saveButton, renewButton, presetButton), notice
            ).apply {
                border = BorderFactory.createEmptyBorder(10, 8, 6, 8)
            }
            addTab("Документы", scroll(docs).apply {
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
                viewport.isOpaque = false
                isOpaque = false
            })
            addTab("Журнал согласий", JPanel(BorderLayout(0, 8)).apply {
                add(note("История хранится на этом компьютере. Telegram ID идентифицирует клиента. Выберите строку, чтобы увидеть сохранённый текст и ссылки."), BorderLayout.NORTH)
                add(scroll(table), BorderLayout.CENTER)
                add(row(action("Обновить") { safe { firstPage() } }, newerButton, olderButton,
                    action("Детали записи") { showReceipt() }), BorderLayout.SOUTH)
            })
            addChangeListener { safe { if (selectedIndex == 1) firstPage() } }
        }, BorderLayout.CENTER)
        refreshContext = {
            val scope = botScope()
            if (scope != displayedScope || gate == null) {
                val next = scope?.let { PrivacyConsent(database, if (advertising) PrivacyConsent.advertisingScope(it) else it,
                    if (advertising) null else ConsentTerms.read(directory, it), advertising = advertising) }
                val current = next?.currentTerms()
                displayedScope = scope
                gate = next
                version.text = current?.version ?: "1"
                policy.text = current?.policyUrl ?: ConsentTerms.DEFAULT_POLICY_URL
                document.text = current?.consentUrl ?: if (advertising) ConsentTerms.DEFAULT_ADS_CONSENT_URL else ConsentTerms.DEFAULT_PDN_CONSENT_URL
                body.text = current?.consentText ?: if (advertising) ConsentTerms.advertisingTemplate else ConsentTerms.template
                body.caretPosition = 0
                saveButton.isEnabled = next != null
                renewButton.isEnabled = current != null
                presetButton.isEnabled = next != null
                notice.text = when {
                    next == null -> "Сначала настройте подключение Telegram."
                    current == null -> if (advertising) "До настройки рекламы бот не предлагает подписку и не рассылает рекламу."
                        else "Документы не сохранены. До настройки бот не принимает обращения."
                    else -> "Документы настроены для Telegram-бота $scope. Изменения вступают в силу без перезапуска."
                }
                firstPage()
            } else showReceipts()
        }
        saveButton.isEnabled = false
        renewButton.isEnabled = false
        presetButton.isEnabled = false
        olderButton.isEnabled = false
        newerButton.isEnabled = false
    }

    private fun applyDefaults() {
        policy.text = ConsentTerms.DEFAULT_POLICY_URL
        document.text = if (advertising) ConsentTerms.DEFAULT_ADS_CONSENT_URL else ConsentTerms.DEFAULT_PDN_CONSENT_URL
        body.text = if (advertising) ConsentTerms.advertisingTemplate else ConsentTerms.template
        body.caretPosition = 0
        notice.text = "Подставлены актуальные шаблоны и ссылки на PDF. Нажмите «Сохранить документы»."
    }

    fun refresh() = safe { refreshContext() }

    private fun save() {
        val active = gate ?: return
        val next = ConsentTerms(version.text.trim(), policy.text.trim(), body.text.trim(), document.text.trim().ifBlank { null })
        require(!advertising || next.consentUrl != null) { "Укажите отдельную публичную ссылку на согласие на рекламу." }
        val current = active.currentTerms()
        if (current == next) {
            notice.text = "Изменений нет. Действующие согласия сохранены."
            return
        }
        if (!confirm("Сохранить документы?", if (advertising)
            "Рекламное согласие останется отдельным и необязательным. Изменение его условий отключит старые подписки; историю не удаляем."
            else if (current == null)
                "Проверьте реквизиты и убедитесь, что ссылки открываются без входа. После сохранения бот начнёт показывать это согласие."
            else "Ссылки или текст изменятся сразу. При следующем обращении клиенты увидят запрос согласия заново. История сохранится.")) return
        active.saveTerms(next)
        renewButton.isEnabled = true
        firstPage()
        notice.text = "Документы сохранены. Бот уже использует новые настройки."
    }

    private fun renew() {
        val active = gate ?: return
        if (!confirm("Запросить согласие заново у всех?",
                if (advertising) "Все подписки на рекламу перестанут действовать. Текст и история сохранятся; старые подписчики не получат рассылку."
                else "Сохранятся текст, ссылки, прежние записи согласий и заказы. При следующем обращении бот попросит каждого клиента подтвердить согласие заново. Рассылки не будет.")) return
        active.renewForAll()
        firstPage()
        notice.text = "Готово. При следующем обращении бот заново запросит согласие."
    }

    private fun confirm(title: String, description: String) =
        JOptionPane.showOptionDialog(this, description, title, JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
            null, arrayOf("Подтвердить", "Отмена"), "Отмена") == 0

    private fun firstPage() {
        before = Long.MAX_VALUE
        back.clear()
        showReceipts()
    }

    private fun showReceipts() {
        val page = gate?.receipts(before, 101).orEmpty()
        visibleReceipts = page.take(100)
        rows.rowCount = 0
        for ((_, receipt) in visibleReceipts) rows.addRow(arrayOf(receipt.user, time(receipt.time), receipt.version,
            if (receipt.active) "Действует" else "Не действует"))
        olderButton.isEnabled = page.size > 100
        newerButton.isEnabled = back.isNotEmpty()
    }

    private fun time(value: String) = runCatching { clockFormat.format(Instant.parse(value)) }.getOrDefault(value)

    private fun showReceipt() {
        val receipt = visibleReceipts.getOrNull(table.selectedRow)?.second ?: return
        val text = buildString {
            appendLine("Telegram ID: ${receipt.user}")
            appendLine("Дата: ${time(receipt.time)}")
            appendLine()
            receipt.prompt?.takeUnless { it == receipt.text }?.let {
                appendLine("Сообщение при подтверждении: $it")
                appendLine()
            }
            appendLine(receipt.text)
            appendLine()
            appendLine("Политика: ${receipt.policyUrl}")
            receipt.consentUrl?.let { appendLine("Документ согласия: $it") }
        }
        JOptionPane.showMessageDialog(this, scroll(area(text, 13).apply {
            isEditable = false
            caretPosition = 0
        }).apply { preferredSize = Dimension(580, 280) }, "Запись о согласии", JOptionPane.INFORMATION_MESSAGE)
    }

    private fun safe(work: () -> Unit) {
        try {
            work()
        } catch (e: IllegalArgumentException) {
            JOptionPane.showMessageDialog(this, e.message, "Согласия", JOptionPane.WARNING_MESSAGE)
        } catch (_: Exception) {
            JOptionPane.showMessageDialog(this, "Не удалось открыть или изменить локальный журнал согласий. Повторите попытку.",
                "Согласия", JOptionPane.ERROR_MESSAGE)
        }
    }
}
