package org.example.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.bot
import com.github.kotlintelegrambot.dispatch
import com.github.kotlintelegrambot.dispatcher.callbackQuery
import com.github.kotlintelegrambot.dispatcher.command
import com.github.kotlintelegrambot.dispatcher.telegramError
import com.github.kotlintelegrambot.dispatcher.message
import com.github.kotlintelegrambot.entities.Chat
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.extensions.filters.Filter
import com.github.kotlintelegrambot.logging.LogLevel
import com.github.kotlintelegrambot.network.fold

private const val TELEGRAM_API = "https://api.telegram.org/"

class TypographyBot(
    private val handler: ResponseHandler,
    botToken: String,
    private val operatorChat: Long,
    onIssue: () -> Unit,
    onUpdate: () -> Unit,
    apiAddress: String = TELEGRAM_API
) {
    private fun Chat.accepted() = type == "private" || id == operatorChat

    private val client = bot {
        apiUrl = apiAddress
        token = botToken
        logLevel = LogLevel.None
        dispatch {
            telegramError { onIssue() }
            command("start") { if (message.chat.type == "private") { onUpdate(); handler.onStartCommand(this) } }
            command("chatid") { onUpdate(); handler.onChatIdCommand(this) }
            command("news_message") { if (message.chat.accepted()) handler.onNewsMessageCommand(this) }
            command("cancel") { if (message.chat.accepted()) handler.onCancelCommand(this) }
            callbackQuery {
                if (callbackQuery.message?.chat?.type == "private") {
                    onUpdate()
                    handler.onCallbackQuery(this)
                }
            }
            message(Filter.All) {
                if (message.chat.accepted() && message.text?.startsWith("/") != true) {
                    onUpdate()
                    handler.handleAnyMessage(this)
                }
            }
        }
    }

    fun start() = client.startPolling()
    fun stop() = client.stopPolling()

    companion object {
        private fun probe(value: String, apiAddress: String = TELEGRAM_API): Bot = bot {
            apiUrl = apiAddress
            token = value
            logLevel = LogLevel.None
        }

        fun checkToken(token: String, apiAddress: String = TELEGRAM_API): String = probe(token, apiAddress).getMe().fold(
            { it.username?.let { name -> "@$name" } ?: it.firstName },
            { error("Telegram не подтвердил токен. Проверьте токен и подключение к интернету.") }
        )

        fun checkOperator(token: String, chat: Long) {
            require(chat != 0L) { "Введите ID чата менеджера." }
            probe(token).sendMessage(ChatId.fromId(chat), "Проверка связи с панелью типографии. Бот может отправлять заявки.")
                .fold({}, { error("Сообщение не доставлено. Проверьте ID и доступ бота к чату.") })
        }
    }
}
