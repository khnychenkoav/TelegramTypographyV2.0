package com.azarin.typography.bot

import com.azarin.typography.desktop.ArtworkSlot
import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatClient
import com.azarin.typography.desktop.Metric
import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.desktop.TelegramPicture
import com.azarin.typography.desktop.telegramToken
import com.azarin.typography.services.ModelRole
import com.azarin.typography.state.UserMode
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.entities.Message
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.TelegramFile
import com.github.kotlintelegrambot.network.fold
import kotlinx.coroutines.launch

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
    val delivered = if (isMaxChat(record.client)) {
        maxSender?.invoke(record.client, text, emptyList()) == true
    } else {
        bot.sendMessage(ChatId.fromId(record.client), text).fold({ true }, { false })
    }
    if (!delivered) {
        metrics.add(Metric.DELIVERY_ERRORS)
        return false
    }
    orders.recordEstimate(record.number, price, source)
    archiveMessage(record.client, ChatAuthor.BOT, text)
    if (settings.payment.isEnabled && settings.payment.autoSendOnEstimate) {
        runCatching { sendPaymentForOrder(bot, orders.get(record.number) ?: record, price) }
    }
    return true
}

internal fun ResponseHandler.sendPaymentForOrder(bot: Bot, record: WorkOrder, priceOverride: String? = null): String {
    if (!settings.payment.isEnabled) return "Приём оплаты выключен в настройках."
    val kopecks = com.azarin.typography.services.PaymentGateway.parseRublesToKopecks(priceOverride ?: record.communicatedEstimate)
        ?: return "Укажите точную сумму (не диапазон), чтобы выставить счёт."
    val created = runCatching {
        com.azarin.typography.services.PaymentGateway.createPayment(
            settings.payment, record.code, record.number, kopecks, record.productName()
        )
    }.getOrElse { return "Ошибка создания счёта: ${it.message.orEmpty()}" }
    paymentLedger.record(record.number, record.code, record.client, created)
    val sumText = com.azarin.typography.services.PaymentGateway.formatRubles(kopecks)
    val msg = "💳 Счёт на оплату заказа ${record.code}\nСумма: $sumText\n\nНажмите кнопку ниже для оплаты:"
    val delivered = if (isMaxChat(record.client)) {
        maxSender?.invoke(record.client, msg, listOf(listOf(MaxButton("💳 Оплатить $sumText", url = created.payUrl)))) == true
    } else {
        val kb = InlineKeyboardMarkup.create(listOf(listOf(InlineKeyboardButton.Url("💳 Оплатить $sumText", created.payUrl))))
        bot.sendMessage(ChatId.fromId(record.client), msg, replyMarkup = kb).fold({ true }, { false })
    }
    if (!delivered) return "Счёт создан, но не удалось отправить ссылку клиенту."
    archiveMessage(record.client, ChatAuthor.BOT, "$msg\n${created.payUrl}")
    return "Счёт на $sumText отправлен клиенту."
}

internal fun ResponseHandler.pollPendingPayments(bot: Bot) {
    if (!settings.payment.isEnabled) return
    for (p in paymentLedger.pending()) {
        val next = runCatching { com.azarin.typography.services.PaymentGateway.checkStatus(settings.payment, p) }
            .getOrDefault(com.azarin.typography.services.PaymentStatus.PENDING)
        if (next == com.azarin.typography.services.PaymentStatus.PENDING) continue
        paymentLedger.markStatus(p.id, next)
        if (next == com.azarin.typography.services.PaymentStatus.PAID) {
            val sumText = com.azarin.typography.services.PaymentGateway.formatRubles(p.amountKopecks)
            val clientMsg = "✅ Оплата $sumText по заказу ${p.orderCode} получена! Передаём заказ в работу."
            if (isMaxChat(p.clientId)) maxSender?.invoke(p.clientId, clientMsg, emptyList())
            else bot.sendMessage(ChatId.fromId(p.clientId), clientMsg)
            archiveMessage(p.clientId, ChatAuthor.BOT, clientMsg)
            inbox.post(bot, p.clientId, "✅ Поступила онлайн-оплата $sumText по заказу ${p.orderCode} (${p.provider.title}).")
            orders.get(p.orderNumber)?.takeIf { !it.status.closed }?.let { rec ->
                if (rec.status == OrderStatus.NEW || rec.status == OrderStatus.WAITING_CLIENT) {
                    orders.setPanelStatus(rec.number, rec.updatedAt, rec.status, OrderStatus.CONFIRMED)
                }
            }
        }
    }
}

internal fun ResponseHandler.handleVoiceMessage(env: com.github.kotlintelegrambot.dispatcher.handlers.MessageHandlerEnvironment, chatId: Long, fileId: String) {
    val vs = voiceService
    if (vs == null || !settings.voice.enabled || !vs.isInstalled(settings.voice.model)) {
        sendOrEditMessage(env.bot, chatId, "Голосовые сообщения сейчас не подключены. Напишите, пожалуйста, текстом.",
            keyboardFactory.aiChat(), editPrevious = false, markdown = false)
        return
    }
    env.bot.sendMessage(ChatId.fromId(chatId), "🎤 Распознаю голосовое сообщение…")
    scope.launch {
        val transcript = runCatching {
            val secret = telegramToken(settings.token) ?: return@runCatching null
            val bytes = downloadTelegramFileBytes(apiAddress, secret, fileId) ?: return@runCatching null
            vs.transcribe(bytes, "voice.ogg", settings.voice)
        }.getOrNull()
        if (transcript.isNullOrBlank()) {
            sendOrEditMessage(env.bot, chatId, "Не удалось разобрать голосовое сообщение. Напишите, пожалуйста, текстом.",
                keyboardFactory.aiChat(), editPrevious = false, markdown = false)
            return@launch
        }
        archive.append(chatId, ChatAuthor.CLIENT, "🎤 $transcript")
        env.bot.sendMessage(ChatId.fromId(chatId), "🎤 Распознано: «$transcript»")
        if (support.isOpen(chatId)) {
            deliver(env.bot, chatId, "🎤 Голосовое от клиента · ${displayName(chatId)}\n\n$transcript")
        } else {
            val role = if (models.select(ModelRole.SMART) != null) ModelRole.SMART else ModelRole.FAST
            requestAi(env.bot, chatId, transcript, role)
        }
    }
}

internal fun downloadTelegramFileBytes(apiAddress: String, secret: String, fileId: String): ByteArray? = runCatching {
    val host = apiAddress.trimEnd('/')
    val http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build()
    val infoReq = java.net.http.HttpRequest.newBuilder(java.net.URI.create("$host/bot$secret/getFile?file_id=$fileId"))
        .timeout(java.time.Duration.ofSeconds(12)).GET().build()
    val infoBody = http.send(infoReq, java.net.http.HttpResponse.BodyHandlers.ofString()).body()
    val filePath = Regex("\"file_path\"\\s*:\\s*\"([^\"]+)\"").find(infoBody)?.groupValues?.get(1) ?: return null
    val dlReq = java.net.http.HttpRequest.newBuilder(java.net.URI.create("$host/file/bot$secret/$filePath"))
        .timeout(java.time.Duration.ofSeconds(30)).GET().build()
    val dlResp = http.send(dlReq, java.net.http.HttpResponse.BodyHandlers.ofByteArray())
    if (dlResp.statusCode() in 200..299) dlResp.body() else null
}.getOrNull()

internal fun ResponseHandler.sendQuickReplyToClient(bot: Bot, client: Long, text: String): Boolean {
    return if (isMaxChat(client)) {
        maxSender?.invoke(client, "Менеджер:\n\n$text", emptyList()) == true
    } else {
        bot.sendMessage(ChatId.fromId(client), "Менеджер:\n\n$text", replyMarkup = keyboardFactory.customerSupport())
            .fold({ true }, { false })
    }
}

internal fun ResponseHandler.sendOrderNotice(bot: Bot, order: WorkOrder, text: String): Boolean {
    if (isMaxChat(order.client)) {
        return maxSender?.invoke(order.client, text, emptyList()) == true
    }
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
