package com.azarin.typography.desktop

import com.formdev.flatlaf.FlatLightLaf
import kotlinx.coroutines.runBlocking
import com.azarin.typography.bot.TypographyBot
import com.azarin.typography.services.HttpModelService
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
    private val saved = files.readSettings()

    init {
        applyBranding(saved.branding)
        FlatLightLaf.setup()
        UIManager.put("defaultFont", Font("Segoe UI", Font.PLAIN, 14))
        UIManager.put("Component.arc", 15)
        UIManager.put("Component.focusWidth", 1)
        UIManager.put("Component.focusColor", Color(0xd88653))
        UIManager.put("Component.accentColor", accent)
        UIManager.put("Component.borderColor", line)
        UIManager.put("Button.background", Color.WHITE)
        UIManager.put("Button.default.background", accent)
        UIManager.put("Button.default.foreground", Color.WHITE)
        UIManager.put("Button.default.focusedBackground", Color(0x883813))
        UIManager.put("Button.default.hoverBackground", Color(0x7d3210))
        UIManager.put("Button.default.pressedBackground", Color(0x6f2b0d))
        UIManager.put("Button.default.borderColor", Color(0x7d3210))
        UIManager.put("Button.default.borderWidth", 1)
        UIManager.put("Table.selectionBackground", accentPale)
        UIManager.put("TableHeader.background", Color(0xfbf2ea))
        UIManager.put("TableHeader.height", 34)
        UIManager.put("TableHeader.cellMargins", Insets(3, 10, 3, 10))
        UIManager.put("TabbedPane.underlineColor", accent)
        UIManager.put("ScrollBar.thumb", Color(0xdac6b7))
        UIManager.put("Button.arc", 16)
        UIManager.put("TextComponent.arc", 14)
        UIManager.put("Button.margin", Insets(8, 14, 8, 14))
    }

    private val catalogFile = files.directory.resolve("prices.json")
    private val runtime = BotRuntime(files.directory)
    private val frame = JFrame(saved.branding.windowTitle.ifBlank { "Панель типографии" })
    private val cardLayout = CardLayout()
    private val pages = JPanel(cardLayout)
    private val status = label("Бот остановлен", 13f, true, muted).apply {
        icon = StateDot(8)
        iconTextGap = 9
    }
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
    private val localWorker = LocalWorker(files.directory, runtime.database)
    private var worker: WorkerPulse? = null
    private val attachments = AttachmentBrowser { file, destination ->
        runtime.fileDownloads.download(files.readSettings().token, file, destination)
    }
    private val chats = ChatsPanel(runtime.chats, { runtime.startedAt != null || worker?.started != null }, { parent, chat ->
        val scope = runtime.panelBook(files.readSettings().token)?.scope
        attachments.show(parent, scope?.let { runtime.attachments.recent(it, chat) }.orEmpty())
    }) { chat, body ->
        if (runtime.startedAt != null) runtime.sendPanelReply(chat, body) else localWorker.request(chat, body)
    }
    private val analytics = UsagePanel(runtime.usage, runtime.chats, { runtime.panelBook(String(token.password))?.scope }, { chat ->
        if (runtime.startedAt == null && localWorker.status() != null) localWorker.request(null, "clear-context:$chat")
        else runtime.clearPanelContext(String(token.password), chat)
    }, { chat -> runtime.resetPanelLimits(files.readSettings().token, chat) })
    private val funnelAnalytics = FunnelAnalyticsPanel({ runtime.panelBook(String(token.password)) }, runtime.chats, runtime.metrics)
    private val analyticsTabs = JTabbedPane().apply {
        addTab("Воронка и статистика", funnelAnalytics)
        addTab("Расход моделей", analytics)
        addChangeListener {
            if (selectedComponent == funnelAnalytics) funnelAnalytics.refresh() else analytics.refresh()
        }
    }
    private val journal = JournalPanel(runtime.journal, ::status)
    private val modelJournal = AiAuditPanel(runtime.aiAudit, runtime.chats) { runtime.panelBook(files.readSettings().token)?.scope }
    private val journals = JTabbedPane().apply {
        addTab("Диагностика", journal)
        addTab("Решения ИИ", modelJournal)
        addChangeListener { if (selectedComponent == modelJournal) modelJournal.refresh() }
    }
    private val orders = OrdersPanel(
        { runtime.panelBook(files.readSettings().token)?.let { it.scope to it.allOrders() } },
        attachments::show,
        { runtime.startedAt != null || worker?.started != null },
        { update ->
            if (runtime.startedAt != null) runtime.changePanelOrderStatus(update) else localWorker.changeOrderStatus(update)
        },
        ::status
    ) { chat ->
        navigationButtons["Диалоги"]?.doClick(0)
        chats.openChat(chat)
    }
    private val managers = ManagersPanel({ runtime.panelBook(String(token.password)) }, runtime.chats, runtime.customers) { chat ->
        navigationButtons["Диалоги"]?.doClick(0)
        chats.openChat(chat)
    }
    private val clients = ClientsPanel(runtime.chats, runtime.customers, { runtime.panelBook(String(token.password)) },
        runtime.users::getAllUserIds) { chat ->
        navigationButtons["Диалоги"]?.doClick(0)
        chats.openChat(chat)
    }
    private fun consentScope() = telegramToken(files.readSettings().token)?.substringBefore(':')
    private val dataConsent = ConsentPanel(files.directory, runtime.database, botScope = ::consentScope)
    private val advertisingConsent = ConsentPanel(files.directory, runtime.database, advertising = true, botScope = ::consentScope)
    private val consent = JTabbedPane().apply {
        addTab("Персональные данные", dataConsent)
        addTab("Реклама", advertisingConsent)
        addChangeListener { (selectedComponent as? ConsentPanel)?.refresh() }
    }
    private val flows = FlowEditor(saved.flows)
    private val faqs = FaqEditor(saved.faqs, flows::value)
    private val faqPage = JPanel(BorderLayout(0, 12)).apply {
        isOpaque = false
        add(row(originalFaqs), BorderLayout.NORTH)
        add(faqs, BorderLayout.CENTER)
    }
    private val modelLibrary = LocalModelLibrary(files.directory)
    private val cudaAddon = CudaAddon(files.directory)
    private val fast = ModelEditor("Быстрая модель", saved.fast, library = modelLibrary, test = ::testModel)
    private val smart = ModelEditor("Экспертная модель", saved.smart, library = modelLibrary, test = ::testModel)
    private val cloud = JCheckBox("Разрешить зарубежные облачные модели с локальной маскировкой", saved.allowCloudText)
    private val advertisingEnabled = JCheckBox("Разрешить рекламную рассылку из чата менеджеров", saved.advertisingEnabled)
    private val expertLimit = JSpinner(SpinnerNumberModel(saved.dailyExpertRequests, 0, 1000, 1))
    private val imageLimit = JSpinner(SpinnerNumberModel(saved.dailyImages, 0, 1000, 1))
    private val localFallback = JCheckBox("Автоматически переключаться на локальную модель при сбое", saved.fallbackToLocal)
    private val fallbackProfile = BundledModelSelector(saved.fallbackLocalProfile, modelLibrary).apply {
        setEnabled(localFallback.isSelected)
        localFallback.addActionListener { setEnabled(localFallback.isSelected) }
    }
    private val privacyPack = PrivacyModelPack(files.directory)
    private val privacyPackStatus = JLabel(if (privacyPack.hasFiles()) "Пакет защиты на диске (проверится при запуске)"
        else "Пакет защиты не установлен. Маскировка работает по встроенным правилам.")
    private val installPrivacyPack = action("Скачать пакет защиты · около 1,3 ГБ") {
        background("Скачиваю и проверяю пакет защиты…", "Пакет установлен. Примените настройки для дополнительной очистки.") {
            privacyPack.download()
            SwingUtilities.invokeLater { privacyPackStatus.text = "Пакет защиты установлен. Примените настройки." }
        }
    }
    private val importPrivacyPack = action("Установить из ZIP") {
        val chooser = JFileChooser()
        chooser.fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Пакет защиты ZIP", "zip")
        if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            val path = chooser.selectedFile.toPath()
            background("Проверяю пакет защиты…", "Пакет установлен. Примените настройки для дополнительной очистки.") {
                privacyPack.importZip(path)
                SwingUtilities.invokeLater { privacyPackStatus.text = "Пакет защиты установлен. Примените настройки." }
            }
        }
    }
    private val sandbox = AiSandboxPanel({ settings() }, { prices.value() }, modelLibrary)
    private val modelPage = JTabbedPane().apply {
        addTab("Роли и резерв", pageScroll(pageBody(
            split(fast.panel, smart.panel),
            card(row(cloud), note("GigaChat работает напрямую: получает историю, прайс и черновики без пакета защиты. Зарубежным моделям отправляется запрос с локально вырезанными именами, контактами и адресами."),
                row(privacyPackStatus), row(installPrivacyPack, importPrivacyPack),
                row(localFallback), fields("Локальная модель для резерва" to fallbackProfile.field,
                    "Сложных запросов на клиента в сутки" to expertLimit),
                note("Пакет защиты нужен только для зарубежного облака и необязателен. После исчерпания лимита бот перестаёт повышать роль консультации до экспертной."))
        )))
        addTab("Песочница ИИ", sandbox)
        addTab("Локальная библиотека", LocalModelLibraryPanel(modelLibrary, cudaAddon) {
            fast.refreshLocalModels()
            smart.refreshLocalModels()
            fallbackProfile.refresh()
        })
    }
    private val artworkEditor = ArtworkEditor(TelegramArtwork(files.directory), saved.telegramArtwork)
    private val branchesEditor = PickupBranchesEditor(saved.pickupBranches)
    private val brandingPanel = BrandingPanel(saved.branding, saved.citySlug)
    private val templatesPanel = TemplatesPanel(saved.tone, saved.reviewDelayMinutes, saved.abandonedQuoteReminderMinutes, saved.templates)
    private val images = ModelEditor("Генератор изображений", saved.image, imageProviders, "Проверить генерацию", test = ::testImage)
    private val overviewPanel = OverviewPanel()
    private val saveButton = action("Сохранить") { save() }
    private val startButton = action("Запустить бота", true) { start() }
    private val stopButton = action("Остановить") {
        background("Останавливаю бота…", "Бот остановлен.") {
            if (runtime.startedAt != null) runtime.stop() else localWorker.request(null, "stop")
        }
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
            add(BrandSurface(Color(0xfffcf8), Color(0xf8eee4), radius = 0f, edge = null).apply {
                layout = BorderLayout()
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
        files.secretReadIssue?.let {
            runtime.journal.warning("Настройки", it)
            status(it)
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
            runCatching { runtime.database.use { runtime.stop() } }.onFailure {
                LoggerFactory.getLogger(DesktopWindow::class.java).warn("Не удалось завершить сохранение при выходе.", it)
            }
        }
        Thread.ofPlatform().name("typography-exit").daemon(false).start {
            cleanup.join(Duration.ofSeconds(3))
            System.exit(0)
        }
    }

    private fun navigation(): JPanel {
        val nav = BrandSurface(Color.WHITE, Color(0xfff7f0), radius = 0f, edge = null).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, line),
                EmptyBorder(15, 13, 12, 13))
            preferredSize = Dimension(206, 548)
            val elephant = JLabel().apply {
                val customLogo = saved.branding.logoPath.takeIf { it.isNotBlank() }?.let { java.io.File(it) }?.takeIf { it.isFile }
                val img = if (customLogo != null) runCatching { javax.imageio.ImageIO.read(customLogo) }.getOrNull()
                    else DesktopWindow::class.java.getResource("/img/slon.png")?.let { ImageIcon(it).image }
                if (img != null) icon = ImageIcon(img.getScaledInstance(42, 42, java.awt.Image.SCALE_SMOOTH))
            }
            add(BrandSurface(Color.WHITE, Color(0xffead8), radius = 18f, edge = Color(0xf1dfd0)).apply {
                layout = BorderLayout(8, 0)
                alignmentX = Component.LEFT_ALIGNMENT
                border = EmptyBorder(8, 8, 8, 7)
                maximumSize = Dimension(Int.MAX_VALUE, 63)
                add(elephant, BorderLayout.WEST)
                add(column().apply {
                    space(3)
                    add(label(saved.shop, 20f, true).apply { toolTipText = saved.shop })
                    add(label(saved.branding.subtitle.ifBlank { "Панель типографии" }, 11.5f, color = muted))
                }, BorderLayout.CENTER)
            })
            space(13)
        }
        val entries = listOf(
            Page("Аналитика", "Воронка, статистика и расход", "Конверсия заявок, популярные изделия и расход токенов моделей.", analyticsTabs),
            Page("Обзор", "Работа бота", "Состояние Telegram и показатели с первого запуска на этом компьютере.", overviewPanel.panel),
            Page("Telegram", "Подключение Telegram", "Проверьте токен, затем укажите чат, куда должны приходить заявки.", telegram()),
            Page("Модели", "Модели ИИ", "Выберите модели для двух ролей и настройте, что делать при сбое облака.", modelPage),
            Page("Изображения", "Генерация изображений", "Подключите отдельную модель для кнопки «Придумать дизайн» в Telegram.",
                pageBody(images.panel, card(fields("Генераций на клиента в сутки" to imageLimit),
                    note("0 отключает генерации для клиентов. Модель получает творческий запрос; контакты и имена вырезаются локально.")))),
            Page("Прайс", "Прайс-лист", "Изменяйте ставки калькулятора или добавляйте новые позиции со своей единицей расчёта.", prices),
            Page("Согласия", "Согласия на обработку данных", "Документы для клиентов и локальный журнал подтверждений.", consent),
            Page("Журнал", "Журнал событий", "Диагностика подключения и доставки, запросы к моделям и действия ИИ по клиентам.", journals),
            Page("Заказы", "Заказы Telegram", "Открытые, завершённые и отменённые заказы с ответственными и контактами.", orders),
            Page("Менеджеры", "Статистика менеджеров", "Завершённые и отменённые заказы, открытые карточки и сообщения по каждому заказу.", managers),
            Page("Клиенты", "Клиенты типографии", "История обращений, заказы и внутренние заметки для команды.", clients),
            Page("Диалоги", "Переписка с клиентами", "Выберите клиента и отправьте ответ прямо из панели.", chats),
            Page("Автоответы", "Автоответы", "Сначала проверяются ваши ответы сверху вниз. Среди готовых ответов выбирается самый точный по фразе.", faqPage),
            Page("Сценарии", "Сценарии заявок", "Соберите вопросы по услуге. Клиент проверит ответы, а заявка уйдёт менеджеру.", flows),
            Page("Оформление", "Оформление бота", "Тексты и картинки, которые клиенты видят в Telegram.", profile())
        )
        val groups = listOf(
            "Работа" to linkedMapOf("Обзор" to BrandIcon.OVERVIEW, "Аналитика" to BrandIcon.JOURNAL, "Заказы" to BrandIcon.ORDERS,
                "Менеджеры" to BrandIcon.MANAGERS, "Клиенты" to BrandIcon.CLIENTS, "Диалоги" to BrandIcon.CHAT),
            "Каталог и тексты" to linkedMapOf("Прайс" to BrandIcon.PRICE, "Автоответы" to BrandIcon.FAQ,
                "Сценарии" to BrandIcon.FLOW, "Оформление" to BrandIcon.SHOP),
            "Подключения" to linkedMapOf("Telegram" to BrandIcon.TELEGRAM, "Модели" to BrandIcon.MODEL,
                "Изображения" to BrandIcon.IMAGE, "Согласия" to BrandIcon.CONSENT, "Журнал" to BrandIcon.JOURNAL)
        )
        val byTab = entries.associateBy(Page::tab)
        groups.forEach { (name, tabs) ->
            nav.add(label(name.uppercase(), 10f, true, muted).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                border = EmptyBorder(2, 11, 3, 0)
            })
            tabs.forEach { (name, icon) ->
                val entry = byTab.getValue(name)
                val toggle = BrandTab(entry.tab, icon).apply {
                    addActionListener {
                        activePage = entry.tab
                        cardLayout.show(pages, entry.tab)
                        if (entry.tab == "Заказы") orders.refresh()
                        if (entry.tab == "Менеджеры") managers.refresh()
                        if (entry.tab == "Аналитика") {
                            funnelAnalytics.refresh()
                            analytics.refresh()
                        }
                        if (entry.tab == "Клиенты") clients.refresh()
                        if (entry.tab == "Согласия") (consent.selectedComponent as? ConsentPanel)?.refresh()
                    }
                }
                sections.add(toggle)
                navigationButtons[entry.tab] = toggle
                nav.add(toggle)
                nav.space(2)
                pages.add(page(entry), entry.tab)
            }
            nav.space(8)
        }
        navigationButtons.getValue(if (saved.token.isBlank()) "Telegram" else "Обзор").doClick(0)
        return nav
    }

    private data class Page(val tab: String, val title: String, val subtitle: String, val body: JComponent)

    private fun page(info: Page) = JPanel(BorderLayout(0, 17)).apply {
        isOpaque = false
        border = EmptyBorder(18, 27, 12, 27)
        val overview = info.tab == "Обзор"
        val headline = if (overview) BrandSurface(Color(0xfffdfb), Color(0xffebda), radius = 23f,
            shadow = true, ornament = true) else JPanel().apply { isOpaque = false }
        headline.layout = BoxLayout(headline, BoxLayout.Y_AXIS)
        headline.border = if (overview) EmptyBorder(17, 20, 19, 20)
            else BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, Color(0xc26532)),
                EmptyBorder(0, 12, 0, 0))
        headline.add(label(info.title, 31f, true).apply { alignmentX = Component.LEFT_ALIGNMENT })
        headline.space(5)
        headline.add(note(info.subtitle).apply { alignmentX = Component.LEFT_ALIGNMENT })
        add(headline, BorderLayout.NORTH)
        val ownScrolling = info.body in listOf(prices, flows, chats, journal, orders, faqPage, managers, clients, analytics, consent) ||
            info.body is JTabbedPane
        add(if (ownScrolling) info.body else pageScroll(info.body), BorderLayout.CENTER)
    }

    private fun pageScroll(body: JComponent) = scroll(body).apply {
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
    }

    private fun top() = JPanel(BorderLayout()).apply {
        background = Color.WHITE
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, line),
            EmptyBorder(12, 30, 12, 22))
        add(BrandSurface(Color(0xfffdfb), Color(0xfff4e9), radius = 15f).apply {
            layout = BorderLayout()
            border = EmptyBorder(7, 11, 7, 11)
            add(status)
        }, BorderLayout.WEST)
        add(row(saveButton, stopButton, startButton), BorderLayout.EAST)
    }

    private fun bottom() = JPanel(BorderLayout()).apply {
        background = Color.WHITE
        border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, line),
            EmptyBorder(8, 30, 8, 18))
        add(feedback, BorderLayout.CENTER)
        val version = BrandSurface(Color(0xfff7ed), radius = 14f).apply {
            layout = BorderLayout()
            border = EmptyBorder(6, 9, 6, 9)
            add(label("Версия ${BuildInfo.version}", 12f, color = muted))
        }
        add(row(
            version,
            action("Обновления") { checkUpdates() },
            action("Бэкап ZIP") { manageConfigBackup() },
            action("Папка данных") {
                try {
                    Desktop.getDesktop().open(files.directory.toFile())
                } catch (_: Exception) {
                    status(files.directory.toString())
                }
            }
        ), BorderLayout.EAST)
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
        row(advertisingEnabled),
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

    private fun profile() = JTabbedPane().apply {
        addTab("Тексты", pageScroll(pageBody(card(fields("Название типографии" to shop, "Приветствие" to scroll(greeting),
            "Адреса, график и способы связи" to scroll(contacts), "Требования к макету" to scroll(requirements),
            "Дополнительные инструкции для моделей ИИ" to scroll(instructions))))))
        addTab("Шаблоны и тон", templatesPanel.panel)
        addTab("Точки выдачи", branchesEditor)
        addTab("Брендирование", brandingPanel.panel)
        addTab("Картинки Telegram", pageScroll(pageBody(card(artworkEditor))))
    }

    private fun checkUpdates() {
        background("Проверяю обновления на GitHub…", "") {
            UpdateChecker.check()
        }.whenDone { info ->
            if (!info.hasUpdate) {
                status("Установлена актуальная версия ${info.currentVersion}.")
                JOptionPane.showMessageDialog(frame, "У вас установлена актуальная версия ${info.currentVersion}.",
                    "Обновления", JOptionPane.INFORMATION_MESSAGE)
            } else {
                status("Доступна новая версия ${info.latestVersion}.")
                val choice = JOptionPane.showOptionDialog(
                    frame,
                    "Доступна новая версия ${info.latestVersion} (текущая: ${info.currentVersion}).\n\n${info.notes.take(600)}",
                    "Доступно обновление",
                    JOptionPane.YES_NO_OPTION, JOptionPane.INFORMATION_MESSAGE, null,
                    arrayOf("Открыть страницу загрузки", "Позже"), "Открыть страницу загрузки"
                )
                if (choice == 0 && info.releaseUrl.startsWith("https://")) {
                    runCatching { Desktop.getDesktop().browse(java.net.URI.create(info.releaseUrl)) }
                }
            }
        }
    }

    private fun manageConfigBackup() {
        val choice = JOptionPane.showOptionDialog(
            frame,
            "Экспортируйте настройки, прайс и картинки в ZIP (без секретных ключей) или загрузите архив с другого компьютера.",
            "Перенос конфигурации",
            JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null,
            arrayOf("Экспорт в ZIP", "Импорт из ZIP", "Отмена"), "Экспорт в ZIP"
        )
        when (choice) {
            0 -> {
                val cur = check { settings() } ?: return
                val cat = check { prices.value() } ?: return
                val chooser = JFileChooser().apply {
                    selectedFile = java.io.File("typography-config-${BuildInfo.version}.zip")
                    fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Архив конфигурации ZIP", "zip")
                }
                if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return
                val dest = chooser.selectedFile.toPath()
                background("Создаю архив конфигурации…", "Конфигурация экспортирована (ключи и токены не включены).") {
                    ConfigBackup.exportZip(dest, cur, cat, files.directory)
                }
            }
            1 -> {
                val chooser = JFileChooser().apply {
                    fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Архив конфигурации ZIP", "zip")
                }
                if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return
                val src = chooser.selectedFile.toPath()
                val cur = files.readSettings()
                background("Импортирую конфигурацию…", "") {
                    val imported = ConfigBackup.importZip(src, cur, files.directory)
                    files.writeSettings(imported.settings)
                    imported.catalog?.save(catalogFile)
                    imported
                }.whenDone { res ->
                    status("Конфигурация импортирована (картинок: ${res.artworkCount}). Перезапустите панель для применения.")
                    JOptionPane.showMessageDialog(frame,
                        "Конфигурация успешно импортирована (ваши токены и API-ключи сохранены).\nПерезапустите панель, чтобы применить все изменения.",
                        "Импорт завершён", JOptionPane.INFORMATION_MESSAGE)
                }
            }
        }
    }

    private fun chatId(): Long {
        val content = operator.text.trim()
        return if (content.isEmpty()) 0L else requireNotNull(content.toLongOrNull()) { "В ID чата менеджера должно быть целое число." }
    }

    private fun settings() = AppSettings(telegramToken(String(token.password)) ?: String(token.password).trim(), chatId(), shop.text.trim(),
        greeting.text.trim(), contacts.text.trim(), requirements.text.trim(), instructions.text.trim(),
        fast.value(), smart.value(), faqs.value(), flows.value(), originalFaqs.isSelected, images.value(), telegramArtwork = artworkEditor.value(),
        allowCloudText = cloud.isSelected, fallbackToLocal = localFallback.isSelected, fallbackLocalProfile = fallbackProfile.value(),
        advertisingEnabled = advertisingEnabled.isSelected, dailyExpertRequests = expertLimit.value as Int,
        dailyImages = imageLimit.value as Int, pickupBranches = branchesEditor.value(),
        citySlug = brandingPanel.citySlug(), reviewDelayMinutes = templatesPanel.reviewMinutes(),
        abandonedQuoteReminderMinutes = templatesPanel.abandonedMinutes(), tone = templatesPanel.tone(),
        branding = brandingPanel.branding(), templates = templatesPanel.templates()).also { it.validate() }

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
                "При применении настроек бот ненадолго переподключится к Telegram. Продолжить?",
                "Перезапуск бота", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        applying = true
        background("Подключаюсь к Telegram…", "Настройки применены.") {
            val external = runtime.startedAt == null && localWorker.status() != null
            if (!external) runtime.start(settings, catalog)
            catalog.save(catalogFile)
            files.writeSettings(settings)
            if (external) localWorker.request(null, "reload")
        }
    }

    private fun testModel(settings: ModelSettings) {
        background("Проверяю подключение к модели…", "") {
            settings.validate()
            require(settings.provider != Provider.OFF) { "Выберите провайдера." }
            val local = if (settings.provider == Provider.BUNDLED) BundledAi.open(settings, modelLibrary) {
                runtime.journal.warning("Локальная модель", it)
            } else null
            local.use {
                val effective = local?.settings ?: settings
                val started = System.nanoTime()
                val reply = runBlocking {
                    HttpModelService(effective) { runtime.journal.modelAttempt("Проверка модели", it) }
                        .generateWithHistory("Ответь словом «Готово».", emptyList(), "Проверка связи.")
                }
                val ms = (System.nanoTime() - started) / 1_000_000
                reply.take(80) to ms
            }
        }.whenDone { (reply, ms) ->
            val msg = "Модель ответила за %.1f с: «%s»".format(ms / 1000.0, reply.replace('\n', ' '))
            status(msg)
            runtime.journal.info("Панель", msg)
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
        worker = localWorker.status()
        chats.refresh()
        if (activePage == "Заказы") orders.refresh()
        if (activePage == "Менеджеры") managers.refresh()
        if (activePage == "Аналитика" && firstTick % 5 == 0) analytics.refresh()
        if (activePage == "Клиенты") clients.refresh()
        if (activePage == "Журнал") {
            if (journals.selectedComponent == modelJournal) modelJournal.refresh() else journal.refresh()
        }
        val started = runtime.startedAt ?: worker?.started?.let(Instant::ofEpochMilli)
        val account = runtime.username ?: worker?.username
        val issue = if (runtime.startedAt == null && worker != null) worker?.issue.orEmpty() else runtime.issue
        val lastPoll = runtime.lastPollAt ?: worker?.lastPoll?.let(Instant::ofEpochMilli)
        val running = started != null
        openBot.isEnabled = (verifiedBot ?: account)?.startsWith('@') == true
        val chat = runtime.detectedChat
        useDetected.isEnabled = chat != null && !busy
        detected.text = when {
            chat != null -> "${chat.name.ifBlank { if (chat.type == "private") "Личный чат" else "Группа" }} · ID ${chat.id}"
            issue.isNotEmpty() -> issue
            else -> "Жду команду /chatid в Telegram."
        }
        detected.toolTipText = detected.text
        status.toolTipText = issue.takeIf(String::isNotEmpty)
        status.text = when {
            applying && busy -> "Подключение"
            !running -> "Бот остановлен"
            issue.isNotEmpty() -> "Сбой Bot API · $account"
            lastPoll == null -> "Подключение Bot API · $account"
            runtime.startedAt == null -> "Фоновый бот · $account"
            else -> "Бот запущен · $account"
        }
        status.foreground = when {
            running && issue.isNotEmpty() -> Color(0xa32a25)
            running && lastPoll != null -> runningTone
            applying || running -> accent
            else -> muted
        }
        startButton.text = if (running) "Применить и перезапустить" else "Запустить бота"
        startButton.isEnabled = !busy
        stopButton.isEnabled = running && !busy
        saveButton.isEnabled = !busy
        fun metric(key: Metric) = if (runtime.startedAt == null) worker?.metrics?.get(key.name) ?: runtime.metrics[key] else runtime.metrics[key]
        overviewPanel.update(
            running = running,
            started = started,
            lastUpdate = runtime.lastUpdate ?: worker?.lastUpdate?.let(Instant::ofEpochMilli),
            issue = issue,
            userCount = worker?.users?.takeIf { runtime.startedAt == null } ?: runtime.users.count(),
            pendingCount = worker?.pending?.takeIf { runtime.startedAt == null } ?: runtime.metrics.pending.get(),
            metric = ::metric
        )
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
