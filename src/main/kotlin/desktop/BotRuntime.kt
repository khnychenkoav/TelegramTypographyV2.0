package com.azarin.typography.desktop

import com.azarin.typography.analysis.ComplexityAnalyzer
import com.azarin.typography.bot.ConsentTerms
import com.azarin.typography.bot.PrivacyConsent
import com.azarin.typography.bot.ResponseHandler
import com.azarin.typography.bot.OrderBook
import com.azarin.typography.bot.PanelStatusUpdate
import com.azarin.typography.bot.SupportInbox
import com.azarin.typography.bot.TypographyBot
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.processing.BroadcastService
import com.azarin.typography.processing.JobQueue
import com.azarin.typography.services.ModelRouter
import com.azarin.typography.services.HorizonPrivacy
import com.azarin.typography.services.TDecisionPrivacy
import com.azarin.typography.state.SessionManager
import com.azarin.typography.state.RequestLimiter
import com.azarin.typography.state.UserRepository
import com.azarin.typography.utils.TextProvider
import java.time.Instant
import java.nio.file.Path

data class ChatDetection(val id: Long, val type: String, val name: String)

class BotRuntime(private val directory: Path, private val apiAddress: String = "https://api.telegram.org/",
                 headless: Boolean = false) {
    private var runningLock: AutoCloseable? = null
    @Volatile private var running: ActiveBot? = null
    @Volatile private var savedOrders: Pair<String, OrderBook>? = null
    internal val database = LocalDatabase(directory)
    internal val customers = CustomerRecords(database)
    internal val usage = UsageLedger(database)
    internal val aiAudit = AiAudit(database)
    val users = UserRepository(directory.resolve("users.txt").toString())
    internal val journal = DiagnosticJournal(
        directory.resolve(if (headless) "worker-journal.json" else "journal.json"),
        directory.resolve(if (headless) "journal.json" else "worker-journal.json")
    )
    val metrics = Metrics(directory.resolve("metrics.json")) { metric ->
        when (metric) {
            Metric.DELIVERY_ERRORS -> journal.warning("Telegram", "Не удалось доставить или обновить сообщение.")
            Metric.ORDERS -> journal.info("Заявки", "Заявка доставлена в чат менеджеров.")
            Metric.OPERATOR -> journal.info("Приёмная", "Обращение доставлено менеджерам.")
            else -> Unit
        }
    }
    private val requestErrors = mutableMapOf<String, Pair<String, Instant>>()
    val chats = ChatArchive(directory.resolve("chats"), database)
    internal val attachments = AttachmentArchive(database)
    internal val fileDownloads = TelegramFileDownload(apiAddress, directory)

    @Volatile var startedAt: Instant? = null
        private set
    @Volatile var username: String? = null
        private set
    @Volatile var lastUpdate: Instant? = null
        private set
    @Volatile var lastPollAt: Instant? = null
        private set
    @Volatile var detectedChat: ChatDetection? = null
        private set
    @Volatile var issue: String = ""
        private set

    @Synchronized
    fun start(settings: AppSettings, catalog: PriceCatalog) {
        try {
            settings.validate()
            settings.validateTelegram()
        } catch (validation: IllegalArgumentException) {
            throw OperationMessage(validation.message ?: "Проверьте настройки бота.")
        }
        val account = TypographyBot.checkToken(settings.token, apiAddress)
        val prices = PriceListProvider(catalog.documents)
        val messages = TextProvider("messages_ru.properties")
        stop()

        val lock = localLock(directory.resolve("bot.lock")) ?: throw OperationMessage("Бот уже запущен в другом процессе.")
        val runningModels = linkedMapOf<String, BundledAi>()
        val privacyEngines = mutableListOf<AutoCloseable>()
        try {
            users.reload()
            metrics.reload()
            val configured = listOf(settings.fast, settings.smart)
            val remoteConfigured = configured.any { it.provider != Provider.OFF && clientModel(it) != it }
            val fallback = ModelSettings(Provider.BUNDLED, model = settings.fallbackLocalProfile)
                .takeIf { settings.fallbackToLocal && remoteConfigured }
            val remoteImage = clientModel(settings.image) != settings.image
            val verifier = LocalAiProfile.COMPACT.settings().takeIf { (remoteConfigured || remoteImage) && settings.allowCloudText }
            val profiles = (configured.filter { it.provider == Provider.BUNDLED } + listOfNotNull(fallback, verifier))
                .distinctBy { it.model }
            val library = LocalModelLibrary(directory)
            if (remoteConfigured) journal.info("Персональные данные",
                if (settings.allowCloudText) "Перед облачной отправкой обязательны Horizon, Qwen3 0.6B и T-Decision."
                else "Облачный режим не включён в панели. Переписка и файлы не отправляются.")
            if (remoteImage) journal.info("Персональные данные",
                "Облачные изображения используют ограниченный словарь мотивов, цветов и стилей после локальных проверок.")
            for (choice in profiles) {
                try {
                    runningModels[choice.model] = BundledAi.open(choice, library) { journal.warning("Локальная модель", it) }
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                } catch (_: Exception) {
                    journal.warning("Локальная модель", "Один из выбранных локальных профилей не запустился. Проверьте файл модели и память.")
                }
            }
            val pack = PrivacyModelPack(directory)
            var horizon: HorizonPrivacy? = null
            var privacyDecision: TDecisionPrivacy? = null
            if (verifier != null && runningModels[verifier.model] != null && pack.verified()) {
                try {
                    horizon = HorizonPrivacy(pack.directory).also { privacyEngines.add(it) }
                    val llama = BundledAi.openPrivacyDecision(pack.decisionWeights).also { privacyEngines.add(it) }
                    privacyDecision = TDecisionPrivacy(llama.settings.url, llama.settings.key)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw interrupted
                } catch (_: Exception) {
                    journal.warning("Персональные данные", "Один из дополнительных локальных проверяющих не запустился.")
                } catch (_: LinkageError) {
                    journal.warning("Персональные данные", "Локальный проверяющий не загрузил необходимые библиотеки.")
                }
            }
            val effective = configured.map { if (it.provider == Provider.BUNDLED) runningModels[it.model]?.settings ?: ModelSettings() else it }
            val models = ModelRouter(effective[0], effective[1], settings.image, allowCloudText = settings.allowCloudText,
                localFallback = fallback?.let { runningModels[it.model]?.settings },
                localPrivacyVerifier = verifier?.let { runningModels[it.model]?.settings },
                redactPrivate = { horizon?.redact(it) }, hasPrivateSpans = { horizon?.hasPrivateSpans(it) },
                decisionApproves = { privacyDecision?.allows(it) == true }, onAttempt = journal::modelAttempt)
            if (verifier != null && (runningModels[verifier.model] == null || horizon == null || privacyDecision == null)) journal.warning("Персональные данные",
                "Пакет моделей защиты не установлен или не прошёл запуск. Облачные запросы закрыты; проверьте раздел «Модели».")
            startLocked(settings, catalog, prices, models, messages, account, runningModels.values.toList() + privacyEngines)
            runningLock = lock
        } catch (error: Exception) {
            (runningModels.values + privacyEngines).forEach { runCatching { it.close() } }
            lock.close()
            throw error
        }
    }

    private fun startLocked(settings: AppSettings, catalog: PriceCatalog, prices: PriceListProvider, models: ModelRouter,
                            messages: TextProvider, account: String, localAi: List<AutoCloseable>) {
        val id = requireNotNull(telegramToken(settings.token)).substringBefore(':')
        val privacy = PrivacyConsent(database, id, ConsentTerms.read(directory, id))
        if (runCatching { privacy.currentTerms() }.getOrNull() == null) journal.warning("Персональные данные",
            "Настройте документы в разделе «Согласия». До этого клиентский приём закрыт.")
        val orderBook = OrderBook(directory.resolve("orders-$id.json"), database)
        val queue = JobQueue(models, metrics, onUsage = { chat, count -> usage.tokens(id, chat, count) })
        val advertising = PrivacyConsent(database, PrivacyConsent.advertisingScope(id), null, advertising = true)
        val broadcast = BroadcastService(privacy, advertising, settings.operatorChat, settings.advertisingEnabled)
        val handler = ResponseHandler(SessionManager(database, id), messages, queue, CalculatorService(prices, messages),
            prices, ComplexityAnalyzer(), users, settings, models, metrics, catalog, chats,
            SupportInbox(directory.resolve("support-${telegramToken(settings.token)?.substringBefore(':')}-${settings.operatorChat}.json"), database), journal, orderBook,
            RequestLimiter(database, id, expertMaximum = settings.dailyExpertRequests, imageMaximum = settings.dailyImages),
            database, TelegramArtwork(directory), apiAddress, usage)
        val telegram = TypographyBot(handler, requireNotNull(telegramToken(settings.token)), settings.operatorChat,
            account.removePrefix("@"), privacy, advertising, broadcast, onIssue = {
                if (issue != it) journal.warning("Telegram", it)
                issue = it
            }, onHealthy = {
                when {
                    issue.isNotEmpty() -> journal.info("Telegram", "Подключение к Bot API восстановлено.")
                    lastPollAt == null -> journal.info("Telegram", "Bot API подключён. Бот может принимать сообщения.")
                }
                lastPollAt = Instant.now()
                issue = ""
            },
            onUpdate = { lastUpdate = Instant.now() },
            onChatDetected = { detectedChat = ChatDetection(it.id, it.type, if (it.type == "private") "" else it.title.orEmpty()) },
            apiAddress = apiAddress,
            onRequestFailure = { operation, status, failure ->
                val detail = when (status) {
                    400 -> "HTTP 400. Проверьте параметры операции и целевой чат."
                    403 -> "HTTP 403. Бот заблокирован или ему запрещено писать в этот чат."
                    429 -> "HTTP 429. Telegram ограничил частоту запросов."
                    null -> diagnosticReason(failure)
                    else -> "Ответ Telegram HTTP $status."
                }
                logTelegramRequestFailure(operation, detail)
            })
        val active = ActiveBot(telegram, handler, queue, broadcast, localAi)
        try {
            telegram.start()
        } catch (error: Exception) {
            active.close()
            throw error
        }
        savedOrders = id to orderBook
        running = active
        username = account
        startedAt = Instant.now()
        journal.info("Панель", "Бот запущен. Ожидаю обновления Telegram.")
    }

    @Synchronized
    fun stop() {
        val active = running
        running = null
        try {
            active?.let {
                it.close()
                journal.info("Панель", "Бот остановлен.")
            }
        } finally {
            startedAt = null
            username = null
            lastUpdate = null
            lastPollAt = null
            detectedChat = null
            issue = ""
            try {
                flushData()
            } finally {
                runningLock?.close()
                runningLock = null
            }
        }
    }

    private fun logTelegramRequestFailure(operation: String, detail: String) {
        val now = Instant.now()
        synchronized(requestErrors) {
            val previous = requestErrors[operation]
            if (previous?.first == detail && now.isBefore(previous.second.plusSeconds(30))) return
            requestErrors[operation] = detail to now
            journal.warning("Telegram · $operation", detail)
        }
    }

    internal fun panelOrders(initialToken: String): List<com.azarin.typography.bot.WorkOrder> {
        return panelBook(initialToken)?.allOrders().orEmpty()
    }

    internal fun panelBook(token: String): OrderBook? {
        val id = telegramToken(token)?.substringBefore(':') ?: savedOrders?.first ?: return null
        return savedOrders?.takeIf { it.first == id }?.second ?: OrderBook(directory.resolve("orders-$id.json"), database)
            .also { savedOrders = id to it }
    }

    internal fun clearPanelContext(token: String, chat: Long) {
        val active = running
        if (active != null) active.clearContext(chat)
        else {
            val scope = panelBook(token)?.scope ?: throw OperationMessage("Сначала настройте токен Telegram.")
            SessionManager(database, scope).clearAiContext(chat)
        }
    }

    internal fun resetPanelLimits(token: String, chat: Long) {
        val scope = panelBook(token)?.scope ?: throw OperationMessage("Сначала настройте токен Telegram.")
        RequestLimiter(database, scope).reset(chat)
        journal.info("Лимиты", "Суточные лимиты выбранного клиента сброшены.")
    }

    internal fun sendPanelReply(chatId: Long, text: String) {
        val active = running ?: throw OperationMessage("Сначала запустите бота.")
        if (chats.profile(chatId) == null && !users.contains(chatId)) throw OperationMessage("Клиент пока не написал боту.")
        if (text.isBlank() || text.length > 4000) throw OperationMessage("Введите сообщение до 4000 символов.")
        if (!active.send(chatId, text)) throw OperationMessage("Telegram не доставил сообщение. Подробности смотрите в журнале.")
    }

    @Synchronized
    internal fun changePanelOrderStatus(update: PanelStatusUpdate): String {
        val active = running ?: throw OperationMessage("Сначала запустите бота.")
        return active.changeOrderStatus(update).also { journal.info("Заказы · панель", it) }
    }

    fun flushData() {
        try {
            metrics.flush()
        } finally {
            runCatching { journal.flush() }
        }
    }

    private class ActiveBot(
        private val telegram: TypographyBot,
        private val handler: ResponseHandler,
        private val queue: JobQueue,
        private val broadcast: BroadcastService,
        private val localAi: List<AutoCloseable>
    ) : AutoCloseable {
        fun clearContext(chat: Long) = handler.clearAiContext(chat)

        fun send(chatId: Long, text: String) = telegram.replyFromPanel(chatId, text)
        fun changeOrderStatus(update: PanelStatusUpdate) = telegram.changeOrderStatus(update)

        override fun close() {
            try {
                telegram.stop()
            } finally {
                queue.close()
                handler.close()
                broadcast.close()
                localAi.forEach { runCatching { it.close() } }
            }
        }
    }
}
