package com.azarin.typography.bot

import com.azarin.typography.desktop.AppSettings
import com.azarin.typography.desktop.ChatArchive
import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatClient
import com.azarin.typography.desktop.DiagnosticJournal
import com.azarin.typography.services.LocalVoiceService
import com.azarin.typography.services.ModelRole
import com.github.kotlintelegrambot.Bot
import kotlinx.coroutines.*
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client-side MAX Messenger bot runner.
 * Mirrors the Telegram client experience (greeting, 152-FZ consent, AI consultation + tools,
 * cart, orders, repeat order, voice transcription, payment links) while routing manager
 * handoffs into the shared OrderBook, ManagerInbox, and Desktop GUI with a [MAX] badge.
 */
internal class MaxBotRunner(
    private val settings: AppSettings,
    private val client: MaxBotClient,
    private val telegramBot: Bot,
    private val handler: ResponseHandler,
    private val privacy: PrivacyConsent,
    private val archive: ChatArchive,
    private val inbox: ManagerInbox,
    private val voice: LocalVoiceService,
    private val journal: DiagnosticJournal
) : Closeable {
    private val active = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollThread: Thread? = null
    @Volatile private var marker: Long? = null

    fun start() {
        if (!active.compareAndSet(false, true)) return
        pollThread = Thread.ofVirtual().name("max-bot-poller").start {
            runCatching {
                val me = client.getMe()
                journal.info("MAX", "MAX-бот запущен: ${me.name} (ID ${me.userId}).")
            }.onFailure {
                journal.warning("MAX", "Не удалось проверить /me в MAX API: ${it.message}")
            }
            while (active.get()) {
                try {
                    val batch = client.getUpdates(marker, 25)
                    if (batch.marker != null) marker = batch.marker
                    batch.updates.forEach { update ->
                        scope.launch {
                            runCatching { handleUpdate(update) }
                                .onFailure { journal.warning("MAX", "Ошибка обработки события MAX: ${it.message}") }
                        }
                    }
                } catch (e: Exception) {
                    if (!active.get()) break
                    journal.warning("MAX", "Сбой polling MAX API: ${e.message}. Повтор через 5 сек.")
                    runCatching { Thread.sleep(5_000) }
                }
            }
        }
    }

    fun sendToMaxChat(chatId: Long, text: String, buttons: List<List<MaxButton>> = emptyList()): Boolean {
        if (!isMaxChat(chatId)) return false
        return client.sendMessage(maxUserIdFromChat(chatId), text, buttons)
    }

    private suspend fun handleUpdate(update: MaxUpdate) {
        when (update) {
            is MaxUpdate.BotStarted -> {
                val chatId = chatIdFromMaxUser(update.userId)
                rememberMaxUser(chatId, update.userName)
                sendWelcome(update.userId, chatId)
            }
            is MaxUpdate.MessageCreated -> {
                val chatId = chatIdFromMaxUser(update.userId)
                rememberMaxUser(chatId, update.userName)
                var text = update.text.trim()

                // Handle local voice transcription for MAX audio attachments
                val audio = update.attachments.firstOrNull { it.type == "audio" && !it.url.isNullOrBlank() }
                if (audio != null && text.isBlank()) {
                    if (!settings.voice.enabled || !voice.isInstalled(settings.voice.model)) {
                        client.sendMessage(update.userId, "Голосовые сообщения сейчас не подключены. Напишите, пожалуйста, текстом.")
                        return
                    }
                    client.sendMessage(update.userId, "🎤 Распознаю голосовое сообщение…")
                    val bytes = client.downloadUrl(audio.url!!)
                    val transcript = bytes?.let { voice.transcribe(it, audio.fileName ?: "voice.ogg", settings.voice) }
                    if (transcript.isNullOrBlank()) {
                        client.sendMessage(update.userId, "Не удалось разобрать голосовое сообщение. Напишите, пожалуйста, текстом.")
                        return
                    }
                    client.sendMessage(update.userId, "🎤 Распознано: «$transcript»")
                    text = transcript
                }

                if (text.isBlank() && update.attachments.isNotEmpty()) {
                    text = "Клиент прикрепил файл(ы) из MAX: " + update.attachments.joinToString(", ") { it.fileName ?: it.type }
                }
                if (text.isBlank()) return

                archive.append(chatId, ChatAuthor.CLIENT, text, ChatClient(chatId, "[MAX] ${update.userName}"))
                handleClientText(update.userId, chatId, update.userName, text)
            }
            is MaxUpdate.MessageCallback -> {
                val chatId = chatIdFromMaxUser(update.userId)
                rememberMaxUser(chatId, update.userName)
                client.answerCallback(update.callbackId)
                handleCallback(update.userId, chatId, update.userName, update.payload)
            }
        }
    }

    private fun rememberMaxUser(chatId: Long, name: String) {
        handler.userRepository.addUser(chatId)
    }

    private fun mainMenuButtons(): List<List<MaxButton>> = listOf(
        listOf(MaxButton("🛒 Корзина", "max:cart"), MaxButton("📦 Мои заказы", "max:orders")),
        listOf(MaxButton("👤 Связаться с менеджером", "max:manager"), MaxButton("📍 Контакты", "max:contacts"))
    )

    private fun sendWelcome(userId: Long, chatId: Long) {
        if (!privacy.accepted(chatId)) {
            val terms = privacy.currentTerms()
            val policyLink = terms?.policyUrl ?: ConsentTerms.DEFAULT_POLICY_URL
            val text = "Здравствуйте! Вы в типографии «${settings.shop}».\n\n" +
                "Перед началом работы подтвердите согласие на обработку персональных данных (152-ФЗ РФ)."
            client.sendMessage(userId, text, listOf(
                listOf(MaxButton("📄 Политика ПДн", url = policyLink)),
                listOf(MaxButton("✅ Согласен на обработку ПДн", "max:consent:ok"))
            ))
            return
        }
        val body = "${settings.shop}\n\n${settings.greeting}"
        client.sendMessage(userId, body, mainMenuButtons())
        archive.append(chatId, ChatAuthor.BOT, body)
    }

    private suspend fun handleCallback(userId: Long, chatId: Long, userName: String, payload: String) {
        when {
            payload == "max:consent:ok" -> {
                privacy.acceptDirect(chatId)
                sendWelcome(userId, chatId)
            }
            payload == "max:cart" -> sendCart(userId, chatId)
            payload == "max:orders" -> sendOrders(userId, chatId)
            payload == "max:contacts" -> {
                client.sendMessage(userId, settings.information.ifBlank { "Контакты типографии «${settings.shop}»." }, mainMenuButtons())
            }
            payload == "max:manager" -> handoffToManager(userId, chatId, userName, "Клиент из MAX запросил связь с менеджером.")
            payload == "max:order:submit" -> submitCartOrder(userId, chatId, userName)
            payload.startsWith("max:repeat:") -> {
                val num = payload.removePrefix("max:repeat:").toLongOrNull() ?: return
                val rec = handler.orders.get(num)?.takeIf { it.client == chatId && it.isOrder } ?: return
                handler.orderCarts[chatId] = OrderCart(listOf(
                    CartItem(rec.title, "как в ${rec.code}", (rec.confirmedDetails ?: rec.brief).take(240), rec.communicatedEstimate)
                ))
                client.sendMessage(userId, "Заказ ${rec.code} (${rec.title}) добавлен в корзину. Оставляем те же параметры или что-то поменяем?",
                    listOf(listOf(MaxButton("✅ Оформить повтор", "max:order:submit"), MaxButton("🛒 Корзина", "max:cart"))))
            }
        }
    }

    private suspend fun handleClientText(userId: Long, chatId: Long, userName: String, text: String) {
        if (!privacy.accepted(chatId)) {
            sendWelcome(userId, chatId)
            return
        }
        when (text.lowercase()) {
            "/start", "меню" -> { sendWelcome(userId, chatId); return }
            "/cart", "корзина" -> { sendCart(userId, chatId); return }
            "/orders", "мои заказы" -> { sendOrders(userId, chatId); return }
        }
        if (handler.support.isOpen(chatId)) {
            val token = handler.support.token(chatId).orEmpty()
            val header = "[MAX] $userName:\n$text\n\nДиалог::$token::\n👤 UserID::$chatId::"
            inbox.post(telegramBot, chatId, header)
            inbox.received(chatId)
            return
        }
        val model = (handler.models.select(ModelRole.SMART) ?: handler.models.select(ModelRole.FAST))?.second
        if (model == null) {
            handoffToManager(userId, chatId, userName, text)
            return
        }
        val session = handler.sessionManager.getSession(chatId)
        val cart = handler.orderCarts[chatId] ?: OrderCart()
        val systemPrompt = buildConsultationSystemPrompt(settings, cart)
        val history = session.conversationHistory.takeLast(10)
        val reply = runCatching {
            model.generateWithHistory(systemPrompt, history, text)
        }.getOrNull()?.trim().orEmpty()
        if (reply.isBlank()) {
            client.sendMessage(userId, "Не удалось получить ответ ИИ. Могу сразу передать ваш запрос менеджеру.", mainMenuButtons())
            return
        }
        val nextHistory = (session.conversationHistory + (text to reply)).takeLast(14).toMutableList()
        handler.sessionManager.updateSession(chatId, session.copy(conversationHistory = nextHistory))
        archive.append(chatId, ChatAuthor.BOT, reply)
        client.sendMessage(userId, reply, mainMenuButtons())
    }

    private fun sendCart(userId: Long, chatId: Long) {
        val cart = handler.orderCarts[chatId] ?: OrderCart()
        if (cart.items.isEmpty()) {
            client.sendMessage(userId, "Корзина пока пуста. Напишите, что нужно напечатать, и я рассчитаю стоимость.", mainMenuButtons())
            return
        }
        val body = buildString {
            appendLine("Корзина заказа (${cart.items.size} поз.):")
            cart.items.forEachIndexed { idx, item -> appendLine(item.lineSummary(idx + 1)) }
        }.trim()
        client.sendMessage(userId, body, listOf(
            listOf(MaxButton("✅ Оформить заявку", "max:order:submit")),
            listOf(MaxButton("👤 К менеджеру", "max:manager"))
        ))
    }

    private fun sendOrders(userId: Long, chatId: Long) {
        val known = handler.orders.clientOrders(chatId).take(5)
        if (known.isEmpty()) {
            client.sendMessage(userId, "У вас пока нет оформленных заказов.", mainMenuButtons())
            return
        }
        val text = known.joinToString("\n\n") { "${it.code} · ${it.status.label}\n${it.title}" }
        val buttons = known.take(3).map { listOf(MaxButton("🔄 Повторить ${it.code}", "max:repeat:${it.number}")) } + mainMenuButtons()
        client.sendMessage(userId, "Ваши заказы:\n\n$text", buttons)
    }

    private fun submitCartOrder(userId: Long, chatId: Long, userName: String) {
        val cart = handler.orderCarts[chatId] ?: OrderCart()
        if (cart.items.isEmpty()) {
            sendCart(userId, chatId)
            return
        }
        val title = cart.items.first().product
        val brief = cart.items.mapIndexed { idx, item -> item.lineSummary(idx + 1) }.joinToString("\n")
        val token = handler.support.newToken()
        val reserved = handler.orders.reserve(
            client = chatId, dialog = token, key = "max-${System.currentTimeMillis()}", actual = true,
            title = title, brief = brief, contact = "MAX: $userName (ID $userId)"
        )
        val order = handler.orders.markDelivered(reserved.number) ?: reserved
        handler.support.open(chatId, token)
        handler.orderCarts.remove(chatId)
        inbox.post(telegramBot, chatId, "🆕 Заявка из MAX · ${order.code}\nКлиент: [MAX] $userName\n\n$brief\n\n${orderAnchor(order)}")
        inbox.received(chatId)
        val msg = "Заявка ${order.code} передана менеджеру! Ответ придёт прямо сюда в MAX."
        archive.append(chatId, ChatAuthor.BOT, msg, orderNumber = order.number, orderScope = handler.orders.scope)
        client.sendMessage(userId, msg, mainMenuButtons())
    }

    private fun handoffToManager(userId: Long, chatId: Long, userName: String, note: String) {
        val token = handler.support.token(chatId) ?: handler.support.newToken().also { handler.support.open(chatId, it) }
        inbox.post(telegramBot, chatId, "💬 Обращение из MAX · [MAX] $userName\n\n$note\n\nДиалог::$token::\n👤 UserID::$chatId::")
        inbox.received(chatId)
        client.sendMessage(userId, "Передал диалог менеджеру — он ответит вам прямо здесь в MAX.", mainMenuButtons())
    }

    private fun buildConsultationSystemPrompt(settings: AppSettings, cart: OrderCart): String = buildString {
        appendLine("Ты — вежливый консультант типографии «${settings.shop}» в мессенджере MAX.")
        appendLine("Помогай клиенту подобрать полиграфию, уточняй формат, тираж, бумагу и макет. Не придумывай цены без прайса.")
        if (settings.instructions.isNotBlank()) appendLine(settings.instructions.take(1200))
        if (cart.items.isNotEmpty()) {
            appendLine("Текущая корзина клиента:")
            cart.items.forEachIndexed { i, it -> appendLine(it.lineSummary(i + 1)) }
        }
    }

    override fun close() {
        active.set(false)
        scope.cancel()
        pollThread?.interrupt()
    }
}
