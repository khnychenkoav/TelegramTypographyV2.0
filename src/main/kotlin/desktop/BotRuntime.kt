package org.example.desktop

import org.example.analysis.ComplexityAnalyzer
import org.example.bot.ResponseHandler
import org.example.bot.SupportInbox
import org.example.bot.TypographyBot
import org.example.calculation.CalculatorService
import org.example.calculation.PriceListProvider
import org.example.processing.BroadcastService
import org.example.processing.JobQueue
import org.example.services.ModelRouter
import org.example.state.SessionManager
import org.example.state.UserRepository
import org.example.utils.TextProvider
import java.time.Instant
import java.nio.file.Path

data class ChatDetection(val id: Long, val type: String, val name: String)

class BotRuntime(private val directory: Path, private val apiAddress: String = "https://api.telegram.org/") {
    private var running: ActiveBot? = null
    val users = UserRepository(directory.resolve("users.txt").toString())
    val metrics = Metrics(directory.resolve("metrics.json"))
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

        val queue = JobQueue(models, metrics)
        val broadcast = BroadcastService(users) { chatId, text ->
            runCatching { chats.append(chatId, ChatAuthor.BOT, text) }
        }
        val handler = ResponseHandler(SessionManager(), messages, queue, CalculatorService(prices, messages),
            prices, ComplexityAnalyzer(), users, broadcast, settings, models, metrics, catalog.customItems, chats,
            SupportInbox(directory.resolve("support-${telegramToken(settings.token)?.substringBefore(':')}-${settings.operatorChat}.json")))
        val telegram = TypographyBot(handler, requireNotNull(telegramToken(settings.token)), settings.operatorChat,
            account.removePrefix("@"), onIssue = { issue = it },
            onHealthy = { lastPollAt = Instant.now(); issue = "" },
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
    }

    @Synchronized
    fun stop() {
        running?.close()
        running = null
        startedAt = null
        lastUpdate = null
        lastPollAt = null
        detectedChat = null
        issue = ""
        metrics.flush()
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
