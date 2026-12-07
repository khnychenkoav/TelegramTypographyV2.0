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
    onIssue: (String) -> Unit,
    onHealthy: () -> Unit,
    onUpdate: () -> Unit,
    onChatDetected: (Chat) -> Unit,
    apiAddress: String = TELEGRAM_API,
    onRequestFailure: (String, Int?, java.io.IOException?) -> Unit = { _, _, _ -> }
) {
    private fun Chat.accepted() = type == "private" || id == operatorChat

    private fun Chat.customer() = type == "private" && id != operatorChat

    private fun canProcess(bot: Bot, chat: Chat): Boolean {
        if (!chat.accepted()) return false
        if (!chat.customer() || privacy.accepted(chat.id)) return true
        privacy.prompt(bot, chat.id)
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
            command("chatid") {
                // A setup probe: do not archive the sender or add them to the customer list.
                if (message.addressedHere()) {
                    onUpdate()
                    onChatDetected(message.chat)
                    bot.sendMessage(ChatId.fromId(message.chat.id), "ID этого чата: ${message.chat.id}")
                }
            }
            command("news_message") {
                if (message.chat.id == operatorChat && message.addressedHere())
                    bot.sendMessage(ChatId.fromId(operatorChat), "Рассылка отключена: согласие на обработку данных не является согласием на рассылку.")
            }
            command("cancel") { if (message.addressedHere() && canProcess(bot, message.chat)) handler.onCancelCommand(this) }
            callbackQuery {
                val chat = callbackQuery.message?.chat ?: return@callbackQuery
                if (!chat.accepted()) return@callbackQuery
                val data = callbackQuery.data
                if (data.startsWith(PrivacyConsent.PREFIX)) {
                    if (!chat.customer() || callbackQuery.from.id != chat.id) {
                        bot.answerCallbackQuery(callbackQuery.id)
                    } else if (data == PrivacyConsent.DECLINE) {
                        bot.answerCallbackQuery(callbackQuery.id, text = "Без согласия бот не принимает заявки. Политика: /privacy.")
                    } else {
                        val alreadyAccepted = privacy.accepted(chat.id)
                        if (privacy.accept(chat.id, data, callbackQuery.message?.text)) {
                            bot.answerCallbackQuery(callbackQuery.id, text = "Согласие сохранено.")
                            if (!alreadyAccepted) handler.showMainMenu(bot, chat.id, editPrevious = false)
                        } else {
                            bot.answerCallbackQuery(callbackQuery.id, text = "Согласие не сохранено.")
                            privacy.prompt(bot, chat.id)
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
                if (message.text?.startsWith("/") != true && canProcess(bot, message.chat)) {
                    onUpdate()
                    handler.handleAnyMessage(this)
                }
            }
        }
    }

    fun start() {
        client.startPolling()
        handler.startReminders(client)
    }
    fun stop() = client.stopPolling()
    internal fun replyFromPanel(chatId: Long, text: String) = handler.replyFromPanel(client, chatId, text)
    internal fun changeOrderStatus(update: PanelStatusUpdate) = handler.orderDesk.changeFromPanel(client, update)

    companion object {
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
