package com.azarin.typography.bot

import com.azarin.typography.desktop.ArtworkSlot
import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatClient
import com.azarin.typography.desktop.Metric
import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.desktop.TelegramPicture
import com.azarin.typography.state.UserMode
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.Message
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.TelegramFile
import com.github.kotlintelegrambot.network.fold

internal fun ResponseHandler.sendOrEditMessage(
    bot: Bot,
    chatId: Long,
    text: String,
    replyMarkup: InlineKeyboardMarkup?,
    editPrevious: Boolean = true,
    markdown: Boolean = false
): Boolean = synchronized(deliveryGuard(chatId)) {
    val parse = if (markdown) ParseMode.MARKDOWN else null
    val session = sessionManager.getSession(chatId)
    val messageIdToEdit = session.lastBotMessageId?.takeIf {
        editPrevious && !session.lastBotMessageWasPhoto && it > session.lastClientMessageId
    }

    var finalMessageId: Long? = null

    if (messageIdToEdit != null) {
        bot.editMessageText(
            chatId = ChatId.fromId(chatId),
            messageId = messageIdToEdit,
            text = text,
            replyMarkup = replyMarkup,
            parseMode = parse
        ).fold(
            { finalMessageId = messageIdToEdit },
            { error ->
                logger.warn("Не удалось отредактировать сообщение $messageIdToEdit: $error. Отправляю новое.")
                bot.sendMessage(
                    chatId = ChatId.fromId(chatId),
                    text = text,
                    replyMarkup = replyMarkup,
                    parseMode = null
                ).fold(
                    { newMessage -> finalMessageId = newMessage.messageId },
                    { metrics.add(Metric.DELIVERY_ERRORS) }
                )
            }
        )
    } else {
        bot.sendMessage(
            chatId = ChatId.fromId(chatId),
            text = text,
            replyMarkup = replyMarkup,
            parseMode = parse
        ).fold(
            { newMessage -> finalMessageId = newMessage.messageId },
            { metrics.add(Metric.DELIVERY_ERRORS) }
        )
    }

    finalMessageId?.let {
        sessionManager.updateMessage(chatId, session, it)
        archiveMessage(chatId, ChatAuthor.BOT, text)
    }
    finalMessageId != null
}

internal fun ResponseHandler.archiveClient(message: Message) {
    if (message.chat.type != "private") return
    val user = message.from ?: return
    val name = listOfNotNull(user.firstName, user.lastName).joinToString(" ")
    rememberAttachment(message.chat.id, message)
    val content = message.text ?: listOfNotNull(
        message.document?.let { "Файл: ${it.fileName ?: "документ"}" }
            ?: if (message.photo.isNullOrEmpty()) "Вложение Telegram" else "Фото",
        message.caption
    ).joinToString("\n")
    archiveMessage(message.chat.id, ChatAuthor.CLIENT, content, ChatClient(message.chat.id, name, user.username.orEmpty()))
}

internal fun ResponseHandler.rememberAttachment(chat: Long, message: Message) {
    val caption = message.caption.orEmpty()
    val prototype = message.from?.id == botId && caption.startsWith("Первый визуальный прототип")
    if (message.from?.id == botId && !prototype) return
    val file = message.document?.let {
        TelegramAttachment(message.messageId, it.fileId, it.fileName ?: "document", "Файл", message.caption.orEmpty())
    } ?: message.photo?.lastOrNull()?.let {
        val name = if (prototype) "prototype" else "photo"
        TelegramAttachment(
            message.messageId,
            it.fileId,
            "$name-${message.messageId}.jpg",
            if (prototype) "Прототип" else "Фото",
            caption
        )
    }
    if (file != null) runCatching {
        if (attachments.find(orders.scope, chat, message.messageId) == null)
            attachments.store(orders.scope, chat, file.copy(at = message.date.toLong() * 1000))
    }.onFailure { journal.warning("Вложения", "Не удалось записать файл в архив.") }
}

internal fun ResponseHandler.archiveMessage(chatId: Long, author: ChatAuthor, body: String, client: ChatClient? = null) {
    runCatching { archive.append(chatId, author, body, client) }.onFailure {
        logger.warn("Не удалось сохранить сообщение в локальную историю.")
    }
}

internal fun ResponseHandler.displayName(chatId: Long): String {
    val profile = archive.profile(chatId)
    return profile?.preferredName ?: likelyName(profile?.name.orEmpty()) ?: "Клиент"
}

internal fun ResponseHandler.telegramUsername(chatId: Long): String? =
    archive.profile(chatId)?.username?.takeIf(String::isNotBlank)?.let { orderContact("@$it") }

internal fun ResponseHandler.rememberName(chatId: Long, name: String) {
    runCatching { archive.rememberName(chatId, name) }.onSuccess { askedName.remove(chatId) }
        .onFailure { logger.warn("Не удалось сохранить имя для обращения.") }
}

internal fun ResponseHandler.showMainMenu(bot: Bot, chatId: Long, editPrevious: Boolean = true) {
    sendArtworkOrText(
        bot,
        chatId,
        ArtworkSlot.HOME,
        "${settings.shop}\n\n${settings.greeting}",
        keyboardFactory.buildMainMenu(),
        editPrevious,
        markdown = false
    )
}

internal fun ResponseHandler.startLlmChat(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)
    if (session.mode != UserMode.LLM_CHAT) {
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.LLM_CHAT))
    }
    sendArtworkOrText(
        bot,
        chatId,
        ArtworkSlot.AI,
        "Расскажите, что хотите напечатать или узнать. Можно написать своими словами — я уточню детали и при необходимости соберу заявку.",
        keyboardFactory.aiChat(),
        editPrevious = false,
        markdown = false
    )
}

internal fun ResponseHandler.sendArtworkOrText(
    bot: Bot,
    chatId: Long,
    slot: ArtworkSlot,
    text: String,
    replyMarkup: InlineKeyboardMarkup?,
    editPrevious: Boolean = true,
    markdown: Boolean = false
) {
    val photo = picture(slot)
    if (photo == null) sendOrEditMessage(bot, chatId, text, replyMarkup, editPrevious, markdown)
    else sendPhotoMessage(bot, chatId, slot, text, replyMarkup, markdown, photo)
}

internal fun ResponseHandler.sendEstimate(bot: Bot, record: WorkOrder, raw: String, source: String): Boolean {
    val price = rubleEstimate(raw) ?: return false
    val text = "${record.code}. Ориентировочная стоимость заказа: $price ₽."
    if (!bot.sendMessage(ChatId.fromId(record.client), text).fold({ true }, { false })) {
        metrics.add(Metric.DELIVERY_ERRORS)
        return false
    }
    orders.recordEstimate(record.number, price, source)
    archiveMessage(record.client, ChatAuthor.BOT, text)
    return true
}

internal fun ResponseHandler.sendOrderNotice(bot: Bot, order: WorkOrder, text: String): Boolean {
    val slot = when (order.status) {
        OrderStatus.CONFIRMED -> ArtworkSlot.CONFIRMED
        OrderStatus.PRODUCTION -> ArtworkSlot.PRODUCTION
        OrderStatus.READY -> ArtworkSlot.READY
        OrderStatus.COMPLETED -> ArtworkSlot.COMPLETED
        OrderStatus.CANCELLED -> ArtworkSlot.CANCELLED
        else -> null
    }
    val destination = ChatId.fromId(order.client)
    val photo = slot?.takeIf { text.length <= 1024 }?.let(::picture)
    if (photo != null && bot.sendPhoto(destination, TelegramFile.ByByteArray(photo.bytes, photo.filename), caption = text)
            .first?.body()?.result != null
    ) return true
    return bot.sendMessage(destination, text).fold({ true }, { false })
}

internal fun ResponseHandler.sendPhotoMessage(
    bot: Bot,
    chatId: Long,
    artworkSlot: ArtworkSlot,
    text: String,
    replyMarkup: InlineKeyboardMarkup?,
    markdown: Boolean = false,
    photo: TelegramPicture? = picture(artworkSlot)
) {
    val session = sessionManager.getSession(chatId)
    if (photo != null) {
        val fitsCaption = text.length <= 1024
        var photoId: Long? = null
        bot.sendPhoto(
            chatId = ChatId.fromId(chatId),
            photo = TelegramFile.ByByteArray(photo.bytes, photo.filename),
            caption = text.takeIf { fitsCaption },
            replyMarkup = replyMarkup.takeIf { fitsCaption },
            parseMode = ParseMode.MARKDOWN.takeIf { markdown }
        ).fold({ photoId = it?.result?.messageId }, {})
        val sentId = photoId
        if (sentId != null && fitsCaption) {
            sessionManager.updateMessage(chatId, session, sentId, photo = true)
            archiveMessage(chatId, ChatAuthor.BOT, text)
            return
        }
    }
    sendOrEditMessage(bot, chatId, text, replyMarkup, editPrevious = false, markdown = markdown)
}
