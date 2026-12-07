package com.azarin.typography.processing

import com.azarin.typography.bot.PrivacyConsent
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.Message
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.coroutines.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class BroadcastService(
    private val privacy: PrivacyConsent,
    private val advertising: PrivacyConsent,
    private val operatorChat: Long,
    private val enabled: Boolean
) : AutoCloseable {
    private data class Draft(val id: String, val body: String, val expires: Instant)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean()
    private val drafts = ConcurrentHashMap<Long, Draft>()

    override fun close() {
        drafts.clear()
        scope.cancel()
    }

    private fun allowed(bot: Bot, chat: Long, author: Long): Boolean {
        if (chat != operatorChat || author <= 0L) return false
        if (chat > 0) return chat == author
        return runCatching { bot.getChatAdministrators(ChatId.fromId(chat)).getOrNull()?.any {
            it.user.id == author && !it.user.isBot && it.status in setOf("creator", "administrator")
        } == true }.getOrDefault(false)
    }

    internal fun recipients(): List<Long> {
        if (privacy.currentTerms()?.demo != false || advertising.currentTerms()?.demo != false) return emptyList()
        return advertising.activeRecipients().filter { it > 0 && it != operatorChat && privacy.accepted(it) }
    }

    fun prepare(bot: Bot, message: Message) {
        if (!enabled) {
            bot.sendMessage(ChatId.fromId(message.chat.id), "Рекламная рассылка выключена в панели.")
            return
        }
        val chat = message.chat.id
        val sender = message.from?.takeUnless { it.isBot }?.id ?: return
        val admin = ChatId.fromId(chat)
        if (!allowed(bot, chat, sender)) {
            bot.sendMessage(admin, "Рассылку может подтвердить только администратор чата менеджеров.")
            return
        }
        if (runCatching { advertising.currentTerms() }.getOrNull()?.consentUrl == null) {
            bot.sendMessage(admin, "Рассылка недоступна: сначала настройте отдельное согласие на рекламу в панели.")
            return
        }
        val text = message.text.orEmpty().dropWhile { !it.isWhitespace() }.trim()
            .ifEmpty { message.replyToMessage?.text.orEmpty().trim() }
        if (text.isEmpty() || text.length > 3300) {
            bot.sendMessage(admin, "Напишите /news_message и текст (до 3300 символов), либо отправьте команду ответом на сообщение с готовым текстом.")
            return
        }
        val count = runCatching { recipients().size }.getOrElse {
            bot.sendMessage(admin, "Не удалось проверить согласия. Рассылка не запущена.")
            return
        }
        if (count == 0) {
            bot.sendMessage(admin, "Нет клиентов с действующим согласием на рекламную рассылку.")
            return
        }
        val draft = Draft(UUID.randomUUID().toString(), "Реклама\n\n$text", Instant.now().plusSeconds(600))
        drafts.entries.removeIf { it.value.expires.isBefore(Instant.now()) }
        drafts[sender] = draft
        bot.sendMessage(admin, "Предпросмотр. Сейчас согласий: $count. Отправка начнётся только после подтверждения.\n\n${draft.body}",
            replyMarkup = InlineKeyboardMarkup.create(listOf(listOf(
                InlineKeyboardButton.CallbackData("Отправить рекламу", SEND + draft.id),
                InlineKeyboardButton.CallbackData("Не отправлять", CANCEL + draft.id)))))
    }

    fun confirm(bot: Bot, chat: Long, author: Long, callbackId: String, action: String) {
        if (!enabled) {
            bot.answerCallbackQuery(callbackId, text = "Рекламная рассылка выключена.")
            return
        }
        if (!allowed(bot, chat, author)) {
            bot.answerCallbackQuery(callbackId, text = "Только администратор чата менеджеров может отправлять рекламу.")
            return
        }
        val draft = drafts[author]
        if (draft == null || draft.expires.isBefore(Instant.now()) ||
            action !in setOf(SEND + draft.id, CANCEL + draft.id) || !drafts.remove(author, draft)) {
            bot.answerCallbackQuery(callbackId, text = "Предпросмотр недействителен или уже обработан.")
            return
        }
        if (action.startsWith(CANCEL)) {
            bot.answerCallbackQuery(callbackId, text = "Рассылка отменена.")
            return
        }
        if (!active.compareAndSet(false, true)) {
            bot.answerCallbackQuery(callbackId, text = "Другая рассылка уже идёт.")
            return
        }
        bot.answerCallbackQuery(callbackId, text = "Согласия проверяются перед отправкой.")
        scope.launch {
            val admin = ChatId.fromId(chat)
            val ids = runCatching { recipients() }.getOrElse {
                bot.sendMessage(admin, "Не удалось проверить согласия. Рассылка не запущена.")
                return@launch
            }
            var delivered = 0
            var skipped = 0
            var failed = 0
            for (id in ids) {
                currentCoroutineContext().ensureActive()
                if (privacy.currentTerms()?.demo != false || advertising.currentTerms()?.demo != false ||
                    !advertising.accepted(id) || !privacy.accepted(id)) {
                    skipped++
                    continue
                }
                val result = runCatching {
                    bot.sendMessage(ChatId.fromId(id), draft.body, disableWebPagePreview = true,
                        replyMarkup = InlineKeyboardMarkup.create(listOf(listOf(
                            InlineKeyboardButton.CallbackData("Отписаться от рекламы", PrivacyConsent.AD_WITHDRAW_ASK)))))
                        .getOrNull()
                }.getOrNull()
                if (result != null) delivered++ else failed++
                delay(65)
            }
            bot.sendMessage(admin, "Рассылка завершена. Доставлено: $delivered. Пропущено: $skipped. Не доставлено: $failed.")
        }.invokeOnCompletion { active.set(false) }
    }

    companion object {
        const val PREFIX = "news:"
        private const val SEND = "news:send:"
        private const val CANCEL = "news:cancel:"
    }
}
