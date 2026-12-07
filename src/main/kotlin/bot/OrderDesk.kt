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
    private val onDeliveryError: () -> Unit
) {
    fun queue(bot: Bot, page: Int = 0) {
        val records = book.queue()
        if (page < 0 || page > (records.size - 1).coerceAtLeast(0) / PAGE_SIZE) return
        val visible = records.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        val rows = visible.map {
            listOf(orderButton("${it.code} · ${it.title.take(24)} · ${it.owner?.name?.take(16) ?: "свободна"}",
                "$PREFIX:view:${it.number}"))
        }.toMutableList()
        if (page > 0) rows.add(listOf(orderButton("Назад", "$PREFIX:list:${page - 1}")))
        if (records.size > (page + 1) * PAGE_SIZE) rows.add(listOf(orderButton("Дальше", "$PREFIX:list:${page + 1}")))
        val text = if (records.isEmpty()) "В очереди пока нет открытых заявок и обращений."
            else "Очередь менеджеров · ${records.size}\n\nСвободные карточки вверху. Откройте карточку, чтобы увидеть детали."
        post(bot, text, rows.takeIf { it.isNotEmpty() }?.let { InlineKeyboardMarkup.create(it) })
    }

    fun callback(env: CallbackQueryHandlerEnvironment) {
        val action = env.callbackQuery.data.split(':')
        val operation = action.getOrNull(1)
        val id = action.getOrNull(2)?.toLongOrNull() ?: return
        fun answer(text: String? = null) { env.bot.answerCallbackQuery(env.callbackQuery.id, text = text) }
        if (operation == "list") {
            answer()
            if (id in 0..Int.MAX_VALUE.toLong()) queue(env.bot, id.toInt())
            return
        }
        val record = book.get(id)
        if (record == null) {
            answer("Карточка недоступна.")
            return
        }
        val manager = managerIdentity(env.callbackQuery.from)
        when (operation) {
            "view" -> { answer(); show(env.bot, record) }
            "dialog" -> {
                val reopened = reopen(record, manager)
                answer(if (reopened != null) "Диалог открыт." else "Откройте свежую карточку и проверьте ответственного. У клиента может быть другой открытый диалог.")
                if (reopened != null) {
                    support.select(manager.id, reopened.client)
                    show(env.bot, reopened)
                }
            }
            "claim" -> {
                val owned = book.claim(id, manager)
                answer(if (owned != null) "Карточка закреплена за вами."
                    else if (record.awaitingEstimate) "Сначала отправьте клиенту ориентировочную цену." else unavailable(record))
                if (owned != null) {
                    inbox.handled(owned.client)
                    show(env.bot, owned)
                }
            }
            "estimate" -> {
                if (!record.isOrder || book.assignForReply(id, manager) == null) { answer(unavailable(record)); return }
                answer()
                post(env.bot, "Ответьте на это сообщение строкой «Цена: 1200». Бот отправит клиенту ориентировочную стоимость.\n\nРедактирование::$id::", client = record.client)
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
        val amount = fields["цена"]
        val price = rubleEstimate(amount)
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

    private fun show(bot: Bot, record: WorkOrder) {
        val id = record.number
        val active = support.token(record.client) == record.dialog
        val rows = buildList {
            if (active) add(listOf(orderButton("Открыть диалог", "${KeyboardFactory.MANAGER_OPEN_PREFIX}${record.client}:${record.dialog}"),
                orderButton("Завершить диалог", "${KeyboardFactory.MANAGER_CLOSE_PREFIX}${record.client}:${record.dialog}")))
            if (!record.status.closed) {
                if (!active && support.token(record.client) == null) add(listOf(orderButton("Возобновить диалог", "$PREFIX:dialog:$id")))
                if (record.awaitingEstimate) add(listOf(orderButton("Отправить оценку", "$PREFIX:estimate:$id")))
                else if (record.status == OrderStatus.NEW || record.owner == null) add(listOf(orderButton("Взять в работу", "$PREFIX:claim:$id")))
                else {
                    add(listOf(orderButton("Статус", "$PREFIX:status:$id"), orderButton("Передать коллеге", "$PREFIX:transfer:$id")))
                    if (record.isOrder) add(listOf(orderButton("Согласованные параметры", "$PREFIX:edit:$id")))
                }
            }
            add(listOf(orderButton("Сводка и переписка", "$PREFIX:summary:$id"), orderButton("Очередь", "$PREFIX:list:0")))
        }
        val tail = if (active) "\n\n${orderAnchor(record)}" else ""
        val notes = notesFor(record.client).take(850)
        val details = listOf(record.managerSummary().take(if (notes.isBlank()) 3800 else 2840), notes)
            .filter(String::isNotBlank).joinToString("\n\n")
        post(bot, details + tail, InlineKeyboardMarkup.create(rows), record.client)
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
