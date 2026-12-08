package com.azarin.typography.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.dispatcher.handlers.CallbackQueryHandlerEnvironment
import com.github.kotlintelegrambot.dispatcher.handlers.CommandHandlerEnvironment
import com.github.kotlintelegrambot.dispatcher.handlers.TextHandlerEnvironment
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.network.fold
import com.github.kotlintelegrambot.dispatcher.handlers.MessageHandlerEnvironment
import com.github.kotlintelegrambot.entities.ParseMode
import com.github.kotlintelegrambot.entities.TelegramFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.azarin.typography.analysis.CannedResponses
import com.azarin.typography.analysis.ComplexityAnalyzer
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.processing.JobQueue
import com.azarin.typography.state.RequestLimiter
import com.azarin.typography.state.SessionManager
import com.azarin.typography.state.UserMode
import com.azarin.typography.state.UserRepository
import com.azarin.typography.state.UserSession
import com.azarin.typography.desktop.AppSettings
import com.azarin.typography.desktop.ArtworkSlot
import com.azarin.typography.desktop.AzarinDefaults
import com.azarin.typography.desktop.ChatArchive
import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatClient
import com.azarin.typography.desktop.PriceCatalog
import com.azarin.typography.desktop.telegramToken
import com.github.kotlintelegrambot.entities.Message
import com.azarin.typography.desktop.Metric
import com.azarin.typography.desktop.Metrics
import com.azarin.typography.desktop.DiagnosticJournal
import com.azarin.typography.services.ModelRole
import com.azarin.typography.services.ModelRouter
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.azarin.typography.utils.TextProvider
import org.slf4j.LoggerFactory
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.MapSerializer

internal class ResponseHandler(
    internal val sessionManager: SessionManager,
    internal val textProvider: TextProvider,
    internal val jobQueue: JobQueue,
    internal val calculatorService: CalculatorService,
    private val priceListProvider: PriceListProvider,
    internal val complexityAnalyzer: ComplexityAnalyzer,
    private val userRepository: UserRepository,
    private val settings: AppSettings,
    internal val models: ModelRouter,
    internal val metrics: Metrics,
    catalog: PriceCatalog,
    internal val archive: ChatArchive,
    internal val support: SupportInbox,
    internal val journal: DiagnosticJournal,
    internal val orders: OrderBook,
    internal val requestLimiter: RequestLimiter,
    private val database: com.azarin.typography.desktop.LocalDatabase,
    private val artwork: com.azarin.typography.desktop.TelegramArtwork,
    apiAddress: String,
    internal val usage: com.azarin.typography.desktop.UsageLedger,
) : AutoCloseable {
    internal val operatorChat = settings.operatorChat
    internal val customerRecords = com.azarin.typography.desktop.CustomerRecords(database)
    internal val inbox = ManagerInbox(operatorChat, orders.scope, telegramToken(settings.token).orEmpty(), apiAddress,
        database, ::displayName) { journal.warning("Приёмная", it) }
    internal val discussion = OrderDiscussion(orders, database)
    internal val audit = com.azarin.typography.desktop.AiAudit(database)
    internal val care = ClientCare(operatorChat, orders, archive, customerRecords, jobQueue, journal, audit, support::token, inbox) { bot, chat, text ->
        val session = sessionManager.getSession(chat)
        if (session.mode == UserMode.AWAITING_OPERATOR_QUERY) {
            sessionManager.updateSession(chat, session.copy(mode = UserMode.MAIN_MENU))
        }
        sendOrEditMessage(bot, chat, text, keyboardFactory.buildMainMenu(), editPrevious = false, markdown = false)
    }
    internal val orderDesk = OrderDesk(orders, support, archive, operatorChat, inbox, customerRecords::noteSummary, ::summarizeForManager, ::sendOrderNotice, ::sendEstimate, ::scheduleReview) { metrics.add(Metric.DELIVERY_ERRORS) }
    private fun <T : Any> dialogState(key: String, serializer: kotlinx.serialization.KSerializer<T>) =
        com.azarin.typography.desktop.DialogState(database, orders.scope, key, serializer)

    internal val retrievedFacts = dialogState("retrieved-facts", String.serializer())
    internal val lookup = AiLookup(archive, orders)
    internal val botId = telegramToken(settings.token)?.substringBefore(':')?.toLongOrNull()
    internal val flows = FlowHandler(settings.flows, database, orders.scope)
    internal val customPrices = CustomPriceHandler(catalog.customItems, database, orders.scope)
    internal val aiChoices = dialogState("ai-choices", MapSerializer(String.serializer(), AiOrderDraft.serializer()))
    internal val aiDrafts = dialogState("ai-draft", AiOrderDraft.serializer())
    internal val aiOffers = dialogState("ai-quote-offer", AiQuoteOffer.serializer())
    internal val pricing = AiPricing(catalog, priceListProvider, calculatorService, settings.flows)
    internal val knownProductNames = (catalog.customItems.map { it.name } + settings.flows.map { it.name }).distinct()
    internal val aiPrompt = consultationSystemPrompt(settings, pricing.guide)
    internal val handoffContexts = dialogState("handoff", String.serializer())
    internal val repeatPreviews = dialogState("repeat-preview", PendingOrder.serializer())
    internal val pendingOrders = dialogState("pending-order", PendingOrder.serializer())
    internal val attachments = com.azarin.typography.desktop.AttachmentArchive(database)
    internal val editOrder = dialogState("customer-order-edit", Long.serializer())
    internal val replyFile = dialogState("reply-file", Long.serializer())
    private val editingName = dialogState("edit-customer-name", Boolean.serializer())
    internal val askedName = dialogState("asked-name", Boolean.serializer())
    fun startReminders(bot: Bot) = scope.launch {
        inbox.seedUnprocessed(orders.queue())
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            runCatching { inbox.remind(bot) }.onFailure { journal.warning("Приёмная", "Не удалось проверить ожидающие обращения.") }
            runCatching { sendDueReviews(bot) }.onFailure { journal.warning("Отзывы", "Не удалось отправить запрос оценки.") }
            delay(30_000)
        }
    }

    internal fun scheduleReview(_bot: Bot, record: WorkOrder) {
        if (!record.isOrder) return
        orders.scheduleReview(record.number, record.client, System.currentTimeMillis() + REVIEW_DELAY_MS)
    }

    internal suspend fun sendDueReviews(bot: Bot) {
        val now = System.currentTimeMillis()
        for (review in orders.dueReviews(now)) {
            val record = orders.get(review.number)
            if (record == null || record.client != review.client || record.status != OrderStatus.COMPLETED) {
                orders.markReviewSent(review.number, now)
                continue
            }
            val text = "${record.code} · ${record.productName()}\n\nЗаказ получен, всё ли хорошо? Оцените от 1 до 5."
            val markup = InlineKeyboardMarkup.create(listOf(
                (1..3).map { rating -> orderButton("$rating", "$REVIEW_PREFIX${record.number}:$rating") },
                (4..5).map { rating -> orderButton("$rating", "$REVIEW_PREFIX${record.number}:$rating") }
            ))
            val sent = bot.sendMessage(ChatId.fromId(record.client), text, replyMarkup = markup)
                .fold({ true }, { false })
            if (sent) {
                orders.markReviewSent(record.number, now)
                archiveMessage(record.client, ChatAuthor.BOT, text)
            } else {
                metrics.add(Metric.DELIVERY_ERRORS)
            }
        }
    }

    private fun handleReviewRating(env: CallbackQueryHandlerEnvironment) {
        val chatId = env.callbackQuery.message?.chat?.id ?: return
        val parts = env.callbackQuery.data.removePrefix(REVIEW_PREFIX).split(':')
        val number = parts.getOrNull(0)?.toLongOrNull()
        val rating = parts.getOrNull(1)?.toIntOrNull()
        if (number == null || rating == null || rating !in 1..5) {
            env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Не удалось распознать оценку.")
            return
        }
        val saved = orders.recordRating(number, chatId, rating, System.currentTimeMillis())
        if (saved == null) {
            env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Спасибо! Оценка уже сохранена.")
            return
        }
        env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Спасибо за оценку!")
        val record = orders.get(number)
        if (rating == 5) sendMapLinks(env.bot, chatId, record) else raiseReviewCase(env.bot, chatId, record, number, rating)
    }

    private fun sendMapLinks(bot: Bot, chatId: Long, record: WorkOrder?) {
        val branch = PickupBranch.byId(record?.pickupBranch) ?: PickupBranch.byAddress(record?.pickupAddress)
        val links = branch?.maps().orEmpty()
        val markup = links.takeIf(List<Pair<String, String>>::isNotEmpty)?.let { rows ->
            InlineKeyboardMarkup.create(rows.map { (label, url) -> listOf(InlineKeyboardButton.Url(label, url)) })
        }
        val text = if (markup == null) "Спасибо! Будем рады видеть вас снова."
        else "Спасибо! Будем рады видеть вас снова. Поделитесь впечатлением о филиале:"
        sendOrEditMessage(bot, chatId, text, markup, editPrevious = false, markdown = false)
    }

    private fun raiseReviewCase(bot: Bot, chatId: Long, order: WorkOrder?, number: Long, rating: Int) {
        val name = displayName(chatId)
        val title = "Оценка $rating/5" + (order?.let { " · ${it.productName()}" } ?: "")
        val brief = buildString {
            appendLine("Клиент оценил заказ на $rating из 5.")
            order?.let { appendLine("Заказ: ${it.code} · ${it.productName()}") }
            appendLine("Клиент: $name · ID $chatId")
            appendLine("Свяжитесь с клиентом и выясните, что нужно исправить.")
        }.trim()
        val record = orders.reviewCase(chatId, title, brief, "review:$number:$rating", order?.contact)
        val markup = keyboardFactory.managerTicket(chatId, record.dialog, record)
        if (!inbox.post(bot, chatId, "${record.code} · Нужен разбор оценки $rating/5\n\n$brief\n\n${orderAnchor(record)}", markup)) {
            metrics.add(Metric.DELIVERY_ERRORS)
        } else {
            inbox.received(chatId)
        }
        sendOrEditMessage(bot, chatId, "Спасибо, что сказали. Передал руководителю — с вами свяжутся, чтобы всё поправить.",
            null, editPrevious = false, markdown = false)
    }

    fun configureImportant(bot: Bot, message: Message) {
        if (message.chat.id != operatorChat || message.from?.isBot != false) return
        val thread = message.messageThreadId
        val changed = thread != null && inbox.useImportantTopic(thread)
        if (changed) inbox.post(bot, 0, "Буду присылать в эту тему напоминания по обращениям, которые ждут ответа больше часа.")
        else inbox.post(bot, null, "Откройте отдельную тему для важных уведомлений и отправьте /important в ней.")
    }

    override fun close() = scope.cancel()

    internal val logger = LoggerFactory.getLogger(javaClass)
    internal val keyboardFactory = KeyboardFactory(textProvider, priceListProvider, settings.flows.isNotEmpty(), models.imageService != null,
        models.select(ModelRole.SMART) != null, catalog.customItems.isNotEmpty())
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal companion object {
        const val MAX_WORDS_FOR_CANNED = 5
        const val REVIEW_PREFIX = "review:rate:"
        const val REVIEW_DELAY_MS = 150 * 60_000L
        const val MIN_WORDS_FOR_EXPERT = 7
        const val EXPERT_COMPLEXITY_THRESHOLD = 8
        val MANAGER_ACTION = Regex("""(?iu)(?:спрос(?:и|ите)|уточн(?:и|ите)|узна(?:й|йте))\s+у\s+мене(?:д[жд]+|ж)ер\p{L}*""")
        val MANAGER_AGREEMENT = Regex("""(?iu)^\s*(?:да|ага|хорошо|ок)[,\s]+(?:спроси|уточни|передай)[.! ]*$""")
        val ORDER_HISTORY = Regex("""(?iu)что.{0,18}(?:я\s+)?(?:раньше|ранее|прежде)\s+заказывал|(?:мои|прошлые|предыдущие)\s+заказы|истори\p{L}*\s+заказ""")
        val ORDER_COMPLETION = Regex("""(?iu)(?:закрыл[иа]?|закрыт|завершил[иа]?|заверш[её]н|отменил[иа]?|отмен[её]н).{0,26}(?:заказ|диалог|переписк)|(?:заказ|диалог|переписк).{0,26}(?:закрыл[иа]?|закрыт|завершил[иа]?|заверш[её]н|отменил[иа]?|отмен[её]н)""")
        val PICKUP = Regex("""(?iu)(?:где|когда|во сколько|как|могу).{0,32}(?:забра|получ)|(?:забра|получ).{0,25}(?:где|когда|адрес|заказ)|(?:адрес|место|время).{0,15}выдач""")
        val DIRECT_MANAGER = Regex("""(?iuU)\b(?:зови(?:те)?|позови(?:те)?|вызови(?:те)?|напиши(?:те)?|передай(?:те)?|соедини(?:те)?|подключи(?:те)?)\b(?:[\s,]+(?:бл[яе]\p{L}*|уже|мне|нас|меня|с|пожалуйста|давай|живого|живым)){0,6}[\s,]+(?:мене[дж]+ер|оператор|человек)\p{L}*\b""")
        val ORDER_STATUS = Regex("""(?iu)статус.{0,25}заказ|где\s+(?:сейчас\s+)?(?:мой\s+)?заказ|что\s+с\s+(?:моим\s+)?заказом|(?:готов|готовность).{0,15}(?:мой\s+)?заказ|(?:мой\s+)?заказ.{0,15}готов""")
        val MANAGER_REQUEST = Regex("""(?iu)^(?:менеджер|оператор|человек)[?! .]*$|^\s*(?:(?:можно|а можно|пожалуйста)[,\s]+)?(?:позов(?:ите|и)|подключ(?:ите|и)|соедин(?:ите|и)|вызов(?:ите|и)|(?:хочу|можно)\s+(?:поговорить|пообщаться|связаться)\s+с)\s+(?:меня\s+с\s+|мне\s+)?(?:живым\s+)?(?:менеджер|оператор|человек)\p{L}*""")
        val PRICE_INTENT = Regex("""(?iu)сколько.{0,55}сто|цен[аыуеой]|стоимост|рассчит|посчит|расч[её]т|поч[её]м|прайс|бюджет|итого""")
        val UNVERIFIED_MONEY = Regex("""(?iu)\d[\d\s.,\u00a0]*(?:₽|руб\.?|\bр\.)""")
        val HUMAN_REQUEST = Regex("""(?iu)(?:^|[\s,.!?])(?:позов(?:ите|и)|подключ(?:ите|и)|дайте|нужен|нужна|хочу\s+(?:поговорить|пообщаться)\s+с)\s+(?:пожалуйста,?\s+|мне\s+|живого\s+|живым\s+)*(?:менеджер|оператор|человек)\p{L}*""")
        val HUMAN_REQUIRED = Regex("""(?iu)претензи|жалоб|брак|возврат|подтверд\p{L}*.{0,30}оплат|статус.{0,30}заказ|где.{0,20}мой заказ|оплат\p{L}*.{0,20}не прош""")
        val GENERIC_QUOTE = Regex("""(?isu)уточните.{0,30}изделие\s+и\s+тираж|что.{0,25}напечатать.{0,25}(?:тираж|количество)|(?:что\s+за|какое)\s+изделие.{0,100}(?:тираж|количество)""")
        val NO_HANDOFF = Regex("""(?iu)(?:не|без)\s+(?:надо\s+|нужно\s+)?(?:зов\p{L}*\s+|подключ\p{L}*\s+)?(?:менеджер|оператор|человек)""")
        val ORDER_INTENT = Regex("хочу заказать|мне нужно|нужно напечатать|оформите|сделайте|срочно", RegexOption.IGNORE_CASE)
    }

    private val deliveryGuards = Array(64) { Any() }

    private fun deliveryGuard(chat: Long) = deliveryGuards[chat.hashCode() and (deliveryGuards.size - 1)]

    internal fun sendOrEditMessage(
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
                {
                    finalMessageId = messageIdToEdit
                },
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

    fun onStartCommand(env: CommandHandlerEnvironment) {
        val chatId = env.message.chat.id
        val user = env.message.from ?: return
        if (chatId != operatorChat) userRepository.addUser(chatId)
        archiveClient(env.message)
        discussion.clear(chatId)
        closeByCustomer(env.bot, chatId)
        resetConversation(chatId, sessionManager.getSession(chatId).copy(userId = user.id, name = displayName(chatId),
            lastClientMessageId = env.message.messageId))
        val welcome = "Здравствуйте! Вы в типографии «${settings.shop}».\n\n${settings.greeting}"
        sendPhotoMessage(env.bot, chatId, ArtworkSlot.WELCOME, welcome, keyboardFactory.buildMainMenu(), markdown = false)
    }

    fun onOrdersCommand(env: CommandHandlerEnvironment) {
        archiveClient(env.message)
        if (env.message.chat.type == "private" && env.message.chat.id != operatorChat) userRepository.addUser(env.message.chat.id)
        val chatId = env.message.chat.id
        if (env.message.chat.type == "private" && chatId != operatorChat) pendingOrders.forget(chatId)
        if (chatId == operatorChat) orderDesk.queue(env.bot)
        else if (env.message.chat.type == "private") clientOrderList(env.bot, chatId, 0)
    }

    fun onChatIdCommand(env: CommandHandlerEnvironment) {
        archiveClient(env.message)
        if (env.message.chat.type == "private" && env.message.chat.id != operatorChat) userRepository.addUser(env.message.chat.id)
        env.bot.sendMessage(ChatId.fromId(env.message.chat.id), "ID этого чата: ${env.message.chat.id}")
    }

    fun onCancelCommand(env: CommandHandlerEnvironment) {
        val chatId = env.message.chat.id
        val session = sessionManager.getSession(chatId)
        if (chatId == operatorChat && session.mode == UserMode.AWAITING_NEWS_MESSAGE) {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU))
            env.bot.sendMessage(ChatId.fromId(chatId), "Рассылка отменена.")
            return
        }
        if (chatId == operatorChat) env.message.from?.id?.let(support::clearSelection)
        if (env.message.chat.type == "private") {
            closeByCustomer(env.bot, chatId)
            resetConversation(chatId, session.copy(lastClientMessageId = env.message.messageId))
            showMainMenu(env.bot, chatId, editPrevious = false)
        }
    }

    internal fun resetConversation(chatId: Long, session: UserSession = sessionManager.getSession(chatId)) {
        editingName.forget(chatId)
        pendingOrders.remove(chatId)
        repeatPreviews.remove(chatId)
        editOrder.forget(chatId)
        retrievedFacts.remove(chatId)
        handoffContexts.remove(chatId)
        askedName.remove(chatId)
        flows.clear(chatId)
        customPrices.clear(chatId)
        aiChoices.remove(chatId)
        aiDrafts.remove(chatId)
        aiOffers.forget(chatId)
        val history = synchronized(session.conversationHistory) { session.conversationHistory.toMutableList() }
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.MAIN_MENU,
            conversationHistory = history, currentCalculation = null, quotedTotal = null, creativeOrder = null))
    }

    fun clearAiContext(chatId: Long) {
        sessionManager.clearAiContext(chatId)
    }

    fun showPreferences(bot: Bot, chatId: Long) {
        editingName.forget(chatId)
        sendOrEditMessage(bot, chatId, "Настройки\n\nКак к вам обращаться: ${displayName(chatId)}.",
            keyboardFactory.settingsMenu(), editPrevious = false, markdown = false)
    }

    private fun customerMenu(bot: Bot, chat: Long, data: String): Boolean {
        when (data) {
            "menu:home", "menu:shop", "menu:talk" -> {
                editingName.forget(chat)
                editOrder.forget(chat)
                flows.clear(chat)
                customPrices.clear(chat)
                val current = sessionManager.getSession(chat)
                sessionManager.updateSession(chat, current.copy(mode = UserMode.MAIN_MENU,
                    currentCalculation = null, quotedTotal = null, creativeOrder = null))
                when (data) {
                    "menu:shop" -> sendOrEditMessage(bot, chat, "Услуги и цены", keyboardFactory.shopMenu(), markdown = false)
                    "menu:talk" -> sendOrEditMessage(bot, chat, "К кому хотите обратиться?", keyboardFactory.consultationMenu(), markdown = false)
                    else -> showMainMenu(bot, chat)
                }
            }
            "menu:settings" -> showPreferences(bot, chat)
            "pref:name" -> {
                editingName[chat] = true
                sendOrEditMessage(bot, chat, "Напишите имя, которым к вам обращаться.", keyboardFactory.settingsBack(), markdown = false)
            }
            "pref:clear" -> sendOrEditMessage(bot, chat, "Начать консультацию с чистого листа? Заказы и переписка останутся в архиве.",
                keyboardFactory.confirmContextReset(), markdown = false)
            "pref:clear:yes" -> {
                clearAiContext(chat)
                showPreferences(bot, chat)
            }
            else -> return false
        }
        return true
    }

    fun handleAnyMessage(env: MessageHandlerEnvironment) {
        val message = env.message
        val chatId = message.chat.id
        val session = sessionManager.getSession(chatId)
        if (chatId == operatorChat && handleManagerMessage(env, session)) return
        if (message.chat.type != "private") return

        metrics.add(Metric.MESSAGES)
        if (chatId != operatorChat) userRepository.addUser(chatId)
        sessionManager.updateSession(chatId, session.copy(
            userId = if (session.userId != 0L) session.userId else message.from?.id ?: chatId,
            name = session.name ?: message.from?.firstName,
            lastClientMessageId = maxOf(session.lastClientMessageId, message.messageId)
        ))
        archiveClient(message)
        replyFile.forget(chatId)
        message.replyToMessage?.let { reference ->
            if (reference.from?.id == chatId || reference.from?.id == botId) rememberAttachment(chatId, reference)
            if (attachments.find(orders.scope, chatId, reference.messageId) != null) replyFile[chatId] = reference.messageId
        }
        if (editingName[chatId] == true && message.text != null) {
            val name = likelyName(message.text.orEmpty())
            if (name == null) sendOrEditMessage(env.bot, chatId, "Введите имя словами. Например, Анна или Анна Петрова.",
                keyboardFactory.settingsBack(), editPrevious = false, markdown = false)
            else {
                rememberName(chatId, name)
                showPreferences(env.bot, chatId)
            }
            return
        }
        val attached = support.token(chatId)?.let { orders.attached(chatId, it) }
        val asksManager = message.text?.let { wantsManager(chatId, it) } == true
        if (asksManager) {
            if (support.isOpen(chatId)) handleSupportMessage(env)
            else handoff(env.bot, chatId, "Клиент попросил подключить менеджера.", message.text.orEmpty())
            return
        }
        if (message.text?.let { care.customerConcern(env.bot, chatId, it, attached) } == true) return
        if (!support.isOpen(chatId) && message.text?.let(::pausesQuote) == true && (aiOffers[chatId] != null || aiDrafts[chatId] != null)) {
            aiOffers.forget(chatId)
            aiDrafts.forget(chatId)
            pendingOrders.forget(chatId)
            rememberTurn(chatId, session.conversationHistory, message.text.orEmpty(), "Клиент отложил оформление, заявка не отправлена.")
            sendOrEditMessage(env.bot, chatId, "Хорошо, отложим оформление. Когда захотите вернуться к расчёту или обсудить другой вариант, просто напишите.",
                keyboardFactory.aiChat(), editPrevious = false)
            return
        }
        if (message.text?.let { requestOrderRevision(env.bot, chatId, it, attached) } == true) return
        if (message.text != null && editOrder[chatId] != null) {
            requestAi(env.bot, chatId, message.text.orEmpty(), ModelRole.SMART)
            return
        }
        if (support.isOpen(chatId) && !care.waiting(chatId) && pendingOrders[chatId] == null && (editOrder[chatId] == null || message.text == null)) {
            handleSupportMessage(env)
            return
        }
        val cancellation = message.text?.takeIf {
            Regex("""(?iu)отмен(?:ить|ите|и)\s+(?:(?:этот|мой)\s+)?заказ""").containsMatchIn(it) &&
                !Regex("""(?iu)не\s+(?:надо\s+|нужно\s+)?отмен""").containsMatchIn(it)
        }
        if (cancellation != null && pendingOrders[chatId] == null) {
            val id = orderCode.find(cancellation)?.groupValues?.get(1)?.toLongOrNull() ?: discussion.current(chatId)?.number
            val record = id?.let(orders::get)?.takeIf { it.client == chatId && it.isOrder }
            if (record != null && !record.status.closed) {
                discussion.select(record)
                handoff(env.bot, chatId, "Клиент просит отменить ${record.code}. Проверьте стадию заказа.", cancellation)
            } else clientOrderList(env.bot, chatId, 0)
            return
        }
        val savedFile = if (message.text == null) attachments.find(orders.scope, chatId, message.messageId) else null
        val pending = pendingOrders[chatId]
        if (savedFile != null && pending != null) {
            pendingOrders[chatId] = pending.copy(files = (pending.files + savedFile).distinctBy { it.fileId }.takeLast(8))
            sendOrEditMessage(env.bot, chatId, "Файл «${savedFile.name}» добавлен к заявке. Для отправки оставьте контакт.",
                keyboardFactory.orderContact(telegramUsername(chatId)), editPrevious = false)
            return
        }
        if (savedFile != null && session.mode == UserMode.LLM_CHAT) {
            val draft = aiDrafts[chatId]
            if (draft != null) aiDrafts[chatId] = draft.copy(files = (draft.files + savedFile.message).distinct().takeLast(8))
            rememberTurn(chatId, session.conversationHistory,
                "Клиент прислал файл ${savedFile.message}: ${savedFile.name}. ${savedFile.caption}", "Файл сохранён в консультации.")
            if (savedFile.caption.isNotBlank()) {
                replyFile[chatId] = savedFile.message
                requestAi(env.bot, chatId, savedFile.caption, ModelRole.SMART)
            } else sendOrEditMessage(env.bot, chatId, "Файл «${savedFile.name}» сохранён. Напишите, для какого изделия он нужен, если это новый проект.",
                keyboardFactory.aiChat(draft?.id, revision = draft?.revision != null), editPrevious = false)
            return
        }
        val designBrief = message.text
        val imageRevision = designBrief != null && session.creativeOrder != null &&
            session.mode == UserMode.LLM_CHAT && looksLikeImageRevision(designBrief)
        if (designBrief != null && session.mode != UserMode.AWAITING_IMAGE_GENERATION_PROMPT &&
            (requestsDesign(designBrief) || imageRevision)) {
            requestDesign(env.bot, chatId, designBrief)
            return
        }
        val introduced = message.text?.let(::introducedName)
        if (introduced != null) rememberName(chatId, introduced)
        if (pendingOrders[chatId] == null &&
            session.mode in listOf(UserMode.MAIN_MENU, UserMode.LLM_CHAT) &&
            message.text?.let {
                tryCloudOrderConsultation(env.bot, chatId, it) ||
                    (!refersToPrice(it) && showRequestedOrder(env.bot, chatId, it)) || handleOrderDiscussion(env.bot, chatId, it)
            } == true) return
        if ((pendingOrders[chatId] != null) && introduced != null) {
            sendOrEditMessage(env.bot, chatId, "Спасибо, $introduced. Теперь пришлите контакт для заявки.",
                keyboardFactory.orderContact(telegramUsername(chatId)), editPrevious = false, markdown = false)
        } else if ((pendingOrders[chatId] != null)) {
            val text = message.contact?.phoneNumber ?: message.text.orEmpty()
            submitOrderContact(env.bot, chatId, text)
        } else if (message.text != null && isNameOnlyMessage(message.text.orEmpty()) &&
            session.mode in listOf(UserMode.MAIN_MENU, UserMode.LLM_CHAT)) {
            val reply = if (introduced == null) "Напишите, пожалуйста, имя словами. Например, «Меня зовут Анна»."
                else "Приятно познакомиться, $introduced. Запомнил, как к вам обращаться."
            val buttons = if (session.mode == UserMode.LLM_CHAT) keyboardFactory.aiChat(aiDrafts[chatId]?.id) else keyboardFactory.buildMainMenu()
            sendOrEditMessage(env.bot, chatId, reply, buttons, editPrevious = false, markdown = false)
        } else if (message.text != null) {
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
            UserMode.AWAITING_NAME -> showPreferences(env.bot, chatId)
            UserMode.MAIN_MENU -> {
                val words = text.trim().split(Regex("\\s+")).size
                val askPrice = models.select(ModelRole.FAST) != null && PRICE_INTENT.containsMatchIn(text)
                val shortQuestion = words <= 6 && text.length <= 70 && !ORDER_INTENT.containsMatchIn(text) && text.none(Char::isDigit)
                val matches = settings.faqs.mapNotNull { faq ->
                    val length = faq.matchLength(text)
                    if (length == 0) null else faq to length
                }
                val configured = matches.firstOrNull { (faq, _) -> !AzarinDefaults.isPreset(faq) }
                val preset = if (askPrice) null else matches
                    .filter { (faq, _) -> faq.exact || shortQuestion }
                    .maxByOrNull { (_, length) -> length }
                (configured ?: preset)?.first?.let {
                    metrics.add(Metric.FAQ)
                    val flow = settings.flows.firstOrNull { flow -> flow.id == it.flowId }
                    sendOrEditMessage(env.bot, chatId, it.answer, keyboardFactory.buildAfterCannedResponseMenu(flow),
                        editPrevious = false, markdown = false)
                    return
                }
                if (settings.originalFaqs && !askPrice && shortQuestion && words <= MAX_WORDS_FOR_CANNED) {
                    CannedResponses.findResponse(text)?.let {
                        metrics.add(Metric.FAQ)
                        sendOrEditMessage(env.bot, chatId, it, keyboardFactory.buildAfterCannedResponseMenu(), editPrevious = false)
                        return
                    }
                }
                val courtesy = when (text.trim().lowercase().trimEnd('!', '.', '…', ' ')) {
                    "привет", "здравствуйте", "добрый день", "доброе утро", "добрый вечер" ->
                        "Здравствуйте! Расскажите, что хотите напечатать или изготовить. Помогу подобрать вариант."
                    "спасибо", "большое спасибо", "спасибо большое", "благодарю" ->
                        "Пожалуйста! Если появятся ещё вопросы по заказу или печати, напишите."
                    else -> null
                }
                if (courtesy != null) {
                    sendOrEditMessage(env.bot, chatId, courtesy, keyboardFactory.buildMainMenu(), editPrevious = false, markdown = false)
                    return
                }
                handleLlmChat(env, text)
            }
            UserMode.LLM_CHAT -> handleLlmChat(env, text)

            UserMode.AWAITING_OPERATOR_QUERY -> handleOperatorQuery(env, text)
            UserMode.CALC_AWAITING_QUANTITY -> handleQuantitySelected(env.bot, chatId, text)
            UserMode.CALC_AWAITING_PRINT_FORMAT -> setDigitalFormat(env.bot, chatId, text)
            UserMode.CALC_AWAITING_DIMENSIONS -> handleDimensionsSelected(env.bot, chatId, text)
            UserMode.CALC_AWAITING_AI_ESTIMATION ->
                requestAi(env.bot, chatId, text, ModelRole.SMART)

            UserMode.AWAITING_IMAGE_GENERATION_PROMPT -> {
                generateDesign(env.bot, chatId, text, fromConsultation = false)
            }
            UserMode.AWAITING_FILE -> {
                sendOrEditMessage(env.bot, chatId, "Прикрепите макет как файл или фото.",
                    keyboardFactory.buildBackToMainMenuKeyboard())
            }
            UserMode.AWAITING_FILE_CAPTION -> handleOperatorQuery(env, text)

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
                sendOrEditMessage(env.bot, chatId, "Я могу продолжить расчёт по кнопкам. Если у вас другой вопрос, напишите его консультанту.",
                    keyboardFactory.buildAfterCannedResponseMenu(), editPrevious = false)
            }
        }
    }

    fun onCallbackQuery(env: CallbackQueryHandlerEnvironment) {
        val chatId = env.callbackQuery.message?.chat?.id ?: return
        val callbackData = env.callbackQuery.data
        if (chatId == operatorChat && callbackData.startsWith("${OrderDesk.PREFIX}:")) {
            orderDesk.callback(env)
            return
        }
        if (chatId == operatorChat && callbackData.startsWith("manager:")) {
            handleManagerCallback(env)
            return
        }
        if (env.callbackQuery.message?.chat?.type != "private") return
        if (callbackData.startsWith(REVIEW_PREFIX)) {
            handleReviewRating(env)
            return
        }
        if (callbackData.startsWith("${KeyboardFactory.SUPPORT_CLOSE}:")) {
            val active = support.token(chatId)
            if (active == null || callbackData != "${KeyboardFactory.SUPPORT_CLOSE}:$active") {
                env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Этот диалог уже завершён.")
            } else {
                env.bot.answerCallbackQuery(env.callbackQuery.id)
                finishCustomerDialog(env.bot, chatId)
            }
            return
        }
        metrics.add(Metric.CLICKS)
        val current = synchronized(deliveryGuard(chatId)) { sessionManager.getSession(chatId) }
        if (env.callbackQuery.message?.messageId != current.lastBotMessageId) {
            env.bot.answerCallbackQuery(env.callbackQuery.id, text = "Эта кнопка из предыдущего сообщения. Используйте кнопки внизу чата.")
            return
        }
        env.bot.answerCallbackQuery(env.callbackQuery.id)
        if (callbackData.startsWith("menu:") || callbackData in setOf(KeyboardFactory.START_CHAT_CALLBACK,
                KeyboardFactory.CALCULATE_ORDER_CALLBACK, KeyboardFactory.SEND_FILE_CALLBACK,
                KeyboardFactory.GENERATE_IMAGE_CALLBACK, KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK) ||
            callbackData.startsWith("flow:") || callbackData.startsWith("price:") || callbackData.startsWith("order:history:"))
            pendingOrders.forget(chatId)
        if (customerMenu(env.bot, chatId, callbackData)) return
        if (callbackData == "flow:menu" || callbackData.startsWith("flow:group:") || callbackData.startsWith("flow:open:") || callbackData.startsWith("price:list:")) {
            sessionManager.updateSession(chatId, current.copy(mode = UserMode.MAIN_MENU, currentCalculation = null,
                quotedTotal = null, creativeOrder = null))
        }
        val slot = when {
            callbackData == "flow:menu" || callbackData.startsWith("flow:group:") -> ArtworkSlot.SERVICES
            callbackData.startsWith("price:list:") -> ArtworkSlot.PRICES
            else -> null
        }
        val show: (String, InlineKeyboardMarkup) -> Unit = { body, buttons ->
            if (slot != null) sendArtworkOrText(env.bot, chatId, slot, body, buttons, markdown = false)
            else showFlow(env.bot, chatId, body, buttons)
        }
        val sendOrder: (PendingOrder) -> Unit = { beginOrder(env.bot, chatId, it) }
        if (flows.callback(chatId, callbackData, show, sendOrder)) {
            customPrices.clear(chatId)
            return
        }
        flows.clear(chatId)
        if (customPrices.callback(chatId, callbackData, show, sendOrder)) return
        customPrices.clear(chatId)

        when {
            callbackData.startsWith("order:history:") -> callbackData.substringAfterLast(':').toIntOrNull()?.let { clientOrderList(env.bot, chatId, it) }
            callbackData.startsWith("order:branch:") -> handlePickupBranch(env.bot, chatId, callbackData.removePrefix("order:branch:"))
            callbackData.startsWith("order:card:") -> callbackData.substringAfterLast(':').toLongOrNull()?.let { showClientOrder(env.bot, chatId, it) }
            callbackData.startsWith("order:manager:") -> callbackData.substringAfterLast(':').toLongOrNull()?.let { contactForOrder(env.bot, chatId, it) }
            callbackData.startsWith("order:edit:") -> callbackData.substringAfterLast(':').toLongOrNull()?.let { startOrderRevision(env.bot, chatId, it) }
            callbackData.startsWith("order:repeat:") -> callbackData.substringAfterLast(':').toLongOrNull()?.let { repeatOrder(env.bot, chatId, it) }
            callbackData == "order:repeat-confirm" -> repeatPreviews.remove(chatId)?.let { beginOrder(env.bot, chatId, it) }
            callbackData == "order:repeat-ai" -> continueRepeatWithAi(env.bot, chatId)
            callbackData == "order:return" -> returnFromOrders(env.bot, chatId)
            callbackData == KeyboardFactory.ORDER_USE_USERNAME ->
                telegramUsername(chatId)?.let { submitOrderContact(env.bot, chatId, it) }
            callbackData.startsWith("ai:option:") -> selectPricingOption(env.bot, chatId, callbackData.substringAfterLast(':'))
            callbackData == "ai:quote:accept" && aiOffers[chatId] != null ->
                requestAi(env.bot, chatId, "Согласен, оформляем по этой оценке.", ModelRole.SMART, acceptOffer = true)
            callbackData == "ai:quote:options" && aiOffers[chatId] != null ->
                sendOrEditMessage(env.bot, chatId, "Что хотите изменить? Например, можно сравнить бумагу и отделку, улучшить внешний вид, изменить тираж или уложиться в определённую сумму.",
                    keyboardFactory.aiChat(), editPrevious = false)
            callbackData.startsWith(KeyboardFactory.AI_CONFIRM_PREFIX) ->
                confirmAiOrder(env.bot, chatId, callbackData.removePrefix(KeyboardFactory.AI_CONFIRM_PREFIX))
            callbackData == KeyboardFactory.SUPPORT_CLOSE -> finishCustomerDialog(env.bot, chatId)
            callbackData == KeyboardFactory.START_CHAT_CALLBACK -> startLlmChat(env.bot, chatId)
            callbackData == KeyboardFactory.CONTACT_OPERATOR_CALLBACK -> startOperatorQuery(env.bot, chatId)
            callbackData == KeyboardFactory.CALCULATE_ORDER_CALLBACK -> startCalculation(env.bot, chatId)
            callbackData == KeyboardFactory.SEND_FILE_CALLBACK -> {
                sessionManager.updateSession(chatId, sessionManager.getSession(chatId).copy(mode = UserMode.AWAITING_FILE))
                sendOrEditMessage(env.bot, chatId, "Прикрепите макет как файл или фото. Можно добавить подпись.",
                    keyboardFactory.buildBackToMainMenuKeyboard())
            }

            callbackData == KeyboardFactory.INFO_CALLBACK -> {
                sendArtworkOrText(
                    bot = env.bot,
                    chatId = chatId,
                    slot = ArtworkSlot.INFORMATION,
                    text = textProvider.get("info.prompt"),
                    replyMarkup = keyboardFactory.buildInfoMenu()
                )
            }
            callbackData == KeyboardFactory.INFO_ADDRESSES_CALLBACK -> {
                sendArtworkOrText(
                    bot = env.bot,
                    chatId = chatId,
                    slot = ArtworkSlot.CONTACTS,
                    text = settings.information.ifBlank {
                        if (settings.originalFaqs) textProvider.get("info.text.addresses")
                        else "Контакты уточнит менеджер."
                    },
                    replyMarkup = keyboardFactory.buildInfoMenu(),
                    markdown = settings.information.isBlank() && settings.originalFaqs
                )
            }
            callbackData == KeyboardFactory.INFO_FILE_REQ_CALLBACK -> {
                sendArtworkOrText(
                    bot = env.bot,
                    chatId = chatId,
                    slot = ArtworkSlot.FILES,
                    text = settings.fileRequirements.ifBlank {
                        if (settings.originalFaqs) textProvider.get("info.text.file_requirements")
                        else "Перед отправкой макета уточните требования у менеджера."
                    },
                    replyMarkup = keyboardFactory.buildInfoMenu(),
                    markdown = settings.fileRequirements.isBlank() && settings.originalFaqs
                )
            }

            callbackData == KeyboardFactory.BACK_TO_MAIN_MENU_CALLBACK -> {
                customerMenu(env.bot, chatId, "menu:home")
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
            callbackData == "calc:sra3" -> setDigitalFormat(env.bot, chatId, null)
            callbackData.startsWith(KeyboardFactory.CALC_PRINT_SIDES_PREFIX) -> {
                val sides = callbackData.removePrefix(KeyboardFactory.CALC_PRINT_SIDES_PREFIX).toIntOrNull()
                if (sides != null) {
                    handlePrintSidesSelected(env.bot, chatId, sides)
                }
            }
            callbackData.startsWith("calc_mat_page:") -> {
                val parts = callbackData.split(':')
                val page = parts.getOrNull(2)?.toIntOrNull() ?: return
                val category = parts.getOrNull(1) ?: return
                handleMaterialCategorySelected(env.bot, chatId, category, page)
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

    private fun archiveClient(message: Message) {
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

    private fun rememberAttachment(chat: Long, message: Message) {
        val caption = message.caption.orEmpty()
        val prototype = message.from?.id == botId && caption.startsWith("Первый визуальный прототип")
        if (message.from?.id == botId && !prototype) return
        val file = message.document?.let {
            com.azarin.typography.desktop.TelegramAttachment(message.messageId, it.fileId, it.fileName ?: "document", "Файл", message.caption.orEmpty())
        } ?: message.photo?.lastOrNull()?.let {
            val name = if (prototype) "prototype" else "photo"
            com.azarin.typography.desktop.TelegramAttachment(message.messageId, it.fileId, "$name-${message.messageId}.jpg",
                if (prototype) "Прототип" else "Фото", caption)
        }
        if (file != null) runCatching {
            if (attachments.find(orders.scope, chat, message.messageId) == null)
                attachments.store(orders.scope, chat, file.copy(at = message.date.toLong() * 1000))
        }
            .onFailure { journal.warning("Вложения", "Не удалось записать файл в архив.") }
    }

    internal fun archiveMessage(chatId: Long, author: ChatAuthor, body: String, client: ChatClient? = null) {
        runCatching { archive.append(chatId, author, body, client) }.onFailure {
            logger.warn("Не удалось сохранить сообщение в локальную историю.")
        }
    }

    internal fun displayName(chatId: Long): String {
        val profile = archive.profile(chatId)
        return profile?.preferredName ?: likelyName(profile?.name.orEmpty()) ?: "Клиент"
    }

    internal fun telegramUsername(chatId: Long): String? =
        archive.profile(chatId)?.username?.takeIf(String::isNotBlank)?.let { orderContact("@$it") }

    internal fun rememberName(chatId: Long, name: String) {
        runCatching { archive.rememberName(chatId, name) }.onSuccess { askedName.remove(chatId) }
            .onFailure { logger.warn("Не удалось сохранить имя для обращения.") }
    }

    private fun showFlow(bot: Bot, chatId: Long, text: String, buttons: InlineKeyboardMarkup) {
        sendOrEditMessage(bot, chatId, text, buttons, markdown = false)
    }

    internal fun MessageHandlerEnvironment.toTextHandlerEnvironment(): TextHandlerEnvironment {
        return TextHandlerEnvironment(bot, update, message, message.text!!)
    }

    internal fun showMainMenu(bot: Bot, chatId: Long, editPrevious: Boolean = true) {
        sendArtworkOrText(bot, chatId, ArtworkSlot.HOME, "${settings.shop}\n\n${settings.greeting}",
            keyboardFactory.buildMainMenu(), editPrevious, markdown = false)
    }

    internal fun startLlmChat(bot: Bot, chatId: Long) {
        val session = sessionManager.getSession(chatId)
        if (session.mode != UserMode.LLM_CHAT) {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.LLM_CHAT))
        }
        sendArtworkOrText(bot, chatId, ArtworkSlot.AI, "Расскажите, что хотите напечатать или узнать. Можно написать своими словами — я уточню детали и при необходимости соберу заявку.",
            keyboardFactory.aiChat(), editPrevious = false, markdown = false)
    }

    private fun picture(slot: ArtworkSlot) = artwork.picture(slot, settings.telegramArtwork[slot])

    internal fun sendArtworkOrText(
        bot: Bot, chatId: Long, slot: ArtworkSlot, text: String, replyMarkup: InlineKeyboardMarkup?,
        editPrevious: Boolean = true, markdown: Boolean = false
    ) {
        val photo = picture(slot)
        if (photo == null) sendOrEditMessage(bot, chatId, text, replyMarkup, editPrevious, markdown)
        else sendPhotoMessage(bot, chatId, slot, text, replyMarkup, markdown, photo)
    }

    internal fun sendEstimate(bot: Bot, record: WorkOrder, raw: String, source: String): Boolean {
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

    private fun sendOrderNotice(bot: Bot, order: WorkOrder, text: String): Boolean {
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
                .first?.body()?.result != null) return true
        return bot.sendMessage(destination, text).fold({ true }, { false })
    }

    internal fun sendPhotoMessage(
        bot: Bot,
        chatId: Long,
        artworkSlot: ArtworkSlot,
        text: String,
        replyMarkup: InlineKeyboardMarkup?,
        markdown: Boolean = false,
        photo: com.azarin.typography.desktop.TelegramPicture? = picture(artworkSlot)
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

}
