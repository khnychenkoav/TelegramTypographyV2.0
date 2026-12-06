package org.example.desktop

import org.example.analysis.ComplexityAnalyzer
import org.example.bot.ResponseHandler
import org.example.bot.OrderBook
import org.example.bot.SupportInbox
import org.example.bot.TypographyBot
import org.example.calculation.CalculatorService
import org.example.calculation.PriceListProvider
import org.example.processing.BroadcastService
import org.example.processing.JobQueue
import org.example.services.ModelRouter
import org.example.services.ModelRole
import org.example.state.SessionManager
import org.example.state.UserRepository
import org.example.utils.TextProvider
import java.time.Instant
import java.nio.file.Path

data class ChatDetection(val id: Long, val type: String, val name: String)

class BotRuntime(private val directory: Path, private val apiAddress: String = "https://api.telegram.org/") {
    private var running: ActiveBot? = null
    val users = UserRepository(directory.resolve("users.txt").toString())
    internal val journal = DiagnosticJournal(directory.resolve("journal.json"))
    val metrics = Metrics(directory.resolve("metrics.json")) { metric ->
        when (metric) {
            Metric.DELIVERY_ERRORS -> journal.warning("Telegram", "Не удалось доставить или обновить сообщение.")
            Metric.ORDERS -> journal.info("Заявки", "Заявка доставлена в чат менеджеров.")
            Metric.OPERATOR -> journal.info("Приёмная", "Обращение доставлено менеджерам.")
            else -> Unit
        }
    }
    val chats = ChatArchive(directory.resolve("chats"))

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
        settings.validate()
        settings.validateTelegram()
        val account = TypographyBot.checkToken(settings.token, apiAddress)
        val prices = PriceListProvider(catalog.documents)
        val models = ModelRouter(settings.fast, settings.smart, settings.image)
        val messages = TextProvider("messages_ru.properties")
        stop()

        val orderBook = OrderBook(directory.resolve("orders-${telegramToken(settings.token)?.substringBefore(':')}.json"))
        val queue = JobQueue(models, metrics) { role, cause ->
            val source = if (role == ModelRole.FAST) "Быстрая модель" else "Экспертная модель"
            journal.error(source, diagnosticReason(cause))
        }
        val broadcast = BroadcastService(users) { chatId, text ->
            runCatching { chats.append(chatId, ChatAuthor.BOT, text) }
        }
        val handler = ResponseHandler(SessionManager(), messages, queue, CalculatorService(prices, messages),
            prices, ComplexityAnalyzer(), users, broadcast, settings, models, metrics, catalog, chats,
            SupportInbox(directory.resolve("support-${telegramToken(settings.token)?.substringBefore(':')}-${settings.operatorChat}.json")), journal, orderBook)
        val telegram = TypographyBot(handler, requireNotNull(telegramToken(settings.token)), settings.operatorChat,
            account.removePrefix("@"), onIssue = {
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
            onChatDetected = { detectedChat = ChatDetection(it.id, it.type, it.title ?: it.firstName.orEmpty()) },
            apiAddress = apiAddress)
        val active = ActiveBot(telegram, handler, queue, broadcast)
        try {
            telegram.start()
        } catch (error: Exception) {
            active.close()
            throw error
        }
        running = active
        username = account
        startedAt = Instant.now()
        journal.info("Панель", "Бот запущен. Ожидаю обновления Telegram.")
    }

    @Synchronized
    fun stop() {
        running?.let {
            it.close()
            journal.info("Панель", "Бот остановлен.")
        }
        running = null
        startedAt = null
        lastUpdate = null
        lastPollAt = null
        detectedChat = null
        issue = ""
        flushData()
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
        private val broadcast: BroadcastService
    ) : AutoCloseable {
        override fun close() {
            telegram.stop()
            queue.close()
            handler.close()
            broadcast.close()
        }
    }
}
