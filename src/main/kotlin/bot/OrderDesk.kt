package com.azarin.typography.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.dispatcher.handlers.CallbackQueryHandlerEnvironment
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.User
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.network.fold
import com.azarin.typography.desktop.ChatArchive
import com.azarin.typography.desktop.OperationMessage
import com.azarin.typography.desktop.TelegramAttachment

internal fun managerIdentity(user: User) =
    OrderOwner(user.id, listOfNotNull(user.firstName, user.lastName).joinToString(" ").take(80))

internal fun orderButton(text: String, data: String) = InlineKeyboardButton.CallbackData(text, data)

internal fun orderAnchor(order: WorkOrder) = "Диалог::${order.dialog}::\n👤 UserID::${order.client}::"

internal class OrderDesk(
    private val book: OrderBook,
    private val support: SupportInbox,
    private val archive: ChatArchive,
    private val managerChat: Long,
    private val inbox: ManagerInbox,
    private val notesFor: (Long) -> String,
    private val onSummary: (Bot, WorkOrder, String) -> Unit,
    private val onStatus: (Bot, WorkOrder, String) -> Boolean,
    private val onEstimate: (Bot, WorkOrder, String, String) -> Boolean,
    private val onCompleted: (Bot, WorkOrder) -> Unit,
    private val onDeliveryError: () -> Unit,
    private val filesFor: (Long) -> List<TelegramAttachment> = { emptyList() },
    private val quickRepliesFor: () -> List<String> = { emptyList() },
    private val sendQuickReply: (Bot, Long, String) -> Boolean = { _, _, _ -> false },
    private val onSendPayment: ((Bot, WorkOrder) -> String?)? = null
) {
    fun queue(bot: Bot, page: Int = 0, filter: String = "all", managerId: Long = 0L, editMessageId: Long? = null) {
        val all = book.queue()
        val records = when (filter) {
            "free" -> all.filter { it.owner == null }
            "mine" -> all.filter { it.owner?.id == managerId }
            "work" -> all.filter { it.status in setOf(OrderStatus.IN_WORK, OrderStatus.CONFIRMED, OrderStatus.PRODUCTION) }
            "ready" -> all.filter { it.status == OrderStatus.READY }
            else -> all
        }
        val safePage = page.coerceIn(0, ((records.size - 1).coerceAtLeast(0)) / PAGE_SIZE)
        val visible = records.drop(safePage * PAGE_SIZE).take(PAGE_SIZE)
        val filterRow = listOf(
            orderButton(if (filter == "all") "• Все (${all.size})" else "Все (${all.size})", "$PREFIX:list:0:all"),
            orderButton(if (filter == "free") "• Свободные" else "Свободные", "$PREFIX:list:0:free"),
            orderButton(if (filter == "mine") "• Мои" else "Мои", "$PREFIX:list:0:mine"),
            orderButton(if (filter == "work") "• В работе" else "В работе", "$PREFIX:list:0:work")
        )
        val rows = mutableListOf(filterRow)
        visible.forEach {
            rows += listOf(orderButton("${it.code} · ${it.status.label} · ${it.title.take(20)}", "$PREFIX:view:${it.number}"))
        }
        val nav = buildList {
            if (safePage > 0) add(orderButton("◀ Назад", "$PREFIX:list:${safePage - 1}:$filter"))
            if (records.size > (safePage + 1) * PAGE_SIZE) add(orderButton("Дальше ▶", "$PREFIX:list:${safePage + 1}:$filter"))
        }
        if (nav.isNotEmpty()) rows += nav
        val text = if (records.isEmpty()) "В выбранной вкладке очереди пока пусто."
            else "Очередь менеджеров · ${records.size}\n\nВыберите карточку, чтобы открыть или поменять статус в 1 клик."
        val markup = InlineKeyboardMarkup.create(rows)
        if (editMessageId != null) {
            bot.editMessageText(ChatId.fromId(managerChat), editMessageId, text = text, replyMarkup = markup)
                .fold({}, { post(bot, text, markup) })
        } else post(bot, text, markup)
    }

    fun callback(env: CallbackQueryHandlerEnvironment) {
        val action = env.callbackQuery.data.split(':')
        val operation = action.getOrNull(1)
        val id = action.getOrNull(2)?.toLongOrNull() ?: return
        val msgId = env.callbackQuery.message?.messageId
        fun answer(text: String? = null) { env.bot.answerCallbackQuery(env.callbackQuery.id, text = text) }
        if (operation == "list") {
            answer()
            val filter = action.getOrNull(3) ?: "all"
            if (id in 0..Int.MAX_VALUE.toLong()) queue(env.bot, id.toInt(), filter, env.callbackQuery.from.id, msgId)
            return
        }
        val record = book.get(id)
        if (record == null) {
            answer("Карточка недоступна.")
            return
        }
        val manager = managerIdentity(env.callbackQuery.from)
        when (operation) {
            "view" -> { answer(); show(env.bot, record, msgId) }
            "qrmenu" -> {
                answer()
                val templates = quickRepliesFor().filter(String::isNotBlank)
                if (templates.isEmpty()) {
                    post(env.bot, "Шаблоны быстрых ответов не заданы. Настройте их в панели → Шаблоны.", client = record.client)
                } else {
                    val buttons = templates.mapIndexed { idx, tpl ->
                        listOf(orderButton(tpl.take(48) + if (tpl.length > 48) "…" else "", "$PREFIX:qr:$id:$idx"))
                    } + listOf(listOf(orderButton("◀ К карточке", "$PREFIX:view:$id")))
                    val body = "${record.code} · Выберите шаблон быстрого ответа клиенту:"
                    val markup = InlineKeyboardMarkup.create(buttons)
                    if (msgId != null) {
                        env.bot.editMessageText(ChatId.fromId(managerChat), msgId, text = body, replyMarkup = markup)
                            .fold({}, { post(env.bot, body, markup, record.client) })
                    } else post(env.bot, body, markup, record.client)
                }
            }
            "qr" -> {
                val idx = action.getOrNull(3)?.toIntOrNull()
                val tpl = idx?.let { quickRepliesFor().filter(String::isNotBlank).getOrNull(it) }
                if (tpl == null) { answer("Шаблон не найден."); return }
                val delivered = sendQuickReply(env.bot, record.client, tpl)
                if (delivered) {
                    inbox.handled(record.client)
                    archive.append(record.client, com.azarin.typography.desktop.ChatAuthor.OPERATOR, tpl,
                        orderNumber = record.number, orderScope = book.scope)
                    answer("Отправлено клиенту.")
                    show(env.bot, record, msgId)
                } else {
                    answer("Не удалось отправить клиенту.")
                }
            }
            "pay" -> {
                val msg = onSendPayment?.invoke(env.bot, record) ?: "Приём оплаты выключен в настройках панели."
                answer(msg.take(180))
                show(env.bot, book.get(id) ?: record, msgId)
            }
            "dialog" -> {
                val reopened = reopen(record, manager)
                answer(if (reopened != null) "Диалог открыт." else "Откройте свежую карточку и проверьте ответственного. У клиента может быть другой открытый диалог.")
                if (reopened != null) {
                    support.select(manager.id, reopened.client)
                    show(env.bot, reopened, msgId)
                }
            }
            "claim" -> {
                val owned = book.claim(id, manager)
                answer(if (owned != null) "Карточка закреплена за вами."
                    else if (record.awaitingEstimate) "Сначала отправьте клиенту ориентировочную цену." else unavailable(record))
                if (owned != null) {
                    inbox.handled(owned.client)
                    show(env.bot, owned, msgId)
                }
            }
            "qstatus" -> {
                val target = OrderStatus.entries.firstOrNull { it.name == action.getOrNull(3) }
                if (target == null) { answer("Статус не найден."); return }
                val updated = book.quickStatus(id, manager, target)
                if (updated == null) {
                    answer(unavailable(record))
                } else {
                    if (updated.status == OrderStatus.IN_WORK || updated.status.closed) inbox.handled(updated.client)
                    answer("${updated.code} → ${updated.status.label}")
                    show(env.bot, updated, msgId)
                    if (!notifyCustomer(env.bot, updated)) {
                        post(env.bot, "${updated.code}. Статус сохранён, но Telegram не доставил уведомление клиенту.", client = updated.client)
                    }
                }
            }
            "estimate" -> {
                if (!record.isOrder || book.assignForReply(id, manager) == null) { answer(unavailable(record)); return }
                answer()
                post(env.bot, "Ответьте на это сообщение ценой — можно просто число (например, 40000), диапазон (15000–50000) или «Цена: 40000». Бот отправит оценку клиенту.\n\nРедактирование::$id::", client = record.client)
            }
            "status" -> {
                if (record.owner?.id != manager.id) { answer(unavailable(record)); return }
                val status = OrderStatus.entries.firstOrNull { it.name == action.getOrNull(3) }
                if (status == null) { answer(); showStatuses(env.bot, record) }
                else {
                    val updated = book.setStatus(id, manager.id, status)
                    answer(if (updated != null) "Статус обновлён." else "Обновите карточку и выберите доступный статус.")
                    if (updated != null) updateStatusMessage(env, updated)
                }
            }
            "edit" -> {
                if (record.owner?.id != manager.id || record.status.closed) { answer(unavailable(record)); return }
                answer()
                post(env.bot, "Ответьте на это сообщение, указав только поля, которые меняются.\n\nЦена: 1200,00\nМакет: final-v3.pdf\nПараметры: согласованные материал, тираж и отделка\nАдрес: адрес пункта выдачи\nКогда: согласованное время выдачи\nЗаметка: внутренний комментарий\n\nРедактирование::${record.number}::", client = record.client)
            }
            "summary" -> {
                answer()
                summary(env.bot, record)
            }
            "files" -> {
                val allFiles = filesFor(record.client).reversed()
                if (allFiles.isEmpty()) {
                    answer("Файлов и прототипов по этому клиенту пока нет.")
                } else {
                    answer("Отправляю ${allFiles.size} файл(ов) в тему...")
                    Thread.ofVirtual().name("order-files-${record.number}").start {
                        val listText = allFiles.mapIndexed { i, f -> "${i + 1}. [${f.kind}] ${f.name}" }.joinToString("\n")
                        post(env.bot, "📎 Все файлы и прототипы по ${record.code} (${allFiles.size} шт.):\n$listText", client = record.client)
                        allFiles.forEach { att ->
                            if (!inbox.file(env.bot, record.client, att)) onDeliveryError()
                        }
                    }
                }
            }
            "pdf" -> {
                answer("Готовлю PDF с диалогом...")
                Thread.ofVirtual().name("order-pdf-${record.number}").start {
                    runCatching {
                        val messages = archive.read(record.client, 500).first
                        val profile = archive.profile(record.client)
                        val clientLabel = profile?.preferredName ?: profile?.name?.takeIf(String::isNotBlank) ?: "Клиент ${record.client}"
                        val pdf = ChatPdfExporter.render(
                            title = "Диалог · ${record.code} · $clientLabel",
                            subtitle = "Изделие: ${record.title} · Сообщений: ${messages.size}",
                            messages = messages
                        )
                        val fileName = "dialog-${record.code.replace(Regex("[^A-Za-z0-9_-]"), "_")}.pdf"
                        if (!inbox.document(env.bot, record.client, fileName, pdf, "📑 Полный диалог с клиентом по ${record.code} (${messages.size} сообщ.)")) {
                            post(env.bot, "Не удалось отправить PDF в чат менеджеров.", client = record.client)
                        }
                    }.onFailure {
                        post(env.bot, "Не удалось сформировать PDF: ${it.message ?: "ошибка экспорта"}.", client = record.client)
                    }
                }
            }
            "transfer" -> {
                if (record.owner?.id != manager.id || record.status.closed) { answer(unavailable(record)); return }
                val mode = action.getOrNull(3)
                if (mode == null) {
                    answer()
                    val rows = book.managers(manager.id).map { listOf(orderButton(it.name, "$PREFIX:transfer:$id:${it.id}")) }
                    post(env.bot, "${record.code}. Кому передать карточку? Здесь появятся коллеги, которые уже брали обращения.",
                        InlineKeyboardMarkup.create(rows + listOf(listOf(orderButton("Вернуть в свободную очередь", "$PREFIX:transfer:$id:free")))), client = record.client)
                } else {
                    val recipient = mode.toLongOrNull()
                    if (mode != "free" && recipient == null) { answer("Менеджер не найден."); return }
                    val updated = book.transfer(id, manager.id, recipient)
                    answer(if (updated != null) "Ответственный обновлён." else "Карточка уже изменилась.")
                    if (updated != null) {
                        support.clearSelection(manager.id)
                        show(env.bot, updated)
                        summary(env.bot, updated)
                    }
                }
            }
            else -> answer("Обновите карточку.")
        }
    }

    fun editFromReply(bot: Bot, anchor: String, manager: Long, text: String?): Boolean {
        val number = Regex("""Редактирование::(\d+)::$""").find(anchor)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val target = book.get(number)?.client
        val fields = text.orEmpty().lineSequence().mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon < 1) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        val raw = text.orEmpty().trim()
        val amount = fields["цена"] ?: raw.takeIf { fields.isEmpty() && Regex("""\d""").containsMatchIn(it) }
        val rangePrice = amount?.let { a ->
            val nums = Regex("""\d[\d\s\u00a0]*(?:[.,]\d{1,2})?""").findAll(a).map { it.value.replace(Regex("""[\s\u00a0]"""), "") }.toList()
            when {
                nums.size >= 2 && Regex("""(?iu)от\s+\d|\d\s*[-–—до]+\s*\d""").containsMatchIn(a) -> "${nums[0]}–${nums[1]}"
                else -> null
            }
        }
        val price = rubleEstimate(amount) ?: rangePrice
        val artwork = fields["макет"]?.takeIf { it.length in 1..160 }
        val confirmed = fields["параметры"]?.takeIf { it.length in 1..900 }
        val address = fields["адрес"]?.takeIf { it.length in 1..220 }
        val pickupTime = fields["когда"]?.takeIf { it.length in 1..160 }
        val note = fields["заметка"]?.takeIf { it.length in 1..800 }
        if (amount != null && price == null || price == null && artwork == null && note == null && confirmed == null && address == null && pickupTime == null) {
            post(bot, "Укажите хотя бы одно поле. Для цены подойдёт число, например «Цена: 1200,00».", client = target)
            return true
        }
        val updated = book.updateDetails(number, manager, price, artwork, note, confirmed, address, pickupTime)
        if (updated == null) post(bot, "Редактировать эту карточку может текущий ответственный, пока заказ открыт.", client = target)
        else if (price != null && !onEstimate(bot, updated, price, "Менеджер")) {
            post(bot, "Оценка пока не доставлена. Чтобы открыть работу, повторите отправку цены.", client = target)
        } else {
            if (price != null) inbox.handled(updated.client)
            show(bot, book.get(number) ?: updated)
        }
        return true
    }

    private fun reopen(order: WorkOrder, manager: OrderOwner): WorkOrder? = synchronized(support) {
        val token = support.token(order.client)
        if (token != null && token != order.dialog) return@synchronized null
        val owned = book.assignForReply(order.number, manager) ?: return@synchronized null
        if (token != null) return@synchronized owned
        val fresh = support.newToken()
        val updated = book.bindDialog(owned.number, fresh) ?: return@synchronized null
        support.open(order.client, fresh)
        updated
    }

    fun contactFromClient(bot: Bot, record: WorkOrder): Boolean = synchronized(support) {
        val current = support.token(record.client)
        if (current != null && current == record.dialog) return@synchronized true
        if (current != null && book.attached(record.client, current)?.isOrder == true) return@synchronized false
        if (managerChat == 0L) return@synchronized false
        val token = support.newToken()
        val updated = book.bindDialog(record.number, token) ?: return@synchronized false
        val delivered = inbox.post(bot, updated.client,
            "Клиент хочет обсудить заказ ${updated.code}.\nОтветственный: ${updated.owner?.name ?: "не назначен"}\n\n${orderAnchor(updated)}",
            markup = InlineKeyboardMarkup.create(listOf(
                orderButton("Открыть диалог", "${KeyboardFactory.MANAGER_OPEN_PREFIX}${updated.client}:$token"),
                orderButton("Карточка", "$PREFIX:view:${updated.number}")
            )))
        if (delivered) {
            if (current != null && support.close(updated.client, current)) book.closeInquiry(updated.client, current)
            support.open(updated.client, token)
            inbox.received(updated.client)
        } else onDeliveryError()
        delivered
    }

    fun changeFromPanel(bot: Bot, update: PanelStatusUpdate): String {
        if (update.scope != book.scope) throw OperationMessage("В панели открыт другой бот. Обновите список заказов.")
        val updated = book.setPanelStatus(update.number, update.revision, update.from, update.to)
            ?: throw OperationMessage("Карточка изменилась или переход недоступен. Обновите список заказов.")
        if (updated.status == OrderStatus.IN_WORK || updated.status.closed) inbox.handled(updated.client)
        val (text, buttons) = statusMessage(updated, "Статус заказа обновлён из панели.")
        val teamNotified = managerChat == 0L || runCatching { inbox.post(bot, updated.client, text, buttons) }.getOrDefault(false)
        if (!teamNotified) onDeliveryError()
        val clientNotified = notifyCustomer(bot, updated)
        val delivery = when {
            !clientNotified && !teamNotified -> "Уведомления клиенту и менеджерам не доставлены."
            !clientNotified -> "Уведомление клиенту не доставлено."
            !teamNotified -> "Уведомление менеджерам не доставлено."
            updated.status.clientVisible -> "Клиент уведомлён."
            else -> ""
        }
        return listOf("${updated.code} · ${updated.status.label}.", delivery).filter(String::isNotBlank).joinToString(" ")
    }

    private fun statusMessage(record: WorkOrder, detail: String): Pair<String, InlineKeyboardMarkup> {
        val buttons = buildList {
            add(listOf(orderButton("Карточка", "$PREFIX:view:${record.number}"), orderButton("Очередь", "$PREFIX:list:0")))
            if (nextStatuses(record).isNotEmpty()) add(listOf(orderButton("Изменить статус", "$PREFIX:status:${record.number}")))
        }
        return "${record.code} · ${record.status.label}\n$detail" to InlineKeyboardMarkup.create(buttons)
    }

    private fun updateStatusMessage(env: CallbackQueryHandlerEnvironment, record: WorkOrder) {
        val (text, markup) = statusMessage(record, "Статус ${if (record.isOrder) "заказа" else "обращения"} обновлён.")
        val message = env.callbackQuery.message
        if (message?.text?.contains("Выберите новый статус.") == true) {
            env.bot.editMessageText(ChatId.fromId(managerChat), message.messageId, text = text, replyMarkup = markup)
                .fold({}, { post(env.bot, text, markup, record.client) })
        } else post(env.bot, text, markup, record.client)
        if (!notifyCustomer(env.bot, record)) {
            post(env.bot, "${record.code}. Статус сохранён, но Telegram не доставил уведомление клиенту.", client = record.client)
        }
    }

    private fun notifyCustomer(bot: Bot, record: WorkOrder): Boolean {
        if (!record.isOrder || !record.status.clientVisible) return true
        val pickup = if (record.status == OrderStatus.READY && record.pickupAddress == null && record.pickupTime == null)
            "\nАдрес и время выдачи можно уточнить у менеджера." else ""
        val notification = "${record.clientSummary()}$pickup"
        val sent = runCatching { onStatus(bot, record, notification) }.getOrDefault(false)
        if (sent) runCatching {
            archive.append(record.client, com.azarin.typography.desktop.ChatAuthor.BOT, notification,
                orderNumber = record.number, orderScope = book.scope)
            if (record.status == OrderStatus.COMPLETED) onCompleted(bot, record)
        }.onFailure { onDeliveryError() }
        else onDeliveryError()
        return sent
    }

    private fun showStatuses(bot: Bot, record: WorkOrder) {
        val choices = nextStatuses(record)
        if (choices.isEmpty()) { post(bot, "Для ${record.code} сейчас нет доступных переходов.", client = record.client); return }
        post(bot, "${record.code} · ${record.status.label}\nВыберите новый статус.",
            InlineKeyboardMarkup.create(choices.map { listOf(orderButton(it.label, "$PREFIX:status:${record.number}:${it.name}")) }), record.client)
    }

    private fun quickLabel(status: OrderStatus): String = when (status) {
        OrderStatus.IN_WORK -> "▶️ В работу"
        OrderStatus.CONFIRMED -> "✅ Согласован"
        OrderStatus.PRODUCTION -> "🏭 В печать"
        OrderStatus.READY -> "📦 Готов"
        OrderStatus.COMPLETED -> "🏁 Выдан"
        OrderStatus.CANCELLED -> "❌ Отменить"
        OrderStatus.WAITING_CLIENT -> "⏳ Ждём клиента"
        else -> status.label
    }

    private fun show(bot: Bot, record: WorkOrder, editMessageId: Long? = null) {
        val id = record.number
        val active = support.token(record.client) == record.dialog
        val rows = buildList {
            if (active) add(listOf(orderButton("💬 Открыть диалог", "${KeyboardFactory.MANAGER_OPEN_PREFIX}${record.client}:${record.dialog}"),
                orderButton("🔒 Завершить диалог", "${KeyboardFactory.MANAGER_CLOSE_PREFIX}${record.client}:${record.dialog}")))
            if (!record.status.closed) {
                if (!active && support.token(record.client) == null) add(listOf(orderButton("💬 Возобновить диалог", "$PREFIX:dialog:$id")))
                val quick = quickStatuses(record).map { orderButton(quickLabel(it), "$PREFIX:qstatus:$id:${it.name}") }
                quick.chunked(2).forEach(::add)
                val tools = buildList {
                    if (record.isOrder) add(orderButton("💰 Цена", "$PREFIX:estimate:$id"))
                    if (record.isOrder && onSendPayment != null && !record.price.isNullOrBlank()) add(orderButton("💳 Счёт", "$PREFIX:pay:$id"))
                    if (quickRepliesFor().any(String::isNotBlank)) add(orderButton("⚡ Шаблон", "$PREFIX:qrmenu:$id"))
                    if (record.isOrder && record.owner != null) add(orderButton("✏️ Параметры", "$PREFIX:edit:$id"))
                    if (record.owner != null) add(orderButton("👤 Передать", "$PREFIX:transfer:$id"))
                }
                if (tools.isNotEmpty()) tools.chunked(3).forEach(::add)
            }
            add(listOf(orderButton("📎 Все файлы", "$PREFIX:files:$id"), orderButton("📑 Диалог в PDF", "$PREFIX:pdf:$id")))
            add(listOf(orderButton("📄 Сводка", "$PREFIX:summary:$id"), orderButton("📋 Очередь", "$PREFIX:list:0")))
        }
        val tail = if (active) "\n\n${orderAnchor(record)}" else ""
        val notes = notesFor(record.client).take(850)
        val details = listOf(record.managerSummary().take(if (notes.isBlank()) 3800 else 2840), notes)
            .filter(String::isNotBlank).joinToString("\n\n")
        val markup = InlineKeyboardMarkup.create(rows)
        val body = details + tail
        if (editMessageId != null) {
            bot.editMessageText(ChatId.fromId(managerChat), editMessageId, text = body, replyMarkup = markup)
                .fold({}, { post(bot, body, markup, record.client) })
        } else post(bot, body, markup, record.client)
    }

    private fun post(bot: Bot, text: String, markup: InlineKeyboardMarkup? = null, client: Long? = null) {
        if (!inbox.post(bot, client, text, markup)) onDeliveryError()
    }

    private fun summary(bot: Bot, record: WorkOrder) {
        val excerpts = archive.read(record.client, 16).first
            .filter { it.author != com.azarin.typography.desktop.ChatAuthor.BOT }.takeLast(8)
            .joinToString("\n") { "${it.author.label}: ${it.text.replace('\n', ' ').take(180)}" }
        onSummary(bot, record, excerpts)
    }

    private fun unavailable(record: WorkOrder): String =
        if (record.status.closed) "Карточка закрыта." else record.owner?.let { "Ответственный: ${it.name}." } ?: "Сначала возьмите карточку в работу."

    companion object {
        const val PREFIX = "orders"
        private const val PAGE_SIZE = 4
    }
}
