package org.example.desktop

import com.formdev.flatlaf.FlatLightLaf
import kotlinx.coroutines.runBlocking
import org.example.bot.TypographyBot
import org.example.services.HttpModelService
import org.slf4j.LoggerFactory
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Font
import java.awt.GridLayout
import java.awt.Insets
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutionException
import javax.swing.*
import javax.swing.border.EmptyBorder

internal class DesktopWindow(private val files: AppFiles) {
    init {
        FlatLightLaf.setup()
        UIManager.put("defaultFont", Font("Segoe UI", Font.PLAIN, 14))
        UIManager.put("Component.arc", 12)
        UIManager.put("Component.focusColor", Color(0xe8792c))
        UIManager.put("Component.accentColor", accent)
        UIManager.put("Button.default.background", accent)
        UIManager.put("Button.default.foreground", Color.WHITE)
        UIManager.put("Table.selectionBackground", accentPale)
        UIManager.put("TabbedPane.underlineColor", accent)
        UIManager.put("Button.arc", 10)
        UIManager.put("TextComponent.arc", 8)
        UIManager.put("Button.margin", Insets(7, 13, 7, 13))
    }

    private val saved = files.readSettings()
    private val catalogFile = files.directory.resolve("prices.json")
    private val runtime = BotRuntime(files.directory)
    private val frame = JFrame("Панель типографии")
    private val cardLayout = CardLayout()
    private val pages = JPanel(cardLayout)
    private val status = label("Бот остановлен", 14f, true)
    private val feedback = label("Настройки хранятся на этом компьютере.", 13f, color = muted)
    private val sections = ButtonGroup()
    private val navigationButtons = linkedMapOf<String, JToggleButton>()
    private var activePage = ""
    private var busy = false
    private var applying = false
    private var closing = false
    private var operation: SwingWorker<*, *>? = null
    private var savingMetrics = false
    private var firstTick = 0

    private val token = JPasswordField(saved.token, 31)
    private val operator = field(saved.operatorChat.takeUnless { it == 0L }?.toString().orEmpty())
    private var verifiedBot: String? = null
    private val detected = label("Жду команду /chatid в Telegram.", 13f, color = muted)
    private val useDetected = action("Подставить ID") {
        runtime.detectedChat?.let { operator.text = it.id.toString() }
    }.apply { isEnabled = false }
    private val openBot = action("Открыть бота в Telegram") {
        val username = verifiedBot ?: runtime.username
        if (username != null && username.matches(Regex("@[A-Za-z0-9_]+"))) {
            runCatching { Desktop.getDesktop().browse(java.net.URI.create("https://t.me/${username.drop(1)}")) }
                .onFailure { status("Найдите $username в Telegram.") }
        }
    }.apply { isEnabled = false }
    private val shop = field(saved.shop)
    private val greeting = area(saved.greeting)
    private val contacts = area(saved.information, 4)
    private val requirements = area(saved.fileRequirements, 4)
    private val instructions = area(saved.instructions, 4)
    private val originalFaqs = JCheckBox("Включить встроенные ответы типографии «Азарин»", saved.originalFaqs)
    private val initialCatalog = PriceCatalog.load(catalogFile)
    private val prices = PriceEditor(initialCatalog)
    private val chats = ChatsPanel(runtime.chats, { runtime.startedAt != null }, runtime::sendPanelReply)
    private val journal = JournalPanel(runtime.journal, ::status)
    private val orders = OrdersPanel({ runtime.panelOrders(saved.token) }) { chat ->
        navigationButtons["Диалоги"]?.doClick(0)
        chats.openChat(chat)
    }
    private val flows = FlowEditor(saved.flows)
    private val faqs = FaqEditor(saved.faqs, flows::value)
    private val faqPage = JPanel(BorderLayout(0, 12)).apply {
        isOpaque = false
        add(row(originalFaqs), BorderLayout.NORTH)
        add(faqs, BorderLayout.CENTER)
    }
    private val fast = ModelEditor("Быстрая модель", saved.fast, test = ::testModel)
    private val smart = ModelEditor("Экспертная модель", saved.smart, test = ::testModel)
    private val images = ModelEditor("Генератор изображений", saved.image, imageProviders, "Проверить генерацию", ::testImage)
    private val live = label("Подключите Telegram, чтобы начать.", 15f)
    private val users = label("0", 25f, true)
    private val values = Metric.entries.associateWith { label("0", 17f, true) }
    private val queue = label("0", 17f, true)
    private val average = label("—", 17f, true)
    private val saveButton = action("Сохранить") { save() }
    private val startButton = action("Запустить бота", true) { start() }
    private val stopButton = action("Остановить") {
        background("Останавливаю бота…", "Бот остановлен.") { runtime.stop() }
    }
    private val timer = Timer(1000) { refreshStatus() }

    fun show() {
        DesktopWindow::class.java.getResource("/img/slon.png")?.let { frame.iconImage = ImageIcon(it).image }
        frame.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        frame.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(event: WindowEvent?) {
                requestClose()
            }
        })
        frame.contentPane = JPanel(BorderLayout()).apply {
            background = paper
            add(navigation(), BorderLayout.WEST)
            add(JPanel(BorderLayout()).apply {
                background = paper
                add(top(), BorderLayout.NORTH)
                add(pages.apply { isOpaque = false }, BorderLayout.CENTER)
                add(bottom(), BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
        }
        frame.minimumSize = Dimension(1000, 670)
        frame.setSize(1320, 830)
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        runtime.journal.info("Панель", "Панель открыта. Версия ${BuildInfo.version}.")
        refreshStatus()
        if (runtime.metrics.lastIssue.isNotEmpty()) {
            status(runtime.metrics.lastIssue)
            runtime.journal.warning("Метрики", runtime.metrics.lastIssue)
        }
        timer.start()
    }

    private fun requestClose() {
        if (closing) return
        if (runtime.startedAt != null && JOptionPane.showOptionDialog(frame,
                "Бот остановится и перестанет принимать заявки.", "Закрыть панель?",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
                arrayOf("Закрыть и остановить бота", "Оставить открытой"), "Оставить открытой") != 0) return

        closing = true
        timer.stop()
        operation?.cancel(true)
        frame.dispose()

        val cleanup = Thread.ofVirtual().name("typography-cleanup").start {
            runCatching { runtime.stop() }.onFailure {
                LoggerFactory.getLogger(DesktopWindow::class.java).warn("Не удалось завершить сохранение при выходе.", it)
            }
        }
        Thread.ofPlatform().name("typography-exit").daemon(false).start {
            cleanup.join(Duration.ofSeconds(3))
            System.exit(0)
        }
    }

    private fun navigation(): JPanel {
        val nav = column().apply {
            isOpaque = true
            background = Color.WHITE
            border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, line),
                EmptyBorder(18, 14, 14, 14))
            preferredSize = Dimension(198, 510)
            val elephant = JLabel().apply {
                DesktopWindow::class.java.getResource("/img/slon.png")?.let {
                    icon = ImageIcon(ImageIcon(it).image.getScaledInstance(54, 54, java.awt.Image.SCALE_SMOOTH))
                }
            }
            add(JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                maximumSize = Dimension(Int.MAX_VALUE, 60)
                add(elephant, BorderLayout.WEST)
                add(column().apply {
                    space(6)
                    add(label(saved.shop, 21f, true))
                    add(label("Панель типографии", 11.5f, color = muted))
                }, BorderLayout.CENTER)
            })
            space(20)
        }
        val entries = listOf(
            Page("Обзор", "Работа бота", "Состояние Telegram и показатели с первого запуска на этом компьютере.", overview()),
            Page("Telegram", "Подключение Telegram", "Проверьте токен, затем укажите чат, куда должны приходить заявки.", telegram()),
            Page("Модели", "Модели ИИ", "Короткие вопросы идут быстрой модели, сложные — экспертной. У каждой свой провайдер.", pageBody(split(fast.panel, smart.panel))),
            Page("Изображения", "Генерация изображений", "Подключите отдельную модель для кнопки «Придумать дизайн» в Telegram.",
                pageBody(images.panel, card(note("OpenAI и совместимый сервер должны поддерживать /images/generations с ответом b64_json. Для GigaChat выберите модель с генерацией изображений.")))),
            Page("Прайс", "Прайс-лист", "Изменяйте ставки калькулятора или добавляйте новые позиции со своей единицей расчёта.", prices),
            Page("Журнал", "Журнал событий", "Запуск, подключение Telegram, доставка и ошибки моделей. Отфильтруйте события по коду HTTP, источнику или номеру запроса.", journal),
            Page("Заказы", "Заказы Telegram", "Открытые, завершённые и отменённые заказы с ответственными и контактами.", orders),
            Page("Диалоги", "Переписка с клиентами", "Выберите клиента и отправьте ответ прямо из панели.", chats),
            Page("Автоответы", "Автоответы", "Сначала проверяются ваши ответы сверху вниз. Среди готовых ответов выбирается самый точный по фразе.", faqPage),
            Page("Сценарии", "Сценарии заявок", "Соберите вопросы по услуге. Клиент проверит ответы, а заявка уйдёт менеджеру.", flows),
            Page("Оформление", "Оформление бота", "Эти тексты видят клиенты в меню и в разделе «Контакты и макеты».", profile())
        )
        val order = listOf("Обзор", "Заказы", "Диалоги", "Прайс", "Автоответы", "Сценарии", "Telegram",
            "Модели", "Изображения", "Оформление", "Журнал")
        entries.sortedBy { order.indexOf(it.tab) }.forEach { entry ->
            val toggle = JToggleButton(entry.tab).apply {
                horizontalAlignment = SwingConstants.LEFT
                foreground = ink
                background = Color.WHITE
                isOpaque = true
                margin = Insets(8, 12, 8, 12)
                alignmentX = Component.LEFT_ALIGNMENT
                maximumSize = Dimension(Int.MAX_VALUE, 38)
                minimumSize = Dimension(148, 32)
                addItemListener {
                    background = if (isSelected) accentPale else Color.WHITE
                    foreground = if (isSelected) accent else ink
                    font = font.deriveFont(if (isSelected) Font.BOLD else Font.PLAIN)
                }
                addActionListener {
                    activePage = entry.tab
                    cardLayout.show(pages, entry.tab)
                    if (entry.tab == "Заказы") orders.refresh()
                }
            }
            sections.add(toggle)
            navigationButtons[entry.tab] = toggle
            nav.add(toggle)
            nav.space(4)
            pages.add(page(entry), entry.tab)
            if (entry.tab == if (saved.token.isBlank()) "Telegram" else "Обзор") toggle.doClick(0)
        }
        return nav
    }

    private data class Page(val tab: String, val title: String, val subtitle: String, val body: JComponent)

    private fun page(info: Page) = JPanel(BorderLayout(0, 17)).apply {
        background = paper
        border = EmptyBorder(18, 30, 12, 30)
        add(column().apply {
            add(label(info.title, 29f, true).apply { alignmentX = Component.LEFT_ALIGNMENT })
            space(5)
            add(note(info.subtitle).apply { alignmentX = Component.LEFT_ALIGNMENT })
        }, BorderLayout.NORTH)
        add(if (info.body === prices || info.body === flows || info.body === chats || info.body === journal || info.body === orders || info.body === faqPage) info.body else scroll(info.body).apply {
            viewport.background = paper
        }, BorderLayout.CENTER)
    }

    private fun top() = JPanel(BorderLayout()).apply {
        background = Color.WHITE
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, line),
            EmptyBorder(12, 30, 12, 22))
        add(status, BorderLayout.WEST)
        add(row(saveButton, stopButton, startButton), BorderLayout.EAST)
    }

    private fun bottom() = JPanel(BorderLayout()).apply {
        background = Color.WHITE
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, line),
            EmptyBorder(8, 30, 8, 18))
        add(feedback, BorderLayout.CENTER)
        add(row(label("Версия ${BuildInfo.version}", 13f, color = muted), action("Папка данных") {
            try {
                Desktop.getDesktop().open(files.directory.toFile())
            } catch (_: Exception) {
                status(files.directory.toString())
            }
        }), BorderLayout.EAST)
    }

    private fun overview(): JPanel {
        val highlights = JPanel(GridLayout(1, 4, 12, 0)).apply {
            isOpaque = false
            add(card(label("Пользователи"), Box.createVerticalStrut(8), users))
            listOf(Metric.MESSAGES, Metric.QUOTES, Metric.ORDERS).forEach {
                val value = values.getValue(it)
                value.font = value.font.deriveFont(25f)
                add(card(label(it.label), Box.createVerticalStrut(8), value))
            }
        }
        val list = JPanel(GridLayout(0, 2, 20, 10)).apply {
            isOpaque = false
            fun item(name: String, value: JLabel) = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                add(label(name), BorderLayout.CENTER)
                add(value, BorderLayout.EAST)
            }
            listOf(Metric.FAQ, Metric.CLICKS, Metric.OPERATOR, Metric.DELIVERY_ERRORS, Metric.FAST,
                Metric.SMART, Metric.AI_ERRORS).forEach { add(item(it.label, values.getValue(it))) }
            add(item("В очереди или обработке", queue))
            add(item("Средний ответ ИИ", average))
        }
        return pageBody(card(live), highlights, card(list))
    }

    private fun telegram() = pageBody(card(
        label("Доступ к боту", 19f, true), Box.createVerticalStrut(9),
        fields("Токен от @BotFather" to token),
        row(action("Проверить токен") {
            val value = String(token.password).trim()
            background("Проверяю токен…", "") {
                AppSettings(token = value).validateTelegram()
                TypographyBot.checkToken(value)
            }.whenDone { account ->
                verifiedBot = account
                refreshStatus()
                status("Токен подтверждён: $account")
                runtime.journal.info("Telegram", "Проверка токена прошла успешно.")
            }
        }, openBot),
        Box.createVerticalStrut(18),
        fields("ID чата менеджера" to operator),
        row(detected, useDetected),
        Box.createVerticalStrut(8),
        note("1. Проверьте токен и нажмите «Запустить бота». Пока оставьте ID пустым.\n\n" +
            "2. Для личной приёмной откройте бота по имени из проверки и отправьте /chatid. " +
            "Для общей приёмной создайте группу, добавьте именно этого бота и отправьте /chatid@ИмяВашегоБота. " +
            "После @ укажите username бота без пробелов. Боту нужны права отправлять сообщения.\n\n" +
            "3. Когда появится чат, нажмите «Подставить ID». Можно также скопировать число из ответа бота вместе с минусом. " +
            "Например, -1001234567890 для группы. Вставьте его выше, отправьте тест и нажмите «Применить и перезапустить».\n\n" +
            "Если бот молчит, проверьте, что панель показывает «Бот запущен», команда адресована вашему боту, " +
            "а другой экземпляр с этим токеном остановлен."),
        Box.createVerticalStrut(8),
        row(action("Отправить тест в чат менеджера") {
            val value = String(token.password).trim()
            val chat = check { chatId() } ?: return@action
            background("Отправляю тестовое сообщение…", "Тестовое сообщение доставлено.") {
                AppSettings(token = value).validateTelegram()
                TypographyBot.checkOperator(value, chat)
            }
        })
    ))

    private fun profile() = pageBody(card(fields("Название типографии" to shop, "Приветствие" to scroll(greeting),
        "Адреса, график и способы связи" to scroll(contacts), "Требования к макету" to scroll(requirements),
        "Дополнительные инструкции для моделей ИИ" to scroll(instructions))))

    private fun chatId(): Long {
        val content = operator.text.trim()
        return if (content.isEmpty()) 0L else requireNotNull(content.toLongOrNull()) { "В ID чата менеджера должно быть целое число." }
    }

    private fun settings() = AppSettings(telegramToken(String(token.password)) ?: String(token.password).trim(), chatId(), shop.text.trim(),
        greeting.text.trim(), contacts.text.trim(), requirements.text.trim(), instructions.text.trim(),
        fast.value(), smart.value(), faqs.value(), flows.value(), originalFaqs.isSelected, images.value()).also { it.validate() }

    private fun save() {
        val settings = check { settings() } ?: return
        val catalog = check { prices.value() } ?: return
        background("Сохраняю настройки…",
            if (runtime.startedAt == null) "Настройки сохранены." else "Настройки сохранены. Нажмите «Применить и перезапустить».") {
            catalog.save(catalogFile)
            files.writeSettings(settings)
        }
    }

    private fun start() {
        val settings = check { settings().also { it.validateTelegram() } } ?: return
        val catalog = check { prices.value() } ?: return
        if (runtime.startedAt != null && JOptionPane.showConfirmDialog(frame,
                "При применении настроек клиенты начнут незаконченные диалоги заново. Применить настройки?",
                "Перезапуск бота", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        applying = true
        background("Подключаюсь к Telegram…", "Настройки применены.") {
            runtime.start(settings, catalog)
            catalog.save(catalogFile)
            files.writeSettings(settings)
        }
    }

    private fun testModel(settings: ModelSettings) {
        background("Проверяю подключение к модели…", "Модель ответила на тестовый запрос.") {
            settings.validate()
            require(settings.provider != Provider.OFF) { "Выберите провайдера." }
            runBlocking { HttpModelService(settings) { runtime.journal.modelAttempt("Проверка модели", it) }.generateWithHistory("Ответь словом «Готово».", emptyList(), "Проверка связи.") }
        }
    }

    private fun testImage(settings: ModelSettings) {
        background("Проверяю генерацию. Платный провайдер может списать стоимость изображения…", "") {
            settings.validate()
            require(settings.provider != Provider.OFF) { "Выберите провайдера изображений." }
            val image = runBlocking { HttpModelService(settings) { runtime.journal.modelAttempt("Проверка изображений", it) }.generateImage("Минималистичный синий цветок на белом фоне.") }
                ?: error("Провайдер не вернул изображение. Проверьте возможности модели.")
            requireNotNull(javax.imageio.ImageIO.read(image.inputStream())) { "Получен неподдерживаемый формат изображения." }
        }.whenDone { bitmap ->
            status("Модель сгенерировала тестовое изображение.")
            runtime.journal.info("Изображения", "Тестовое изображение получено.")
            val scale = minOf(1.0, 360.0 / maxOf(bitmap.width, bitmap.height))
            val preview = bitmap.getScaledInstance((bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), java.awt.Image.SCALE_SMOOTH)
            JOptionPane.showMessageDialog(frame, JLabel(ImageIcon(preview)), "Проверка генерации", JOptionPane.PLAIN_MESSAGE)
        }
    }

    private fun refreshStatus() {
        chats.refresh()
        if (activePage == "Заказы") orders.refresh()
        if (activePage == "Журнал") journal.refresh()
        val started = runtime.startedAt
        val running = started != null
        openBot.isEnabled = (verifiedBot ?: runtime.username)?.startsWith('@') == true
        val chat = runtime.detectedChat
        useDetected.isEnabled = chat != null && !busy
        detected.text = when {
            chat != null -> "${chat.name.ifBlank { if (chat.type == "private") "Личный чат" else "Группа" }} · ID ${chat.id}"
            runtime.issue.isNotEmpty() -> runtime.issue
            else -> "Жду команду /chatid в Telegram."
        }
        detected.toolTipText = detected.text
        status.toolTipText = runtime.issue.takeIf(String::isNotEmpty)
        status.text = when {
            applying && busy -> "Подключение"
            !running -> "Бот остановлен"
            runtime.issue.isNotEmpty() -> "Сбой Bot API · ${runtime.username}"
            runtime.lastPollAt == null -> "Подключение Bot API · ${runtime.username}"
            else -> "Бот запущен · ${runtime.username}"
        }
        status.foreground = if (running && runtime.issue.isEmpty()) accent else ink
        startButton.text = if (running) "Применить и перезапустить" else "Запустить бота"
        startButton.isEnabled = !busy
        stopButton.isEnabled = running && !busy
        saveButton.isEnabled = !busy
        users.text = runtime.users.count().toString()
        values.forEach { (key, value) -> value.text = runtime.metrics[key].toString() }
        queue.text = runtime.metrics.pending.get().toString()
        val completed = runtime.metrics[Metric.FAST] + runtime.metrics[Metric.SMART]
        average.text = if (completed == 0L) "—" else "%.1f с".format(runtime.metrics[Metric.AI_TOTAL_MS] / completed / 1000.0)
        val time = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.systemDefault())
        live.text = when {
            !running -> "Заполните подключение Telegram и нажмите «Запустить бота»."
            runtime.issue.isNotEmpty() -> runtime.issue
            else -> {
                val minutes = Duration.between(started, Instant.now()).toMinutes()
                val update = runtime.lastUpdate?.let { time.format(it) } ?: "ожидается"
                "В работе ${minutes / 60} ч ${minutes % 60} мин    ·    Последнее обновление: $update"
            }
        }
        if (++firstTick % 15 == 0) flushMetrics()
    }

    private fun flushMetrics() {
        if (closing || savingMetrics) return
        savingMetrics = true
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() = runtime.flushData()

            override fun done() {
                savingMetrics = false
                if (!closing && !busy && runCatching { get() }.isFailure) status("Не удалось записать метрики.")
            }
        }.execute()
    }

    private fun status(text: String) {
        feedback.text = text
        feedback.toolTipText = text
    }

    private fun <T> check(work: () -> T): T? = try {
        work()
    } catch (error: IllegalArgumentException) {
        warn(frame, error.message.orEmpty())
        null
    }

    private fun <T> background(message: String, success: String, work: () -> T): UiResult<T> {
        val result = UiResult<T>()
        if (busy || closing) return result
        busy = true
        status(message)
        refreshStatus()
        val worker = object : SwingWorker<T, Unit>() {
            override fun doInBackground(): T = work()
            override fun done() {
                if (closing) return
                operation = null
                busy = false
                applying = false
                refreshStatus()
                try {
                    val value = get()
                    if (success.isNotEmpty()) {
                        status(success)
                        runtime.journal.info("Панель", success)
                    }
                    result.callback(value)
                } catch (failure: ExecutionException) {
                    val reason = when (val cause = failure.cause) {
                        is IllegalArgumentException, is IllegalStateException -> cause.message
                        is java.net.http.HttpTimeoutException -> "Сервис не ответил вовремя. Проверьте адрес и подключение."
                        is javax.net.ssl.SSLException -> "Ошибка TLS. Проверьте сертификат и адрес сервиса."
                        is java.net.ConnectException -> "Не удалось подключиться. Проверьте адрес и запущен ли сервер."
                        else -> "Операция завершилась ошибкой. Проверьте подключение и доступ к папке данных."
                    }.orEmpty()
                    runtime.journal.error("Панель", "$message ${diagnosticReason(failure.cause)}")
                    status(reason)
                    warn(frame, reason)
                }
            }
        }
        operation = worker
        worker.execute()
        return result
    }

    private class UiResult<T> {
        var callback: (T) -> Unit = {}
        fun whenDone(action: (T) -> Unit) { callback = action }
    }
}
