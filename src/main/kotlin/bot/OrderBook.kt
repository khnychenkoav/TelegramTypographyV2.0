package com.azarin.typography.bot

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import java.sql.Connection
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

@Serializable
internal enum class OrderStatus(val label: String) {
    PENDING("Ожидает отправки"), NEW("Новая"), IN_WORK("В работе"), WAITING_CLIENT("Ждём клиента"),
    CONFIRMED("Согласован"), PRODUCTION("В производстве"), READY("Готов к выдаче"),
    COMPLETED("Завершён"), CANCELLED("Отменён");

    val clientVisible get() = this in setOf(CONFIRMED, PRODUCTION, READY, COMPLETED, CANCELLED)
    val closed get() = this == COMPLETED || this == CANCELLED
}

@Serializable
internal data class OrderOwner(val id: Long, val name: String)

@Serializable
internal data class PanelStatusUpdate(val scope: String, val number: Long, val revision: Long, val from: OrderStatus, val to: OrderStatus)

internal data class OrderReview(val number: Long, val client: Long, val due: Long, val rating: Int?)

@Serializable
internal data class WorkOrder(
    val number: Long,
    val client: Long,
    val dialog: String,
    val submission: String,
    val isOrder: Boolean,
    val title: String,
    val brief: String,
    val contact: String? = null,
    val imageId: String? = null,
    val status: OrderStatus = OrderStatus.PENDING,
    val owner: OrderOwner? = null,
    val price: String? = null,
    val artwork: String? = null,
    val note: String? = null,
    val confirmedDetails: String? = null,
    val pickupAddress: String? = null,
    val pickupTime: String? = null,
    val updatedAt: Long = Instant.now().toEpochMilli(),
    val closedBy: OrderOwner? = null,
    val communicatedEstimate: String? = null,
    val estimateAt: Long? = null,
    val estimateSource: String? = null,
    val files: List<TelegramAttachment> = emptyList(),
    val customerRevision: String? = null,
    val pickupBranch: String? = null,
    val createdAt: Long = 0,
    val firstResponseAt: Long? = null
) {
    val code get() = "AZ-" + number.toString().padStart(6, '0')
    val awaitingEstimate get() = isOrder && status == OrderStatus.NEW && estimateAt == null
    val customerCanEdit get() = isOrder && status in setOf(OrderStatus.NEW, OrderStatus.IN_WORK, OrderStatus.WAITING_CLIENT)
    fun attachments() = if (imageId != null && files.none { it.fileId == imageId }) {
        files + TelegramAttachment(0, imageId, "prototype.png", "Прототип")
    } else files
    fun clientSummary(): String = "$code · ${productName()}\nСтатус: ${status.label}" +
        (communicatedEstimate?.let { "\nОриентировочная стоимость: $it ₽" } ?: "") +
        (price?.takeIf { estimateAt == null && status !in setOf(OrderStatus.PENDING, OrderStatus.NEW) }?.let { "\nЦена по карточке: $it ₽" } ?: "") +
        (artwork?.let { "\nВерсия макета: $it" } ?: "") +
        (pickupAddress?.let { "\nАдрес выдачи: $it" } ?: "") + (pickupTime?.let { "\nВремя выдачи: $it" } ?: "")

    fun managerSummary() = buildString {
        append(clientSummary())
        append("\nОтветственный: ${owner?.name ?: "не назначен"}")
        estimateSource?.let { append("\nИсточник оценки: $it") }
        if (awaitingEstimate) append("\nДо взятия в работу сообщите клиенту ориентировочную стоимость.")
        append("\n\n")
        append(brief)
        if (files.isNotEmpty()) append("\n\nФайлы: " + files.joinToString(", ") { it.name })
        contact?.let { append("\n\nКонтакт: $it") }
        confirmedDetails?.let { append("\n\nСогласованные параметры: $it") }
        note?.let { append("\n\nЗаметка команды: $it") }
    }
}

@Serializable
private data class OrderBookData(val orders: List<WorkOrder> = emptyList(), val managers: List<OrderOwner> = emptyList())

internal class OrderBook(file: Path, private val db: LocalDatabase = LocalDatabase(file.toAbsolutePath().parent)) {
    val scope = file.fileName.toString().removeSuffix(".json").removePrefix("orders-")

    init {
        db.migrate("orders:$scope") {
            if (Files.exists(file)) {
                val legacy = AppFiles.json.decodeFromString<OrderBookData>(Files.readString(file))
                legacy.orders.forEach { write(it) }
                legacy.managers.forEach { writeManager(it) }
            }
        }
    }

    fun reserve(client: Long, dialog: String, key: String, actual: Boolean, title: String, brief: String,
                contact: String? = null, imageId: String? = null, files: List<TelegramAttachment> = emptyList(),
                pickupBranch: String? = null): WorkOrder {
        return db.transaction {
            findOrders("client=? AND submission=?", client, key).firstOrNull()?.let { return@transaction it }
            val number = select("SELECT COALESCE(MAX(number),0)+1 FROM orders WHERE scope=?", scope) { getLong(1) }.single()
            val branch = PickupBranch.byId(pickupBranch)
            write(WorkOrder(number, client, dialog, key, actual, title.take(100), brief.take(3200), contact, imageId,
                files = files, pickupAddress = branch?.takeIf { it != PickupBranch.DELIVERY }?.address,
                pickupBranch = pickupBranch, createdAt = Instant.now().toEpochMilli()))
        }
    }

    @Synchronized
    fun markDelivered(number: Long, quote: PendingOrder? = null): WorkOrder? = change(number) {
        if (it.status != OrderStatus.PENDING) return@change it
        val amount = rubleEstimate(quote?.estimateRub)?.takeIf { quote?.estimateDeliveredAt != null }
        it.copy(status = OrderStatus.NEW, communicatedEstimate = amount, estimateAt = quote?.estimateDeliveredAt?.takeIf { amount != null },
            estimateSource = if (amount != null) "ИИ · предварительная оценка" else null)
    }

    @Synchronized
    fun get(number: Long): WorkOrder? = db.read { findOrders("number=? AND status <> 'PENDING'", number).singleOrNull() }

    @Synchronized
    fun bySubmission(client: Long, submission: String) = db.read {
        findOrders("client=? AND submission=? AND status <> 'PENDING'", client, submission).singleOrNull()
    }

    fun attachFile(number: Long, client: Long, file: TelegramAttachment): WorkOrder? = change(number) {
        if (it.client != client || it.status.closed || it.status == OrderStatus.PENDING) return@change null
        if (it.files.any { saved -> saved.fileId == file.fileId }) it
        else it.copy(files = (it.files + file).takeLast(50))
    }

    fun revise(number: Long, client: Long, draft: AiOrderDraft, files: List<TelegramAttachment>, expected: Long): WorkOrder? = change(number) {
        if (it.client != client || !it.customerCanEdit) return@change null
        if (it.customerRevision == draft.id) return@change it
        if (it.updatedAt != expected) return@change null
        val revised = "Уточнённые параметры клиента\n\n${draft.summary()}".take(3200)
        it.copy(title = draft.product.take(100), brief = revised, files = (it.files + files).distinctBy { file -> file.fileId }.takeLast(50),
            status = OrderStatus.NEW, price = null, communicatedEstimate = null, estimateAt = null, estimateSource = null,
            confirmedDetails = null, customerRevision = draft.id)
    }

    @Synchronized
    fun attached(client: Long, token: String): WorkOrder? =
        db.read { findOrders("client=? AND dialog=? AND status <> 'PENDING' ORDER BY number DESC LIMIT 1", client, token).firstOrNull() }

    @Synchronized
    fun claim(number: Long, manager: OrderOwner): WorkOrder? = assign(number, manager, startWork = true)

    @Synchronized
    fun assignForReply(number: Long, manager: OrderOwner): WorkOrder? = assign(number, manager, startWork = false)

    private fun assign(number: Long, manager: OrderOwner, startWork: Boolean): WorkOrder? = change(number) {
        if (it.status == OrderStatus.PENDING || it.status.closed || it.owner?.id?.let { id -> id != manager.id } == true) return@change null
        if (startWork && it.awaitingEstimate) return@change null
        val next = if (it.status == OrderStatus.NEW && !it.awaitingEstimate) OrderStatus.IN_WORK else it.status
        val responded = if (!startWork && it.firstResponseAt == null) Instant.now().toEpochMilli() else it.firstResponseAt
        it.copy(owner = manager, status = next, firstResponseAt = responded)
    }

    @Synchronized
    fun recordEstimate(number: Long, amount: String, source: String): WorkOrder? {
        val price = rubleEstimate(amount) ?: return null
        return change(number) {
            if (!it.isOrder || it.status == OrderStatus.PENDING || it.status.closed) return@change null
            it.copy(communicatedEstimate = price, estimateAt = Instant.now().toEpochMilli(), estimateSource = source)
        }
    }

    @Synchronized
    fun transfer(number: Long, manager: Long, replacement: Long?): WorkOrder? = change(number) {
        if (it.status.closed || it.owner?.id != manager) return@change null
        val owner = replacement?.let { id ->
            roster().firstOrNull { it.id == id } ?: return@change null
        }
        it.copy(owner = owner)
    }

    @Synchronized
    fun managers(except: Long): List<OrderOwner> =
        roster().filter { it.id != except }.take(8)

    fun rememberManager(owner: OrderOwner) = db.read { writeManager(owner) }

    fun roster(): List<OrderOwner> = db.read {
        select("SELECT payload FROM managers WHERE scope=?", scope) { AppFiles.json.decodeFromString<OrderOwner>(getString(1)) }
            .sortedBy(OrderOwner::name)
    }

    @Synchronized
    fun setStatus(number: Long, manager: Long, status: OrderStatus): WorkOrder? = change(number) {
        if (it.owner?.id != manager || it.status.closed || status !in nextStatuses(it)) return@change null
        it.copy(status = status, closedBy = it.owner.takeIf { status.closed })
    }

    @Synchronized
    fun quickStatus(number: Long, manager: OrderOwner, status: OrderStatus): WorkOrder? = change(number) {
        if (it.status == OrderStatus.PENDING || it.status.closed) return@change null
        if (it.owner != null && it.owner.id != manager.id) return@change null
        val allowed = quickStatuses(it)
        if (status !in allowed) return@change null
        val owner = it.owner ?: manager
        it.copy(owner = owner, status = status, closedBy = owner.takeIf { status.closed })
    }

    fun setPanelStatus(number: Long, updatedAt: Long, current: OrderStatus, status: OrderStatus): WorkOrder? = change(number) {
        if (it.updatedAt != updatedAt || it.status != current || status !in panelOrderStatuses(it)) return@change null
        it.copy(status = status, closedBy = it.owner.takeIf { status.closed })
    }

    @Synchronized
    fun updateDetails(number: Long, manager: Long, price: String?, artwork: String?, note: String?, confirmedDetails: String?,
                      pickupAddress: String? = null, pickupTime: String? = null): WorkOrder? = change(number) {
        if (!it.isOrder || it.owner?.id != manager || it.status.closed) return@change null
        it.copy(price = price ?: it.price, artwork = artwork ?: it.artwork, note = note ?: it.note,
            confirmedDetails = confirmedDetails ?: it.confirmedDetails,
            pickupAddress = pickupAddress ?: it.pickupAddress, pickupTime = pickupTime ?: it.pickupTime)
    }

    @Synchronized
    fun bindDialog(number: Long, token: String): WorkOrder? = change(number) {
        if (it.status.closed || it.status == OrderStatus.PENDING) return@change null
        it.copy(dialog = token)
    }

    @Synchronized
    fun closeInquiry(client: Long, token: String) {
        val record = attached(client, token) ?: return
        if (!record.isOrder && !record.status.closed) change(record.number) {
            it.takeUnless { it.status.closed }?.copy(status = OrderStatus.COMPLETED)
        }
    }

    @Synchronized
    fun allOrders(): List<WorkOrder> = db.read { findOrders("actual=1 AND status <> 'PENDING' ORDER BY updated DESC") }

    fun queue(): List<WorkOrder> = db.read { findOrders("status NOT IN ('PENDING','COMPLETED','CANCELLED')") }
        .sortedWith(compareBy<WorkOrder> { it.owner != null }.thenByDescending { it.updatedAt })

    fun clientOrders(client: Long): List<WorkOrder> = db.read {
        findOrders("client=? AND actual=1 AND status <> 'PENDING' ORDER BY updated DESC", client)
    }

    @Synchronized
    fun scheduleReview(orderNumber: Long, client: Long, dueAt: Long) = db.transaction {
        exec("INSERT OR IGNORE INTO order_reviews(scope,number,client,due,sent) VALUES (?,?,?,?,0)",
            scope, orderNumber, client, dueAt)
    }

    fun dueReviews(now: Long, limit: Int = 10): List<OrderReview> = db.read {
        select("""SELECT number,client,due,rating FROM order_reviews
            WHERE scope=? AND sent=0 AND due<=? ORDER BY due LIMIT ?""", scope, now, limit.coerceIn(1, 50)) {
            val rating = getInt(4).takeUnless { wasNull() }
            OrderReview(getLong(1), getLong(2), getLong(3), rating)
        }
    }

    @Synchronized
    fun markReviewSent(number: Long, at: Long) = db.transaction {
        exec("UPDATE order_reviews SET sent=1,sent_at=? WHERE scope=? AND number=?", at, scope, number)
    }

    @Synchronized
    fun recordRating(number: Long, client: Long, rating: Int, at: Long): OrderReview? = db.transaction {
        val row = select("""SELECT number,client,due,rating FROM order_reviews
            WHERE scope=? AND number=? AND client=? AND rating IS NULL""", scope, number, client) {
            val current = getInt(4).takeUnless { wasNull() }
            OrderReview(getLong(1), getLong(2), getLong(3), current)
        }.singleOrNull() ?: return@transaction null
        exec("UPDATE order_reviews SET rating=?,rated_at=? WHERE scope=? AND number=?", rating, at, scope, number)
        row.copy(rating = rating)
    }

    /** Creates a visible manager card for a low review. */
    @Synchronized
    fun reviewCase(client: Long, title: String, brief: String, key: String, contact: String? = null): WorkOrder {
        db.read { findOrders("client=? AND submission=?", client, key).firstOrNull() }?.let { return it }
        val created = reserve(client, "review-$key", key, false, title, brief, contact)
        return markDelivered(created.number) ?: created
    }

    private fun change(number: Long, transform: (WorkOrder) -> WorkOrder?): WorkOrder? = db.transaction {
        val existing = findOrders("number=?", number).singleOrNull() ?: return@transaction null
        val changed = transform(existing) ?: return@transaction null
        if (changed == existing) existing else write(changed.copy(updatedAt = maxOf(Instant.now().toEpochMilli(), existing.updatedAt + 1)))
    }

    private fun Connection.findOrders(filter: String, vararg args: Any?) =
        select("SELECT payload FROM orders WHERE scope=? AND $filter", scope, *args) {
            AppFiles.json.decodeFromString<WorkOrder>(getString(1))
        }

    private fun Connection.writeManager(owner: OrderOwner) {
        exec("INSERT OR REPLACE INTO managers VALUES (?,?,?)", scope, owner.id, AppFiles.json.encodeToString(owner))
    }

    private fun Connection.write(order: WorkOrder): WorkOrder {
        exec("INSERT OR REPLACE INTO orders VALUES (?,?,?,?,?,?,?,?,?)", scope, order.number, order.client,
            order.status.name, if (order.isOrder) 1 else 0, order.updatedAt, AppFiles.json.encodeToString(order), order.submission, order.dialog)
        order.owner?.let { writeManager(it) }
        return order
    }
}

internal fun panelOrderStatuses(order: WorkOrder): List<OrderStatus> = when {
    !order.isOrder -> emptyList()
    order.status == OrderStatus.NEW && order.awaitingEstimate -> listOf(OrderStatus.CANCELLED)
    order.status == OrderStatus.NEW -> listOf(OrderStatus.IN_WORK, OrderStatus.CANCELLED)
    else -> nextStatuses(order)
}

internal fun quickStatuses(order: WorkOrder): List<OrderStatus> = when {
    order.status.closed || order.status == OrderStatus.PENDING -> emptyList()
    order.status == OrderStatus.NEW -> listOf(OrderStatus.IN_WORK, OrderStatus.CANCELLED)
    order.status == OrderStatus.IN_WORK || order.status == OrderStatus.WAITING_CLIENT ->
        if (order.isOrder) listOf(OrderStatus.CONFIRMED, OrderStatus.PRODUCTION, OrderStatus.READY, OrderStatus.CANCELLED)
        else listOf(OrderStatus.COMPLETED, OrderStatus.CANCELLED)
    order.status == OrderStatus.CONFIRMED -> listOf(OrderStatus.PRODUCTION, OrderStatus.READY, OrderStatus.CANCELLED)
    order.status == OrderStatus.PRODUCTION -> listOf(OrderStatus.READY, OrderStatus.COMPLETED, OrderStatus.CANCELLED)
    order.status == OrderStatus.READY -> listOf(OrderStatus.COMPLETED, OrderStatus.IN_WORK)
    else -> nextStatuses(order)
}

internal fun nextStatuses(order: WorkOrder): List<OrderStatus> {
    val common = when (order.status) {
        OrderStatus.IN_WORK -> listOf(OrderStatus.WAITING_CLIENT)
        OrderStatus.WAITING_CLIENT -> listOf(OrderStatus.IN_WORK)
        else -> emptyList()
    }
    val progress = when (order.status) {
        OrderStatus.IN_WORK, OrderStatus.WAITING_CLIENT -> if (order.isOrder) listOf(OrderStatus.CONFIRMED) else listOf(OrderStatus.COMPLETED)
        OrderStatus.CONFIRMED -> listOf(OrderStatus.IN_WORK, OrderStatus.PRODUCTION)
        OrderStatus.PRODUCTION -> listOf(OrderStatus.READY)
        OrderStatus.READY -> listOf(OrderStatus.COMPLETED)
        else -> emptyList()
    }
    return if (order.status.closed || order.status in listOf(OrderStatus.PENDING, OrderStatus.NEW)) emptyList()
        else common + progress + OrderStatus.CANCELLED
}
