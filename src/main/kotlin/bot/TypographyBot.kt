package com.azarin.typography.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.bot
import com.github.kotlintelegrambot.dispatch
import com.github.kotlintelegrambot.dispatcher.callbackQuery
import com.github.kotlintelegrambot.dispatcher.command
import com.github.kotlintelegrambot.dispatcher.telegramError
import com.github.kotlintelegrambot.dispatcher.message
import com.github.kotlintelegrambot.entities.Chat
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.Message
import com.github.kotlintelegrambot.extensions.filters.Filter
import com.github.kotlintelegrambot.logging.LogLevel
import com.github.kotlintelegrambot.network.fold
import kotlinx.serialization.json.*
import com.azarin.typography.desktop.telegramToken
import com.azarin.typography.desktop.OperationMessage
import com.azarin.typography.processing.BroadcastService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private const val TELEGRAM_API = "https://api.telegram.org/"

class TypographyBot internal constructor(
    private val handler: ResponseHandler,
    botToken: String,
    private val operatorChat: Long,
    private val username: String,
    private val privacy: PrivacyConsent,
    private val advertising: PrivacyConsent,
    private val broadcast: BroadcastService,
    onIssue: (String) -> Unit,
    onHealthy: () -> Unit,
    onUpdate: () -> Unit,
    onChatDetected: (Chat) -> Unit,
    apiAddress: String = TELEGRAM_API,
    onRequestFailure: (String, Int?, java.io.IOException?) -> Unit = { _, _, _ -> }
) {
    private fun Chat.accepted() = type == "private" || id == operatorChat

    private fun Chat.customer() = type == "private" && id != operatorChat

    private fun showPrivacy(bot: Bot, chat: Long, fullDocument: Boolean = false) =
        privacy.showChoices(bot, chat, advertising, fullDocument)

    private fun canProcess(bot: Bot, chat: Chat): Boolean {
        if (!chat.accepted()) return false
        if (!chat.customer() || privacy.accepted(chat.id)) return true
        showPrivacy(bot, chat.id)
        return false
    }

    private fun Message.addressedHere(): Boolean {
        val target = text.orEmpty().takeWhile { !it.isWhitespace() }.substringAfter('@', "")
        return target.isEmpty() || target.equals(username, ignoreCase = true)
    }

    private val client = bot {
        apiUrl = apiAddress
        token = botToken
        logLevel = LogLevel.None
        timeout = POLL_SECONDS
        httpClientInterceptors = listOf(PollingTransport(onHealthy, onRequestFailure))
        dispatch {
            telegramError { onIssue(describePollingError(error.getErrorMessage())) }
            command("ask") {
                if (message.chat.id == operatorChat && message.addressedHere()) {
                    onUpdate()
                    val q = message.text.orEmpty().substringAfter(' ', "").trim()
                    handler.askAiForManager(bot, message.chat.id, message.messageId, message.messageThreadId, q)
                }
            }
            command("start") {
                if (message.chat.type == "private" && message.addressedHere() && canProcess(bot, message.chat)) {
                    onUpdate()
                    handler.onStartCommand(this)
                }
            }
            command("privacy") {
                if (message.chat.type == "private" && message.addressedHere()) privacy.policy(bot, message.chat.id)
            }
            command("settings") {
                if (message.chat.type == "private" && message.addressedHere() && canProcess(bot, message.chat))
                    handler.showPreferences(bot, message.chat.id)
            }
            command("important") { if (message.addressedHere() && canProcess(bot, message.chat)) handler.configureImportant(bot, message) }
            command("orders") {
                if (message.addressedHere() && canProcess(bot, message.chat)) { onUpdate(); handler.onOrdersCommand(this) }
            }
            command("cart") {
                if (message.chat.type == "private" && message.addressedHere() && canProcess(bot, message.chat)) {
                    onUpdate()
                    handler.showCart(bot, message.chat.id)
                }
            }
            command("chatid") {
                // A setup probe: do not archive the sender or add them to the customer list.
                if (message.addressedHere() && (!message.chat.customer() || canProcess(bot, message.chat))) {
                    onUpdate()
                    onChatDetected(message.chat)
                    bot.sendMessage(ChatId.fromId(message.chat.id), "ID этого чата: ${message.chat.id}")
                }
            }
            command("news_message") {
                if (message.chat.customer() && message.addressedHere()) canProcess(bot, message.chat)
                if (message.chat.id == operatorChat && message.addressedHere())
                    broadcast.prepare(bot, message)
            }
            command("unsubscribe") {
                if (message.chat.customer() && message.addressedHere()) {
                    val changed = advertising.withdraw(message.chat.id, null)
                    bot.sendMessage(ChatId.fromId(message.chat.id), if (changed) "Вы отписались от рекламной рассылки."
                        else "Активная рекламная подписка не найдена или её не удалось изменить.")
                }
            }
            command("cancel") { if (message.addressedHere() && canProcess(bot, message.chat)) handler.onCancelCommand(this) }
            callbackQuery {
                val chat = callbackQuery.message?.chat ?: return@callbackQuery
                if (!chat.accepted()) return@callbackQuery
                val data = callbackQuery.data
                if (data.startsWith(BroadcastService.PREFIX)) {
                    if (chat.id == operatorChat) broadcast.confirm(bot, chat.id, callbackQuery.from.id, callbackQuery.id, data)
                    else bot.answerCallbackQuery(callbackQuery.id)
                } else if (data.startsWith(PrivacyConsent.AD_PREFIX)) {
                    if (!chat.customer() || callbackQuery.from.id != chat.id) {
                        bot.answerCallbackQuery(callbackQuery.id)
                    } else when {
                        data == PrivacyConsent.AD_VIEW -> {
                            bot.answerCallbackQuery(callbackQuery.id)
                            showPrivacy(bot, chat.id)
                        }
                        data == PrivacyConsent.AD_READ -> {
                            bot.answerCallbackQuery(callbackQuery.id)
                            showPrivacy(bot, chat.id)
                        }
                        data == PrivacyConsent.AD_DECLINE ->
                            bot.answerCallbackQuery(callbackQuery.id, text = "Вы не подписались. Бот продолжит работать как обычно.")
                        data == PrivacyConsent.AD_WITHDRAW_ASK -> {
                            bot.answerCallbackQuery(callbackQuery.id)
                            advertising.confirmWithdrawal(bot, chat.id)
                        }
                        data.startsWith(PrivacyConsent.AD_WITHDRAW) -> {
                            val changed = advertising.withdraw(chat.id, data)
                            bot.answerCallbackQuery(callbackQuery.id, text =
                                if (changed) "Вы отписались от рекламы." else "Подписка не изменилась.")
                            showPrivacy(bot, chat.id)
                        }
                        else -> {
                            bot.answerCallbackQuery(callbackQuery.id, text = "Рекламная подписка не включена.")
                            showPrivacy(bot, chat.id)
                        }
                    }
                } else if (data.startsWith(PrivacyConsent.PREFIX)) {
                    if (!chat.customer() || callbackQuery.from.id != chat.id) {
                        bot.answerCallbackQuery(callbackQuery.id)
                    } else if (data == PrivacyConsent.VIEW) {
                        bot.answerCallbackQuery(callbackQuery.id)
                        showPrivacy(bot, chat.id)
                    } else if (data == PrivacyConsent.READ) {
                        bot.answerCallbackQuery(callbackQuery.id)
                        showPrivacy(bot, chat.id, fullDocument = true)
                    } else if (data == PrivacyConsent.WITHDRAW_ASK) {
                        bot.answerCallbackQuery(callbackQuery.id)
                        privacy.confirmWithdrawal(bot, chat.id)
                    } else if (data.startsWith(PrivacyConsent.WITHDRAW)) {
                        val withdrawn = privacy.withdraw(chat.id, data)
                        bot.answerCallbackQuery(callbackQuery.id, text = if (withdrawn) "Согласие отозвано." else "Действующее согласие не изменилось.")
                        if (withdrawn) {
                            handler.clearAiContext(chat.id)
                            bot.sendMessage(ChatId.fromId(chat.id),
                                "Согласие отозвано. Для следующего обращения потребуется подтвердить его заново. Политика: /privacy.")
                        }
                        else showPrivacy(bot, chat.id)
                    } else if (data == PrivacyConsent.DECLINE) {
                        bot.answerCallbackQuery(callbackQuery.id, text = "Без согласия бот не сможет принять заявку.")
                    } else {
                        val alreadyAccepted = privacy.accepted(chat.id)
                        val both = data.startsWith(PrivacyConsent.BOTH)
                        val token = data.removePrefix(if (both) PrivacyConsent.BOTH else PrivacyConsent.DATA)
                        val accepted = (both || data.startsWith(PrivacyConsent.DATA)) && runCatching {
                            privacy.acceptPrompt(chat.id, token, both, advertising)
                        }.onFailure { handler.journal.error("Согласия", "Не удалось записать выбор в локальную базу. Проверьте доступ к папке данных.") }.getOrDefault(false)
                        if (accepted) {
                            bot.answerCallbackQuery(callbackQuery.id, text = "Согласие сохранено.")
                            if (!alreadyAccepted) handler.showMainMenu(bot, chat.id, editPrevious = false)
                            else showPrivacy(bot, chat.id)
                        } else {
                            bot.answerCallbackQuery(callbackQuery.id, text = "Откройте свежий экран согласий и выберите снова.")
                            showPrivacy(bot, chat.id)
                        }
                    }
                } else if (canProcess(bot, chat)) {
                    onUpdate()
                    handler.onCallbackQuery(this)
                } else {
                    bot.answerCallbackQuery(callbackQuery.id)
                }
            }
            message(Filter.All) {
                val commandText = message.text?.takeIf { it.startsWith("/") }
                if (commandText != null) {
                    val commandName = commandText.takeWhile { !it.isWhitespace() }.substringBefore('@')
                    if (message.chat.customer() && message.addressedHere() && commandName !in CONSENT_COMMANDS)
                        canProcess(bot, message.chat)
                } else if (canProcess(bot, message.chat)) {
                    onUpdate()
                    handler.handleAnyMessage(this)
                }
            }
        }
    }

    fun start() {
        client.startPolling()
        handler.startReminders(client)
        Thread.ofVirtual().name("manager-help-topic").start {
            runCatching { handler.inbox.ensureHelpTopic(client) }
        }
    }
    fun stop() = client.stopPolling()
    internal val telegramClient: Bot get() = client
    internal fun replyFromPanel(chatId: Long, text: String) = handler.replyFromPanel(client, chatId, text)
    internal fun changeOrderStatus(update: PanelStatusUpdate) = handler.orderDesk.changeFromPanel(client, update)

    companion object {
        private val CONSENT_COMMANDS = setOf("/start", "/privacy", "/settings", "/important",
            "/orders", "/cart", "/ask", "/chatid", "/news_message", "/cancel", "/unsubscribe")

        private fun probe(value: String, apiAddress: String = TELEGRAM_API): Bot = bot {
            apiUrl = apiAddress
            token = value
            logLevel = LogLevel.None
        }

        fun checkToken(token: String, apiAddress: String = TELEGRAM_API): String {
            val value = telegramToken(token) ?: throw OperationMessage("Вставьте токен от @BotFather целиком.")
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
            val request = HttpRequest.newBuilder(URI.create("${apiAddress.trimEnd('/')}/bot$value/getMe"))
                .timeout(Duration.ofSeconds(12)).GET().build()
            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (_: java.net.http.HttpTimeoutException) {
                throw OperationMessage("Telegram не ответил вовремя. Проверьте интернет или прокси и повторите тест.")
            } catch (_: javax.net.ssl.SSLException) {
                throw OperationMessage("Не удалось установить защищённое соединение с Telegram. Проверьте системное время, сертификаты и прокси.")
            } catch (_: java.io.IOException) {
                throw OperationMessage("Нет соединения с api.telegram.org. Проверьте интернет и настройки прокси.")
            }
            val body = runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            val apiError = body?.get("error_code")?.jsonPrimitive?.intOrNull
            when {
                apiError == 401 || apiError == 404 -> throw OperationMessage("Telegram отклонил токен (HTTP $apiError). Сверьте его с токеном этого бота в @BotFather.")
                apiError == 429 || response.statusCode() == 429 -> throw OperationMessage("Telegram ограничил число проверок. Повторите немного позже.")
                response.statusCode() !in 200..299 || body == null -> throw OperationMessage("Сервер Telegram ответил HTTP ${response.statusCode()}. Проверьте сетевое подключение и прокси.")
            }
            val identity = body?.get("result") as? JsonObject ?: throw OperationMessage("Telegram не прислал данные бота.")
            return identity["username"]?.jsonPrimitive?.contentOrNull?.let { "@$it" }
                ?: identity["first_name"]?.jsonPrimitive?.contentOrNull ?: "Бот Telegram"
        }

        fun checkOperator(token: String, chat: Long) {
            require(chat != 0L) { "Введите ID чата менеджера." }
            probe(requireNotNull(telegramToken(token))).sendMessage(ChatId.fromId(chat), "Проверка связи с панелью типографии. Бот может отправлять заявки.")
                .fold({}, { throw OperationMessage("Сообщение не доставлено. Проверьте ID и доступ бота к чату.") })
        }
    }
}
