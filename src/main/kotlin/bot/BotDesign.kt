package com.azarin.typography.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.TelegramFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.azarin.typography.processing.LlmJob
import com.azarin.typography.state.CreativeOrderData
import com.azarin.typography.state.LimitType
import com.azarin.typography.state.UserMode
import com.azarin.typography.desktop.ArtworkSlot
import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.Metric
import com.azarin.typography.desktop.diagnosticReason
import com.azarin.typography.services.ModelRole

private val imageRevision = Regex("""(?iuU)\b(?:передел|измен|исправ|добав|убери|убрать|в центр|на фон|фон|текстур|подпись|надпис|цвет|стил|композиц|постер|макет|картин|прототип|изображ|логотип|эскиз|шрифт|обложк|открытк|иллюстрац)\p{L}*""")
private val notImageRevision = Regex("""(?iuU)\b(?:цена|цены|цену|стоимост|стоить|сколько|поч[её]м|тираж|штук|шт|заказ|менеджер|оплат|достав|срок|статус)\p{L}*""")
private val printSpecOnly = Regex("""(?iuU)\b(?:плотност\p{L}*|ламинац\p{L}*|мелованн\p{L}*|глянцев\p{L}*\s+бумаг\p{L}*|матов\p{L}*\s+бумаг\p{L}*|пл[её]нк\p{L}*)\b""")
private val visualTextureCue = Regex("""(?iuU)\b(?:фон|текстур\p{L}*|стил\p{L}*|как\s+крафт|под\s+крафт|эффект\p{L}*|рисун\p{L}*|выгляд\p{L}*)\b""")

internal fun looksLikeImageRevision(text: String): Boolean {
    if (!imageRevision.containsMatchIn(text)) return false
    if (notImageRevision.containsMatchIn(text)) return false
    if (printSpecOnly.containsMatchIn(text) && !visualTextureCue.containsMatchIn(text)) return false
    return true
}

internal fun ResponseHandler.startImageGeneration(bot: Bot, chatId: Long) {
    if (models.imageService == null) {
        noImageProvider(bot, chatId)
        return
    }
    sessionManager.updateSession(chatId, sessionManager.getSession(chatId).copy(mode = UserMode.AWAITING_IMAGE_GENERATION_PROMPT))
    sendArtworkOrText(bot, chatId, ArtworkSlot.DESIGN, plainAiText(textProvider.get("image_gen.prompt")),
        keyboardFactory.buildBackToMainMenuKeyboard(), editPrevious = false, markdown = false)
}

private fun ResponseHandler.noImageProvider(bot: Bot, chatId: Long) {
    val buttons = if (sessionManager.getSession(chatId).mode == UserMode.LLM_CHAT) keyboardFactory.aiChat()
        else keyboardFactory.buildMainMenu()
    sendOrEditMessage(bot, chatId, "Генерация изображений сейчас недоступна. Я могу помочь придумать идею или описать, как может выглядеть дизайн.",
        buttons, editPrevious = false, markdown = false)
}

internal fun ResponseHandler.requestDesign(bot: Bot, chatId: Long, text: String) {
    val trace = audit.request(orders.scope, chatId, "Визуальный прототип", redactLookupData(text.take(2600)))
    if (models.imageService == null) {
        trace("Генерация недоступна", "В панели не подключена модель изображений.")
        noImageProvider(bot, chatId)
        return
    }
    val session = sessionManager.getSession(chatId)
    val archived = archive.read(chatId, 24).first
        .filter { it.author == ChatAuthor.CLIENT && it.utc >= session.contextClearedAt }
        .map { it.text }
        .filterNot { it.trim() == text.trim() }
    val dialogTurns = synchronized(session.conversationHistory) { session.conversationHistory.toList() }
    val context = (archived + dialogTurns.map { it.first }).distinct()
    val request = redactLookupData(text.take(1200))
    val earlier = (context.take(3) + context.takeLast(10)).distinct()
        .filterNot { it.startsWith("/") }.map { redactLookupData(it).take(450) }
    val assistantSummary = dialogTurns.takeLast(4).mapNotNull { (_, botReply) ->
        botReply.takeIf { it.isNotBlank() && !it.startsWith("Отправил первый визуальный") }
            ?.let { redactLookupData(it).take(350) }
    }
    val project = ProjectFacts.read(text, context.takeLast(16))
    val material = when (project.material) {
        MaterialChoice.FILM -> "самоклеящаяся пленка"
        MaterialChoice.BANNER -> "баннерная ткань"
        MaterialChoice.PAPER -> "бумага"
        null -> null
    }
    val facts = listOfNotNull(
        project.product?.let { "Изделие: ${it.title}" },
        project.quantity?.let { "Тираж: $it" },
        project.format()?.first?.let { "Формат: $it" },
        material?.let { "Материал: $it" },
        project.budget?.let { "Бюджет: $it ₽" }
    ).joinToString("\n")
    rememberTurn(chatId, session.conversationHistory, text, "Клиент попросил визуальный прототип. Продолжайте учитывать изделие, условия заказа и параметры печати из предыдущих реплик.")
    val designContext = listOfNotNull(facts.takeIf(String::isNotBlank)).flatMap { it.lines() } + earlier
    val available = models.select(ModelRole.SMART)
    if (available == null) {
        generateDesign(bot, chatId, visualPrompt(null, request, designContext), fromConsultation = true, trace = trace)
        return
    }
    val prompt = designBriefInstructions +
        (if (facts.isNotBlank()) "\n\nФакты проекта:\n$facts" else "") +
        earlier.takeIf(List<String>::isNotEmpty)?.joinToString("\n", "\n\nСообщения клиента по проекту:\n").orEmpty() +
        assistantSummary.takeIf(List<String>::isNotEmpty)?.joinToString("\n", "\n\nСогласованные детали из ответов консультанта:\n").orEmpty()
    val accepted = jobQueue.submit(LlmJob(chatId, prompt, emptyList(), request, ModelRole.SMART,
        isCurrent = { sessionManager.getSession(chatId).let {
            it.lastClientMessageId == session.lastClientMessageId && it.contextClearedAt == session.contextClearedAt
        } }, trace = trace) { answer ->
        generateDesign(bot, chatId, visualPrompt(answer, request, designContext), fromConsultation = true, trace = trace)
    })
    if (!accepted) {
        sendOrEditMessage(bot, chatId, "Сейчас обрабатываю другие запросы. Попробуйте попросить прототип чуть позже.",
            keyboardFactory.aiChat(), editPrevious = false, markdown = false)
    }
}

internal fun ResponseHandler.generateDesign(bot: Bot, chatId: Long, prompt: String, fromConsultation: Boolean,
    trace: (String, String) -> Unit = audit.request(orders.scope, chatId, "Визуальный прототип", redactLookupData(prompt.take(2600)))
) {
    val model = models.imageService ?: run { noImageProvider(bot, chatId); return }
    val previous = sessionManager.getSession(chatId)
    val buttons = if (fromConsultation && previous.mode == UserMode.LLM_CHAT) keyboardFactory.aiChat() else keyboardFactory.buildMainMenu()
    if (!requestLimiter.isAllowed(chatId, LimitType.IMAGE_GENERATION)) {
        trace("Лимит генерации", "Суточная квота клиента исчерпана. Модель изображений не вызвана.")
        sendOrEditMessage(bot, chatId, textProvider.get("image_gen.limit_reached"), buttons, editPrevious = false)
        return
    }
    val creativeOrder = CreativeOrderData(imagePrompt = prompt)
    trace("Запрос к модели изображений", redactLookupData(prompt.take(1600)))
    sessionManager.updateSession(chatId, previous.copy(
        mode = if (fromConsultation) previous.mode else UserMode.MAIN_MENU, creativeOrder = creativeOrder
    ))
    sendOrEditMessage(bot, chatId, "Готовлю первый визуальный прототип. Это займёт немного времени.", null,
        editPrevious = false, markdown = false)
    val progress = sessionManager.getSession(chatId)
    val progressMessage = progress.lastBotMessageId
    val progressClientMessage = progress.lastClientMessageId

    scope.launch {
        val image = try {
            model.generateImage(prompt) { usage.tokens(orders.scope, chatId, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            journal.error("Изображения", diagnosticReason(error))
            null
        }
        if (image != null) usage.image(orders.scope, chatId)
        val afterWork = sessionManager.getSession(chatId)
        if (afterWork.creativeOrder !== creativeOrder || afterWork.contextClearedAt != previous.contextClearedAt) return@launch
        if (image == null) {
            trace("Ошибка генерации", "Модель не вернула изображение.")
            metrics.add(Metric.AI_ERRORS)
            sendOrEditMessage(bot, chatId, "Не получилось создать прототип. Попробуйте чуть позже или напишите, как хотите уточнить идею.",
                buttons, editPrevious = false, markdown = false)
            return@launch
        }
        val caption = "Первый визуальный прототип по вашему запросу. Можно уточнить стиль, цвет или композицию."
        val ownsControls = afterWork.lastClientMessageId == progressClientMessage &&
            afterWork.lastBotMessageId == progressMessage
        val sent = bot.sendPhoto(ChatId.fromId(chatId), TelegramFile.ByByteArray(image, "generated_idea.png"),
            caption = caption, replyMarkup = keyboardFactory.buildAfterImageGenMenu().takeIf { ownsControls }).first?.body()?.result
        if (sent == null) {
            trace("Ошибка доставки", "Изображение создано, Telegram его не принял.")
            metrics.add(Metric.DELIVERY_ERRORS)
            sendOrEditMessage(bot, chatId, "Прототип готов, но Telegram не принял изображение. Попробуйте чуть позже.",
                buttons, editPrevious = false, markdown = false)
            return@launch
        }
        val current = sessionManager.getSession(chatId)
        sent.photo?.lastOrNull()?.let {
            runCatching { attachments.store(orders.scope, chatId, com.azarin.typography.desktop.TelegramAttachment(
                sent.messageId, it.fileId, "prototype-${sent.messageId}.jpg", "Прототип", prompt.take(350)
            )) }.onFailure { journal.warning("Вложения", "Не удалось записать прототип в архив.") }
        }
        if (current.creativeOrder !== creativeOrder) return@launch
        creativeOrder.generatedImageId = sent.photo?.lastOrNull()?.fileId
        val keepNewControls = !ownsControls || current.lastClientMessageId != progressClientMessage ||
            current.lastBotMessageId != progressMessage
        sessionManager.updateSession(chatId, current.copy(
            mode = when {
                keepNewControls -> current.mode
                !fromConsultation -> UserMode.IMAGE_GEN_AWAITING_ACTION
                current.mode == UserMode.MAIN_MENU -> UserMode.LLM_CHAT
                else -> current.mode
            },
            lastBotMessageId = if (keepNewControls) current.lastBotMessageId else sent.messageId,
            lastBotMessageWasPhoto = !keepNewControls || current.lastBotMessageWasPhoto
        ))
        archiveMessage(chatId, ChatAuthor.BOT, caption)
        trace("Прототип отправлен", caption)
        if (sessionManager.getSession(chatId).mode == UserMode.LLM_CHAT) rememberTurn(chatId, current.conversationHistory,
            "Запрос на прототип", "Отправил первый визуальный прототип. Описание: ${prompt.take(500)}")
    }
}

internal fun ResponseHandler.startCreativeOrderSurvey(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)
    val currentOrder = session.creativeOrder ?: run {
        logger.error("CreativeOrderData не найден в сессии для chatId: $chatId")
        return
    }
    val cleanOrder = CreativeOrderData(
        imagePrompt = currentOrder.imagePrompt,
        generatedImageId = currentOrder.generatedImageId
    )

    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.IMAGE_GEN_AWAITING_PRODUCT,
        creativeOrder = cleanOrder
    ))

    sendOrEditMessage(
        bot,
        chatId,
        textProvider.get("creative_order.prompt_product"),
        keyboardFactory.buildBackToMainMenuKeyboard()
    )
}

internal fun ResponseHandler.handleCreativeOrderProduct(bot: Bot, chatId: Long, productType: String) {
    val session = sessionManager.getSession(chatId)
    session.creativeOrder?.productType = productType
    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.IMAGE_GEN_AWAITING_QUANTITY
    ))
    sendOrEditMessage(
        bot,
        chatId,
        textProvider.get("creative_order.prompt_quantity"),
        null,
        editPrevious = false
    )
}

internal fun ResponseHandler.handleCreativeOrderQuantity(bot: Bot, chatId: Long, quantityText: String) {
    val quantity = quantityText.toIntOrNull()
    if (quantity == null || quantity <= 0) {
        sendOrEditMessage(bot, chatId, textProvider.get("calc.error.invalid_number"), null, editPrevious = false)
        return
    }

    val session = sessionManager.getSession(chatId)
    session.creativeOrder?.quantity = quantity
    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.IMAGE_GEN_AWAITING_COMMENTS
    ))
    sendOrEditMessage(
        bot,
        chatId,
        textProvider.get("creative_order.prompt_comments"),
        null,
        editPrevious = false
    )
}

internal fun ResponseHandler.handleCreativeOrderComments(bot: Bot, chatId: Long, comments: String) {
    val session = sessionManager.getSession(chatId)
    session.creativeOrder?.comments = comments
    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.IMAGE_GEN_AWAITING_CONFIRMATION
    ))

    val orderData = session.creativeOrder ?: return
    sendOrEditMessage(bot, chatId, "Проверьте заявку\n\n${orderData.productType} · ${orderData.quantity} шт.\n${orderData.comments.orEmpty()}",
        keyboardFactory.buildCreativeOrderConfirmationMenu(), markdown = false)
}

internal fun ResponseHandler.submitCreativeOrderToOperator(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)
    val order = session.creativeOrder ?: return
    if (session.mode != UserMode.IMAGE_GEN_AWAITING_CONFIRMATION) return
    val details = "Заявка на дизайн\n\n" +
        "Идея: ${order.imagePrompt}\nПродукт: ${order.productType}\nКоличество: ${order.quantity}\nКомментарий: ${order.comments.orEmpty()}"
    beginOrder(bot, chatId, PendingOrder(details, order.generatedImageId, title = order.productType ?: "Дизайн"))
}
