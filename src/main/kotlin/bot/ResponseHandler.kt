package org.example.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.dispatcher.handlers.CallbackQueryHandlerEnvironment
import com.github.kotlintelegrambot.dispatcher.handlers.CommandHandlerEnvironment
import com.github.kotlintelegrambot.dispatcher.handlers.TextHandlerEnvironment
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.network.fold
import com.github.kotlintelegrambot.dispatcher.handlers.MessageHandlerEnvironment
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.TelegramFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.example.analysis.CannedResponses
import org.example.analysis.ComplexityAnalyzer
import org.example.calculation.CalculatorService
import org.example.calculation.PriceListProvider
import org.example.calculation.models.CalculationResult
import org.example.processing.BroadcastService
import org.example.processing.JobQueue
import org.example.processing.LlmJob
import org.example.state.CalculationData
import org.example.state.CreativeOrderData
import org.example.state.LimitType
import org.example.state.RequestLimiter
import org.example.state.SessionManager
import org.example.state.UserMode
import org.example.state.UserRepository
import org.example.state.UserSession
import org.example.desktop.AppSettings
import org.example.desktop.ChatArchive
import org.example.desktop.ChatAuthor
import org.example.desktop.ChatClient
import org.example.desktop.CustomPriceItem
import org.example.desktop.telegramToken
import com.github.kotlintelegrambot.entities.Message
import org.example.desktop.Metric
import org.example.desktop.Metrics
import org.example.services.ModelRole
import org.example.services.ModelRouter
import kotlinx.coroutines.cancel
import org.example.utils.TextProvider
import org.slf4j.LoggerFactory
import java.text.DecimalFormat


class ResponseHandler(
    private val sessionManager: SessionManager,
    private val textProvider: TextProvider,
    private val jobQueue: JobQueue,
    private val calculatorService: CalculatorService,
    private val priceListProvider: PriceListProvider,
    private val complexityAnalyzer: ComplexityAnalyzer,
    private val userRepository: UserRepository,
    private val broadcastService: BroadcastService,
    private val settings: AppSettings,
    private val models: ModelRouter,
    private val metrics: Metrics,
    customItems: List<CustomPriceItem>,
    private val archive: ChatArchive,
) : AutoCloseable {
    private val operatorChat = settings.operatorChat
    private val botId = telegramToken(settings.token)?.substringBefore(':')?.toLongOrNull()
    private val flows = FlowHandler(settings.flows)
    private val customPrices = CustomPriceHandler(customItems)
    override fun close() = scope.cancel()

    private val logger = LoggerFactory.getLogger(javaClass)
    private val keyboardFactory = KeyboardFactory(textProvider, priceListProvider, settings.flows.isNotEmpty(), models.imageService != null,
        models.select(ModelRole.SMART) != null, customItems.isNotEmpty())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        const val MAX_WORDS_FOR_CANNED = 5
        const val MIN_WORDS_FOR_EXPERT = 7
        const val EXPERT_COMPLEXITY_THRESHOLD = 8
    }

    private fun sendOrEditMessage(
        bot: Bot,
        chatId: Long,
        text: String,
        replyMarkup: InlineKeyboardMarkup?,
        editPrevious: Boolean = true,
        markdown: Boolean = true
    ) {
        val parse = if (markdown) ParseMode.MARKDOWN else null
        val session = sessionManager.getSession(chatId)
        val messageIdToEdit = if (editPrevious) session.lastBotMessageId else null

        var finalMessageId: Long? = null

        if (messageIdToEdit != null) {
            bot.editMessageText(
                chatId = ChatId.fromId(chatId),
                messageId = messageIdToEdit,
                text = text,
                replyMarkup = replyMarkup,
                parseMode = parse
            ).fold(
                {
                    finalMessageId = messageIdToEdit
                },
                { error ->
                    logger.warn("Не удалось отредактировать сообщение $messageIdToEdit: $error. Отправляю новое.")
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
    }

    private fun escapeMarkdownV1(text: String): String {
        return text
            .replace("_", "\\_")
            .replace("*", "\\*")
            .replace("`", "\\`")
            .replace("[", "\\[")
    }

    fun onStartCommand(env: CommandHandlerEnvironment) {
        val chatId = env.message.chat.id
        val user = env.message.from ?: return
        if (chatId != operatorChat) userRepository.addUser(chatId)
        flows.clear(chatId)
        customPrices.clear(chatId)
        archiveClient(env.message)
        sessionManager.updateSession(chatId, UserSession(userId = user.id, name = user.firstName, mode = UserMode.MAIN_MENU))
        showMainMenu(env.bot, chatId, editPrevious = false)
    }

    fun onChatIdCommand(env: CommandHandlerEnvironment) {
        env.bot.sendMessage(ChatId.fromId(env.message.chat.id), "ID этого чата: ${env.message.chat.id}")
    }

    fun onNewsMessageCommand(env: CommandHandlerEnvironment) {
        val chatId = env.message.chat.id
        if (chatId != operatorChat) {
            logger.warn("Попытка вызова /news_message от не-оператора: {}", chatId)
            env.bot.sendMessage(ChatId.fromId(chatId), "Эта команда доступна только администратору.")
            return
        }

        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.AWAITING_NEWS_MESSAGE))
        val updatedSession = sessionManager.getSession(chatId)
        logger.info("Оператор {} переведен в режим {}. Проверка: {}", chatId, UserMode.AWAITING_NEWS_MESSAGE, updatedSession.mode)
        env.bot.sendMessage(
            chatId = ChatId.fromId(chatId),
            text = "Готов принять сообщение для рассылки. Отправьте его следующим сообщением (текст, фото с подписью и т.д.).\n\nДля отмены введите /cancel"
        )
    }

    fun onCancelCommand(env: CommandHandlerEnvironment) {
        val chatId = env.message.chat.id
        val session = sessionManager.getSession(chatId)
        if (session.mode == UserMode.AWAITING_NEWS_MESSAGE) {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU))
            env.bot.sendMessage(ChatId.fromId(chatId), "Рассылка отменена.")
        }
        if (env.message.chat.type == "private") onStartCommand(env)
    }

    fun handleAnyMessage(env: MessageHandlerEnvironment) {
        val message = env.message
        val chatId = env.message.chat.id
        if (chatId != operatorChat) metrics.add(Metric.MESSAGES)
        if (chatId != operatorChat) userRepository.addUser(chatId)
        val current = sessionManager.getSession(chatId)
        if (current.userId == 0L) sessionManager.updateSession(
            chatId, current.copy(userId = message.from?.id ?: chatId, name = message.from?.firstName)
        )
        val bot = env.bot

        val session = sessionManager.getSession(chatId)

        if (chatId == operatorChat) {
            logger.info("Сообщение от оператора. Текущий режим: {}", session.mode)
            val repliedToMessage = message.replyToMessage
            if (repliedToMessage != null) {
                val originalMessageText = repliedToMessage.text ?: repliedToMessage.caption ?: ""
                val userId = if (repliedToMessage.from?.id == botId && botId != null) parseUserIdFromMessage(originalMessageText) else null

                if (userId != null) {
                    val operatorText = message.text
                    if (operatorText != null) {
                        val delivered = bot.sendMessage(
                            ChatId.fromId(userId), "Ответ менеджера:\n\n$operatorText".take(4096)
                        ).fold({ true }, { false })
                        if (delivered) archiveMessage(userId, ChatAuthor.OPERATOR, operatorText)
                        else metrics.add(Metric.DELIVERY_ERRORS)
                        bot.sendMessage(
                            chatId = ChatId.fromId(chatId),
                            text = if (delivered) "Ответ доставлен." else "Telegram не доставил ответ.",
                            replyToMessageId = message.messageId
                        )
                    }
                    return
                }
            }
        }

        if (session.mode == UserMode.AWAITING_NEWS_MESSAGE && chatId == operatorChat) {
            logger.info("Поймано сообщение для рассылки от оператора {}.", chatId)
            broadcastService.startBroadcast(env.message, env.bot)
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU))
            logger.info("Оператор {} возвращен в режим {}", chatId, UserMode.MAIN_MENU)
            return
        }

        if (env.message.chat.type != "private") return
        archiveClient(message)
        if (env.message.text != null) {
            onTextMessage(env.toTextHandlerEnvironment())
        } else {
            onFileReceived(env)
        }
    }

    fun onTextMessage(env: TextHandlerEnvironment) {
        val chatId = env.message.chat.id
        val text = env.message.text.orEmpty()
        if (flows.text(chatId, text) { body, buttons -> showFlow(env.bot, chatId, body, buttons) }) return
        if (customPrices.text(chatId, text, { body, buttons -> showFlow(env.bot, chatId, body, buttons) }) {
            metrics.add(Metric.QUOTES)
        }) return
        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(lastUserTextMessage = text))

        when (session.mode) {
            UserMode.AWAITING_NAME -> handleNameInput(env, text)
            UserMode.MAIN_MENU, UserMode.LLM_CHAT -> {
                settings.faqs.firstOrNull { it.matches(text) }?.let {
                    metrics.add(Metric.FAQ)
                    sendOrEditMessage(env.bot, chatId, it.answer, keyboardFactory.buildAfterCannedResponseMenu(),
                        editPrevious = false, markdown = false)
                    return
                }
                val wordCount = text.split(Regex("\\s+")).count()
                if (settings.originalFaqs && wordCount <= MAX_WORDS_FOR_CANNED) {
                    val cannedResponse = CannedResponses.findResponse(text)
                    if (cannedResponse != null) {
                        metrics.add(Metric.FAQ)
                        sendOrEditMessage(env.bot, chatId, cannedResponse, keyboardFactory.buildAfterCannedResponseMenu(), editPrevious = false)
                        return
                    }
                }

                handleLlmChat(env, text)
            }
            UserMode.AWAITING_OPERATOR_QUERY -> handleOperatorQuery(env, text)
            UserMode.CALC_AWAITING_QUANTITY -> handleQuantitySelected(env.bot, chatId, text)
            UserMode.CALC_AWAITING_DIMENSIONS -> handleDimensionsSelected(env.bot, chatId, text)
            UserMode.CALC_AWAITING_AI_ESTIMATION ->
                requestAi(env.bot, chatId, text, ModelRole.SMART)

            UserMode.AWAITING_IMAGE_GENERATION_PROMPT -> {
                handleImageGenerationPrompt(env, text)
            }
            UserMode.AWAITING_FILE -> {
                sendOrEditMessage(env.bot, chatId, "Прикрепите макет как файл или фото.",
                    keyboardFactory.buildBackToMainMenuKeyboard())
            }
            UserMode.AWAITING_FILE_CAPTION -> {
                if (deliver(env.bot, chatId, "Комментарий к макету\n\n$text")) {
                    sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU))
                    sendOrEditMessage(env.bot, chatId, "Комментарий передан менеджеру.", keyboardFactory.buildMainMenu())
                } else {
                    sendOrEditMessage(env.bot, chatId, "Комментарий пока не доставлен. Повторите отправку.",
                        keyboardFactory.buildBackToMainMenuKeyboard())
                }
            }

            UserMode.IMAGE_GEN_AWAITING_PRODUCT -> {
                handleCreativeOrderProduct(env.bot, chatId, text)
            }
            UserMode.IMAGE_GEN_AWAITING_QUANTITY -> {
                handleCreativeOrderQuantity(env.bot, chatId, text)
            }
            UserMode.IMAGE_GEN_AWAITING_COMMENTS -> {
                handleCreativeOrderComments(env.bot, chatId, text)
            }

            else -> {
                logger.warn("Получено текстовое сообщение в необрабатываемом режиме: {}", session.mode)
                sendOrEditMessage(env.bot, chatId, "Пожалуйста, используйте кнопки для выбора.", null, editPrevious = false)
            }
        }
    }

    fun onCallbackQuery(env: CallbackQueryHandlerEnvironment) {
        val chatId = env.callbackQuery.message?.chat?.id ?: return
        val callbackData = env.callbackQuery.data
        metrics.add(Metric.CLICKS)
        val current = sessionManager.getSession(chatId)
        if (env.callbackQuery.message?.messageId != current.lastBotMessageId) {
            env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Эта кнопка устарела. Откройте /start.")
            return
        }
        env.bot.answerCallbackQuery(env.callbackQuery.id)
        if (callbackData == "flow:menu" || callbackData.startsWith("flow:open:") || callbackData.startsWith("price:list:")) {
            sessionManager.updateSession(chatId, current.copy(mode = UserMode.MAIN_MENU, currentCalculation = null,
                quotedTotal = null, conversationHistory = mutableListOf(), creativeOrder = null))
        }
        val show: (String, InlineKeyboardMarkup) -> Unit = { body, buttons -> showFlow(env.bot, chatId, body, buttons) }
        val sendOrder: (String) -> Boolean = { body ->
            deliver(env.bot, chatId, body).also { if (it) metrics.add(Metric.ORDERS) }
        }
        if (flows.callback(chatId, callbackData, show, sendOrder)) {
            customPrices.clear(chatId)
            return
        }
        flows.clear(chatId)
        if (customPrices.callback(chatId, callbackData, show, sendOrder)) return
        customPrices.clear(chatId)

        when {
            callbackData == KeyboardFactory.START_CHAT_CALLBACK -> startLlmChat(env.bot, chatId)
            callbackData == KeyboardFactory.CONTACT_OPERATOR_CALLBACK -> startOperatorQuery(env.bot, chatId)
            callbackData == KeyboardFactory.CALCULATE_ORDER_CALLBACK -> startCalculation(env.bot, chatId)
            callbackData == KeyboardFactory.SEND_FILE_CALLBACK -> {
                sessionManager.updateSession(chatId, sessionManager.getSession(chatId).copy(mode = UserMode.AWAITING_FILE))
                sendOrEditMessage(env.bot, chatId, "Прикрепите макет как файл или фото. Можно добавить подпись.",
                    keyboardFactory.buildBackToMainMenuKeyboard())
            }

            callbackData == KeyboardFactory.INFO_CALLBACK -> {
                sendOrEditMessage(
                    bot = env.bot,
                    chatId = chatId,
                    text = textProvider.get("info.prompt"),
                    replyMarkup = keyboardFactory.buildInfoMenu()
                )
            }
            callbackData == KeyboardFactory.INFO_ADDRESSES_CALLBACK -> {
                sendOrEditMessage(
                    bot = env.bot,
                    chatId = chatId,
                    text = settings.information.ifBlank {
                        if (settings.originalFaqs) textProvider.get("info.text.addresses")
                        else "Контакты уточнит менеджер."
                    },
                    replyMarkup = keyboardFactory.buildInfoMenu(),
                    markdown = settings.information.isBlank() && settings.originalFaqs
                )
            }
            callbackData == KeyboardFactory.INFO_FILE_REQ_CALLBACK -> {
                sendOrEditMessage(
                    bot = env.bot,
                    chatId = chatId,
                    text = settings.fileRequirements.ifBlank {
                        if (settings.originalFaqs) textProvider.get("info.text.file_requirements")
                        else "Перед отправкой макета уточните требования у менеджера."
                    },
                    replyMarkup = keyboardFactory.buildInfoMenu(),
                    markdown = settings.fileRequirements.isBlank() && settings.originalFaqs
                )
            }

            callbackData == KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK -> {
                val session = sessionManager.getSession(chatId)
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU, currentCalculation = null,
                    conversationHistory = mutableListOf(), creativeOrder = null))
                showMainMenu(env.bot, chatId)
            }

            callbackData.startsWith(KeyboardFactory.BACK_CALLBACK_PREFIX) -> {
                val destination = callbackData.removePrefix(KeyboardFactory.BACK_CALLBACK_PREFIX)
                handleBackNavigation(env.bot, chatId, destination)
            }

            callbackData == KeyboardFactory.CALC_PT_BADGE_CALLBACK -> handleProductTypeSelected(env.bot, chatId, "badge")
            callbackData == KeyboardFactory.CALC_PT_DIGITAL_PRINTING_CALLBACK -> handleProductTypeSelected(env.bot, chatId, "digital_printing")
            callbackData == KeyboardFactory.CALC_PT_CUTTING_CALLBACK -> handleProductTypeSelected(env.bot, chatId, "cutting")
            callbackData == KeyboardFactory.CALC_PT_CUTTING_AND_PRINTING_CALLBACK -> handleProductTypeSelected(env.bot, chatId, "cutting_and_printing")

            callbackData == KeyboardFactory.CALC_PT_AI_ESTIMATION_CALLBACK -> {
                val session = sessionManager.getSession(chatId)
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_AI_ESTIMATION))
                sendOrEditMessage(
                    bot = env.bot,
                    chatId = chatId,
                    text = textProvider.get("calc.prompt.ai_estimation"),
                    replyMarkup = keyboardFactory.buildBackToMainMenuKeyboard()
                )
            }

            callbackData.startsWith(KeyboardFactory.CALC_BADGE_TYPE_PREFIX) -> {
                val badgeType = callbackData.removePrefix(KeyboardFactory.CALC_BADGE_TYPE_PREFIX)
                handleBadgeTypeSelected(env.bot, chatId, badgeType)
            }
            callbackData.startsWith(KeyboardFactory.CALC_PAPER_TYPE_PREFIX) -> {
                val paperType = callbackData.removePrefix(KeyboardFactory.CALC_PAPER_TYPE_PREFIX)
                handlePaperTypeSelected(env.bot, chatId, paperType)
            }
            callbackData.startsWith(KeyboardFactory.CALC_PRINT_SIDES_PREFIX) -> {
                val sides = callbackData.removePrefix(KeyboardFactory.CALC_PRINT_SIDES_PREFIX).toIntOrNull()
                if (sides != null) {
                    handlePrintSidesSelected(env.bot, chatId, sides)
                }
            }
            callbackData.startsWith(KeyboardFactory.CALC_MATERIAL_CATEGORY_PREFIX) -> {
                val category = callbackData.removePrefix(KeyboardFactory.CALC_MATERIAL_CATEGORY_PREFIX)
                handleMaterialCategorySelected(env.bot, chatId, category)
            }
            callbackData.startsWith(KeyboardFactory.CALC_MATERIAL_PREFIX) -> {
                val materialKey = callbackData.removePrefix(KeyboardFactory.CALC_MATERIAL_PREFIX)
                handleMaterialSelected(env.bot, chatId, materialKey)
            }
            callbackData == KeyboardFactory.ESCALATE_TO_LLM_CALLBACK -> {
                handleEscalateToLlm(env.bot, chatId)
            }
            callbackData == KeyboardFactory.SUBMIT_ORDER_CALLBACK -> {
                handleSubmitOrder(env.bot, chatId)
            }
            callbackData.startsWith(KeyboardFactory.CALC_PRINT_LAYERS_PREFIX) -> {
                val layers = callbackData.removePrefix(KeyboardFactory.CALC_PRINT_LAYERS_PREFIX).toIntOrNull()
                if (layers != null) {
                    handlePrintLayersSelected(env.bot, chatId, layers)
                }
            }

            callbackData == KeyboardFactory.GENERATE_IMAGE_CALLBACK -> {
                startImageGeneration(env.bot, chatId)
            }

            callbackData == KeyboardFactory.IMAGE_GEN_RETRY_CALLBACK -> {
                startImageGeneration(env.bot, chatId)
            }

            callbackData == KeyboardFactory.IMAGE_GEN_CREATE_ORDER_CALLBACK -> {
                startCreativeOrderSurvey(env.bot, chatId)
            }

            callbackData == KeyboardFactory.IMAGE_GEN_SUBMIT_TO_OPERATOR_CALLBACK -> {
                submitCreativeOrderToOperator(env.bot, chatId)
            }

            callbackData == KeyboardFactory.IMAGE_GEN_EDIT_ORDER_CALLBACK -> {
                startCreativeOrderSurvey(env.bot, chatId)
            }

        }
    }

    fun onFileReceived(env: MessageHandlerEnvironment) {
        val chatId = env.message.chat.id
        val session = sessionManager.getSession(chatId)
        if (env.message.document == null && env.message.photo.isNullOrEmpty()) {
            sendOrEditMessage(env.bot, chatId, "Отправьте макет как файл или фото.", keyboardFactory.buildBackToMainMenuKeyboard())
            return
        }
        val sent = operatorChat != 0L && env.bot.forwardMessage(
            chatId = ChatId.fromId(operatorChat), fromChatId = ChatId.fromId(chatId), messageId = env.message.messageId
        ).fold({ true }, { false })
        if (sent && deliver(env.bot, chatId, "Получен макет от клиента. Ответьте на это сообщение.")) {
            flows.clear(chatId)
            customPrices.clear(chatId)
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.AWAITING_FILE_CAPTION))
            sendOrEditMessage(env.bot, chatId, "Макет передан менеджеру. Можете добавить комментарий.",
                keyboardFactory.buildBackToMainMenuKeyboard(), editPrevious = false)
        } else {
            if (!sent) metrics.add(Metric.DELIVERY_ERRORS)
            sendOrEditMessage(env.bot, chatId, "Не удалось передать макет. Попробуйте позже.",
                keyboardFactory.buildBackToMainMenuKeyboard(), editPrevious = false)
        }
    }

    private fun archiveClient(message: Message) {
        if (message.chat.type != "private") return
        val user = message.from ?: return
        val name = listOfNotNull(user.firstName, user.lastName).joinToString(" ")
        val content = message.text ?: listOfNotNull(
            message.document?.let { "Файл: ${it.fileName ?: "документ"}" }
                ?: if (message.photo.isNullOrEmpty()) "Вложение Telegram" else "Фото",
            message.caption
        ).joinToString("\n")
        archiveMessage(message.chat.id, ChatAuthor.CLIENT, content, ChatClient(message.chat.id, name, user.username.orEmpty()))
    }

    private fun archiveMessage(chatId: Long, author: ChatAuthor, body: String, client: ChatClient? = null) {
        runCatching { archive.append(chatId, author, body, client) }.onFailure {
            logger.warn("Не удалось сохранить сообщение в локальную историю.")
        }
    }

    private fun parseUserIdFromMessage(text: String): Long? =
        Regex("""👤 UserID::(\d+)::$""").find(text)?.groupValues?.get(1)?.toLongOrNull()

    private fun deliver(bot: Bot, chatId: Long, text: String): Boolean {
        val delivered = operatorChat != 0L && bot.sendMessage(
            ChatId.fromId(operatorChat), "${text.take(3900)}\n\n👤 UserID::$chatId::"
        ).fold({ true }, { false })
        if (!delivered) metrics.add(Metric.DELIVERY_ERRORS)
        return delivered
    }

    private fun showFlow(bot: Bot, chatId: Long, text: String, buttons: InlineKeyboardMarkup) {
        sendOrEditMessage(bot, chatId, text, buttons, markdown = false)
    }

    private fun MessageHandlerEnvironment.toTextHandlerEnvironment(): TextHandlerEnvironment {
        return TextHandlerEnvironment(bot, update, message, message.text!!)
    }

    private fun handleNameInput(env: TextHandlerEnvironment, name: String) {
        val chatId = env.message.chat.id
        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(name = name, mode = UserMode.MAIN_MENU))

        sendOrEditMessage(env.bot, chatId, textProvider.get("greeting.personal", name), keyboardFactory.buildMainMenu(), editPrevious = false)
    }

    private fun showMainMenu(bot: Bot, chatId: Long, editPrevious: Boolean = true) {
        sendOrEditMessage(bot, chatId, "${settings.shop}\n\n${settings.greeting}", keyboardFactory.buildMainMenu(), editPrevious, markdown = false)
    }

    private fun startLlmChat(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.LLM_CHAT))
        sendOrEditMessage(
            bot = bot,
            chatId = chatId,
            text = textProvider.get("callback.chat.prompt"),
            replyMarkup = keyboardFactory.buildBackToMainMenuKeyboard()
        )
    }

    private fun startOperatorQuery(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.AWAITING_OPERATOR_QUERY))
        sendOrEditMessage(
            bot = bot,
            chatId = chatId,
            text = textProvider.get("callback.operator.prompt"),
            replyMarkup = keyboardFactory.buildBackToMainMenuKeyboard()
        )
    }

    private fun handleOperatorQuery(env: TextHandlerEnvironment, text: String) {
        val chatId = env.message.chat.id
        val session = sessionManager.getSession(chatId)
        if (deliver(env.bot, chatId, "Вопрос менеджеру · ${session.name.orEmpty()}\n\n$text")) {
            metrics.add(Metric.OPERATOR)
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU))
            sendOrEditMessage(env.bot, chatId, "Сообщение отправлено. Менеджер ответит в этом чате.",
                keyboardFactory.buildMainMenu(), editPrevious = false)
        } else {
            sendOrEditMessage(env.bot, chatId, "Сообщение пока не доставлено. Можете отправить его ещё раз.",
                keyboardFactory.buildBackToMainMenuKeyboard(), editPrevious = false)
        }
    }

    private fun startCalculation(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)

        sessionManager.updateSession(chatId, session.copy(
            mode = UserMode.CALC_AWAITING_PRODUCT_TYPE,
            currentCalculation = CalculationData(), quotedTotal = null
        ))

        sendOrEditPhotoMessage(
            bot = bot,
            chatId = chatId,
            photoResourcePath = "img/TypographyBotLogo.png",
            text = textProvider.get("calc.prompt.choose_product"),
            replyMarkup = keyboardFactory.buildCalcProductTypeMenu(),
            editPrevious = true
        )
    }

    private fun handleLlmChat(env: TextHandlerEnvironment, text: String) {
        val chatId = env.message.chat.id
        requestAi(env.bot, chatId, text, roleFor(chatId, text), remember = true)
    }

    private fun roleFor(chatId: Long, text: String): ModelRole {
        val complex = text.trim().split(Regex("\\s+")).size >= MIN_WORDS_FOR_EXPERT ||
            complexityAnalyzer.analyze(text) >= EXPERT_COMPLEXITY_THRESHOLD
        return if (complex && RequestLimiter.isAllowed(chatId, LimitType.COMPLEX_LLM_REQUEST)) ModelRole.SMART else ModelRole.FAST
    }

    private fun requestAi(bot: Bot, chatId: Long, text: String, role: ModelRole, remember: Boolean = false) {
        val session = sessionManager.getSession(chatId)
        val prompt = "Ты консультант типографии ${settings.shop}. Контакты: ${settings.information}. " +
            "Цены и сроки подтверждает менеджер. Предлагай калькулятор или обращение к менеджеру.\n${settings.instructions}"
        val history = synchronized(session.conversationHistory) { session.conversationHistory.toList() }
        val submitted = jobQueue.submit(LlmJob(chatId, prompt, if (remember) history else emptyList(), text, role) { answer ->
            val current = sessionManager.getSession(chatId)
            if (current.conversationHistory !== session.conversationHistory || current.mode != session.mode) return@LlmJob
            if (remember && answer != null) synchronized(current.conversationHistory) {
                current.conversationHistory.add(text to answer)
                while (current.conversationHistory.size > 4) current.conversationHistory.removeFirst()
            }
            sendOrEditMessage(bot, chatId,
                answer?.take(3700)?.plus("\n\nОтвет ИИ. Детали заказа подтвердит менеджер.")
                    ?: "Модель недоступна. Попробуйте ещё раз или напишите менеджеру.",
                keyboardFactory.buildMainMenu(), editPrevious = false, markdown = false)
        })
        if (!submitted) {
            val message = if (models.select(role) == null) "Вы можете задать этот вопрос менеджеру."
                else "Предыдущий запрос ещё обрабатывается или очередь заполнена. Попробуйте чуть позже."
            sendOrEditMessage(bot, chatId, message, keyboardFactory.buildMainMenu(), editPrevious = false)
        }
    }

    private fun handleProductTypeSelected(bot: Bot, chatId: Long, productType: String) {
        val session = sessionManager.getSession(chatId)
        val calculationData = session.currentCalculation ?: run {
            logger.error("currentCalculation is null for chat $chatId, aborting.")
            return
        }

        calculationData.productType = productType

        val photoPath: String?
        val text: String
        val keyboard: InlineKeyboardMarkup?

        when (productType) {
            "badge" -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_BADGE_TYPE))
                photoPath = "img/calc_badges.png"
                text = textProvider.get("calc.prompt.choose_badge_type")
                keyboard = keyboardFactory.buildCalcBadgeTypeMenu()
            }
            "digital_printing" -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PAPER_TYPE))
                photoPath = "img/calc_digital_print.png"
                text = textProvider.get("calc.prompt.choose_paper_type")
                keyboard = keyboardFactory.buildCalcPaperTypeMenu()
            }
            "cutting" -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
                photoPath = "img/calc_cutting.png"
                text = textProvider.get("calc.prompt.choose_material_category")
                keyboard = keyboardFactory.buildCalcMaterialCategoryMenu()
            }
            "cutting_and_printing" -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
                photoPath = "img/calc_cutting_print.png"
                text = textProvider.get("calc.prompt.choose_material_category")
                keyboard = keyboardFactory.buildCalcMaterialCategoryMenu()
            }
            else -> {
                logger.error("Неизвестный тип продукта: $productType")
                sendOrEditMessage(bot, chatId, "Произошла ошибка, неизвестный тип продукта.", null, editPrevious = false)
                return
            }
        }
        sendOrEditPhotoMessage(
            bot = bot,
            chatId = chatId,
            photoResourcePath = photoPath,
            text = text,
            replyMarkup = keyboard
        )
    }

    private fun handleBadgeTypeSelected(bot: Bot, chatId: Long, badgeType: String) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return

        val parts = badgeType.split('_')
        if (parts.size == 2) {
            calcData.shape = parts[0]
            calcData.size = parts[1]
        } else {
            logger.error("Некорректный формат badgeType: $badgeType")
            sendOrEditMessage(bot, chatId, "Ошибка: неверный формат типа значка. Начните заново.", null, editPrevious = false)
            startCalculation(bot, chatId)
            return
        }

        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
    }

    private fun handlePaperTypeSelected(bot: Bot, chatId: Long, paperType: String) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return

        calcData.material = paperType

        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PRINT_SIDES))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_print_sides"), keyboardFactory.buildCalcPrintSidesMenu())
    }

    private fun handlePrintSidesSelected(bot: Bot, chatId: Long, sides: Int) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return

        calcData.printingSides = sides

        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
    }

    private fun handleQuantitySelected(bot: Bot, chatId: Long, text: String) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return

        val quantity = text.toIntOrNull()
        if (quantity == null || quantity <= 0) {
            sendOrEditMessage(bot, chatId, textProvider.get("calc.error.invalid_number"), null, editPrevious = false)
            return
        }

        calcData.quantity = quantity

        finishCalculation(bot, chatId)
    }

    private fun handleMaterialCategorySelected(bot: Bot, chatId: Long, category: String) {
        val session = sessionManager.getSession(chatId)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_AND_THICKNESS))

        val keyboard = keyboardFactory.buildCalcMaterialMenu(category)
        if (keyboard == null) {
            logger.error("Не удалось создать клавиатуру для категории материалов '$category' или в ней нет материалов.")
            sendOrEditMessage(bot, chatId, "В категории '$category' не найдено материалов для расчета. Пожалуйста, выберите другую категорию.", keyboardFactory.buildCalcMaterialCategoryMenu())
            return
        }
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_material"), keyboard)

    }

    private fun handleMaterialSelected(bot: Bot, chatId: Long, materialKey: String) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return
        calcData.originalMaterialKey = materialKey

        val regex = """^([a-z_]+)_(\d+(\.\d+)?)mm$""".toRegex()
        val matchResult = regex.find(materialKey)

        if (matchResult != null) {
            val (materialName, thicknessString) = matchResult.destructured
            calcData.material = materialName
            calcData.thicknessMm = thicknessString.toDoubleOrNull()
        } else {
            calcData.material = materialKey
            calcData.thicknessMm = null
        }

        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_DIMENSIONS))
        val materialDisplayName = textProvider.get("material.$materialKey")
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_dimensions", materialDisplayName), null)
    }

    private fun handleDimensionsSelected(bot: Bot, chatId: Long, text: String) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return

        val parts = text.trim().split(Regex("\\s+")).mapNotNull { it.toDoubleOrNull() }

        when (parts.size) {
            2 -> {
                calcData.widthCm = parts[0]
                calcData.heightCm = parts[1]
            }
            1 -> {
                calcData.diameterCm = parts[0]
            }
            else -> {
                sendOrEditMessage(bot, chatId, textProvider.get("calc.error.invalid_dimensions"), null, editPrevious = false)
                return
            }
        }

        if (calcData.productType == "cutting_and_printing") {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PRINT_LAYERS))
            sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_print_layers"), keyboardFactory.buildCalcPrintLayersMenu(), editPrevious = false)
        } else {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
            sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null, editPrevious = false)
        }
    }

    private fun handlePrintLayersSelected(bot: Bot, chatId: Long, layers: Int) {
        val session = sessionManager.getSession(chatId)
        val calcData = session.currentCalculation ?: return
        calcData.printingLayers = layers

        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
    }


    private fun finishCalculation(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        val params = session.currentCalculation?.toOrderParameters() ?: return
        val result = calculatorService.calculate(params)
        val success = result.items.isNotEmpty() && result.finalTotalPrice.isFinite()
        if (success) metrics.add(Metric.QUOTES)
        sessionManager.updateSession(chatId, session.copy(
            mode = UserMode.MAIN_MENU, currentCalculation = session.currentCalculation.takeIf { success },
            quotedTotal = result.finalTotalPrice.takeIf { success }
        ))
        val text = if (success) formatCalculationResult(result)
            else "Не удалось рассчитать стоимость.\n\n${result.comments.joinToString("\n")}"
        sendOrEditMessage(bot, chatId, text,
            if (success) keyboardFactory.buildPostCalculationMenu() else keyboardFactory.buildBackToMainMenuKeyboard(),
            markdown = false)
    }

    private fun formatCalculationResult(result: CalculationResult): String {
        val formatter = DecimalFormat("#,##0.00")
        val builder = StringBuilder()

        if (result.items.isNotEmpty()) {
            builder.append("Детализация:\n")
            result.items.forEach { item ->
                val price = item.workPrice + item.materialPrice
                if (price > 0) {
                    val escapedDescription = item.description
                    builder.append("• ${escapedDescription}: ${formatter.format(price)} ₽\n")
                }
            }
            builder.append("\n")
        }

        if (result.comments.any { it.isNotEmpty() }) {
            builder.append("Комментарии:\n")
            result.comments.forEach { comment ->
                val escapedComment = comment
                builder.append("- $escapedComment\n")
            }
            builder.append("\n")
        }

        builder.append("------------------------------\n")
        builder.append("Итоговая стоимость: ${formatter.format(result.finalTotalPrice)} ₽")

        return builder.toString()
    }

    private fun handleBackNavigation(bot: Bot, chatId: Long, destination: String) {
        val session = sessionManager.getSession(chatId)
        when (destination) {
            KeyboardFactory.DEST_CALC_START -> {
                startCalculation(bot, chatId)
            }
            KeyboardFactory.DEST_CHOOSE_PAPER -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PAPER_TYPE))
                sendOrEditMessage(
                    bot = bot,
                    chatId = chatId,
                    text = textProvider.get("calc.prompt.choose_paper_type"),
                    replyMarkup = keyboardFactory.buildCalcPaperTypeMenu()
                )
            }
            KeyboardFactory.DEST_CHOOSE_MATERIAL_CAT -> {
                sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
                sendOrEditMessage(
                    bot = bot,
                    chatId = chatId,
                    text = textProvider.get("calc.prompt.choose_material_category"),
                    replyMarkup = keyboardFactory.buildCalcMaterialCategoryMenu()
                )
            }
            else -> {
                logger.warn("Неизвестное направление для возврата: $destination")
                showMainMenu(bot, chatId)
            }
        }
    }

    private fun sendOrEditPhotoMessage(
        bot: Bot,
        chatId: Long,
        photoResourcePath: String?,
        text: String,
        replyMarkup: InlineKeyboardMarkup?,
        editPrevious: Boolean = true
    ) {
        val session = sessionManager.getSession(chatId)
        val messageIdToDelete = if (editPrevious) session.lastBotMessageId else null

        if (messageIdToDelete != null) {
            bot.deleteMessage(chatId = ChatId.fromId(chatId), messageId = messageIdToDelete)
        }

        var finalMessageId: Long? = null

        if (photoResourcePath != null) {
            val photoStream = javaClass.classLoader.getResourceAsStream(photoResourcePath)

            if (photoStream == null) {
                logger.error("Не удалось найти ресурс изображения: $photoResourcePath. Отправляю только текст.")
                sendOrEditMessage(bot, chatId, text, replyMarkup, editPrevious = false)
                return
            }

            val photoBytes = photoStream.readBytes()
            photoStream.close()

            val telegramFile = TelegramFile.ByByteArray(
                fileBytes = photoBytes,
                filename = "photo.png"
            )

            bot.sendPhoto(
                chatId = ChatId.fromId(chatId),
                photo = telegramFile,
                caption = text,
                replyMarkup = replyMarkup,
                parseMode = ParseMode.MARKDOWN
            ).fold(
                { response -> finalMessageId = response?.result?.messageId },
                { error ->
                    logger.error("Не удалось отправить сообщение с фото: $error")
                }
            )
        } else {
            bot.sendMessage(
                chatId = ChatId.fromId(chatId),
                text = text,
                replyMarkup = replyMarkup,
                parseMode = ParseMode.MARKDOWN
            ).fold(
                { response -> finalMessageId = response.messageId },
                { error ->
                    logger.error("Не удалось отправить текстовое сообщение: $error")
                }
            )
        }

        finalMessageId?.let {
            sessionManager.updateMessage(chatId, session, it)
            archiveMessage(chatId, ChatAuthor.BOT, text)
        }
    }

    private fun handleSubmitOrder(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        val total = session.quotedTotal ?: return
        val params = session.currentCalculation?.toOrderParameters() ?: return
        val result = calculatorService.calculate(params)
        val details = "Новая заявка · ${session.name.orEmpty()}\n\n${formatCalculationResult(result)}"
        if (!deliver(bot, chatId, details)) {
            sendOrEditMessage(bot, chatId, "Заявка пока не отправлена. Попробуйте ещё раз.\n\n" +
                "Ваш расчёт: $total ₽", keyboardFactory.buildPostCalculationMenu())
            return
        }
        metrics.add(Metric.ORDERS)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU, currentCalculation = null, quotedTotal = null))
        sendOrEditMessage(bot, chatId, "Заявка отправлена. Менеджер ответит в этом чате.", keyboardFactory.buildMainMenu())
    }

    private fun handleEscalateToLlm(bot: Bot, chatId: Long) {
        val question = sessionManager.getSession(chatId).lastUserTextMessage
        if (question.isNullOrBlank()) {
            sendOrEditMessage(bot, chatId, "Задайте вопрос ещё раз.", keyboardFactory.buildMainMenu())
            return
        }
        requestAi(bot, chatId, question, roleFor(chatId, question), remember = true)
    }

    private fun startImageGeneration(bot: Bot, chatId: Long) {
        if (models.imageService == null) return
        if (!RequestLimiter.isAllowed(chatId, LimitType.IMAGE_GENERATION)) {
            logger.warn("Пользователь {} попытался сгенерировать изображение, но достиг лимита.", chatId)
            val limit = RequestLimiter.getLimitFor(LimitType.IMAGE_GENERATION)
            sendOrEditMessage(
                bot,
                chatId,
                textProvider.get("image_gen.limit_reached"),
                keyboardFactory.buildMainMenu(),
                editPrevious = false
            )
            return
        }
        sessionManager.updateSession(chatId, sessionManager.getSession(chatId).copy(
            mode = UserMode.AWAITING_IMAGE_GENERATION_PROMPT
        ))
        sendOrEditMessage(
            bot, chatId,
            textProvider.get("image_gen.prompt"),
            keyboardFactory.buildBackToMainMenuKeyboard(),
            editPrevious = false
        )
    }

    private fun handleImageGenerationPrompt(env: TextHandlerEnvironment, text: String) {
        val chatId = env.message.chat.id
        val creativeOrderData = CreativeOrderData(imagePrompt = text)
        sessionManager.updateSession(chatId, sessionManager.getSession(chatId).copy(
            mode = UserMode.MAIN_MENU,
            creativeOrder = creativeOrderData
        ))

        sendOrEditMessage(env.bot, chatId, textProvider.get("image_gen.in_progress"), null, editPrevious = false)

        scope.launch {
            val imageBytes = runCatching { models.imageService?.generateImage(text) }.getOrNull()
            if (sessionManager.getSession(chatId).creativeOrder !== creativeOrderData) return@launch
            if (imageBytes == null) metrics.add(Metric.AI_ERRORS)

            if (imageBytes != null) {
                val photo = TelegramFile.ByByteArray(imageBytes, "generated_idea.png")
                val sentMessage = env.bot.sendPhoto(
                    chatId = ChatId.fromId(chatId),
                    photo = photo,
                    caption = textProvider.get("image_gen.success_new"),
                    replyMarkup = keyboardFactory.buildAfterImageGenMenu()
                ).first?.body()?.result

                if (sentMessage != null) {
                    archiveMessage(chatId, ChatAuthor.BOT, "Сгенерировано изображение для заявки.")
                    val photoFileId = sentMessage.photo?.last()?.fileId
                    val session = sessionManager.getSession(chatId)
                    session.creativeOrder?.let {
                        it.generatedImageId = photoFileId
                        sessionManager.updateSession(chatId, session.copy(
                            mode = UserMode.IMAGE_GEN_AWAITING_ACTION,
                            creativeOrder = it,
                            lastBotMessageId = sentMessage.messageId
                        ))
                    }
                }

            } else {
                sendOrEditMessage(
                    env.bot, chatId,
                    textProvider.get("image_gen.error"),
                    keyboardFactory.buildMainMenu(),
                    editPrevious = true
                )
            }
        }
    }

    private fun startCreativeOrderSurvey(bot: Bot, chatId: Long) {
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

    private fun handleCreativeOrderProduct(bot: Bot, chatId: Long, productType: String) {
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

    private fun handleCreativeOrderQuantity(bot: Bot, chatId: Long, quantityText: String) {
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

    private fun handleCreativeOrderComments(bot: Bot, chatId: Long, comments: String) {
        val session = sessionManager.getSession(chatId)
        session.creativeOrder?.comments = comments
        sessionManager.updateSession(chatId, session.copy(
            mode = UserMode.IMAGE_GEN_AWAITING_CONFIRMATION
        ))

        val orderData = session.creativeOrder ?: return
        sendOrEditMessage(bot, chatId, "Проверьте заявку\n\n${orderData.productType} · ${orderData.quantity} шт.\n${orderData.comments.orEmpty()}",
            keyboardFactory.buildCreativeOrderConfirmationMenu(), markdown = false)
    }

    private fun submitCreativeOrderToOperator(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        val order = session.creativeOrder
        if (order == null || session.mode != UserMode.IMAGE_GEN_AWAITING_CONFIRMATION) return
        val details = "Заявка на дизайн · ${session.name.orEmpty()}\n\n" +
            "Идея: ${order.imagePrompt}\nПродукт: ${order.productType}\nКоличество: ${order.quantity}\nКомментарий: ${order.comments.orEmpty()}"
        if (!deliver(bot, chatId, details)) {
            sendOrEditMessage(bot, chatId, "Заявка пока не отправлена. Попробуйте ещё раз.",
                keyboardFactory.buildCreativeOrderConfirmationMenu())
            return
        }
        order.generatedImageId?.let {
            bot.sendPhoto(ChatId.fromId(operatorChat), TelegramFile.ByFileId(it))
                .fold({}, { metrics.add(Metric.DELIVERY_ERRORS) })
        }
        metrics.add(Metric.ORDERS)
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU, creativeOrder = null))
        sendOrEditMessage(bot, chatId, "Заявка отправлена. Менеджер ответит в этом чате.", keyboardFactory.buildMainMenu())


    }
}
