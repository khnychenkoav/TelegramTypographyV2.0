package org.example.bot

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.example.desktop.AppFiles
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

@Serializable
internal enum class OrderStatus(val label: String) {
    PENDING("Ожидает отправки"), NEW("Новая"), IN_WORK("В работе"), WAITING_CLIENT("Ждём клиента"),
    CONFIRMED("Согласован"), PRODUCTION("В производстве"), READY("Готов к выдаче"),
    COMPLETED("Завершён"), CANCELLED("Отменён");

    val closed get() = this == COMPLETED || this == CANCELLED
}

@Serializable
internal data class OrderOwner(val id: Long, val name: String)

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
    val updatedAt: Long = Instant.now().toEpochMilli()
) {
    val code get() = "AZ-" + number.toString().padStart(6, '0')
    fun clientSummary(): String = "$code · $title\nСтатус: ${status.label}" +
        (price?.let { "\nСогласованная цена: $it ₽" } ?: "") +
        (artwork?.let { "\nВерсия макета: $it" } ?: "") +
        (pickupAddress?.let { "\nАдрес выдачи: $it" } ?: "") + (pickupTime?.let { "\nВремя выдачи: $it" } ?: "")

    fun managerSummary() = buildString {
        append(clientSummary())
        append("\nОтветственный: ${owner?.name ?: "не назначен"}")
        append("\n\n")
        append(brief)
        contact?.let { append("\n\nКонтакт: $it") }
        confirmedDetails?.let { append("\n\nСогласованные параметры: $it") }
        note?.let { append("\n\nЗаметка команды: $it") }
    }
}

@Serializable
private data class OrderBookData(val orders: List<WorkOrder> = emptyList(), val managers: List<OrderOwner> = emptyList())

internal class OrderBook(private val file: Path) {
    private val initial = if (Files.exists(file)) AppFiles.json.decodeFromString<OrderBookData>(Files.readString(file)) else OrderBookData()
    private val entries = initial.orders.associateBy(WorkOrder::number).toMutableMap()
    private val knownManagers = initial.managers.associateBy(OrderOwner::id).toMutableMap()

    @Synchronized
    fun reserve(client: Long, dialog: String, key: String, actual: Boolean, title: String, brief: String,
                contact: String? = null, imageId: String? = null): WorkOrder {
        entries.values.firstOrNull { it.client == client && it.submission == key }?.let { return it }
        val number = (entries.keys.maxOrNull() ?: 0L) + 1
        return save(WorkOrder(number, client, dialog, key, actual, title.take(100), brief.take(3200), contact, imageId))
    }

    @Synchronized
    fun markDelivered(number: Long): WorkOrder? = change(number) {
        if (it.status == OrderStatus.PENDING) it.copy(status = OrderStatus.NEW) else it
    }

    @Synchronized
    fun get(number: Long): WorkOrder? = entries[number]?.takeUnless { it.status == OrderStatus.PENDING }

    @Synchronized
    fun attached(client: Long, token: String): WorkOrder? =
        entries.values.lastOrNull { it.client == client && it.dialog == token && it.status != OrderStatus.PENDING }

    @Synchronized
    fun claim(number: Long, manager: OrderOwner): WorkOrder? = change(number) {
        if (it.status == OrderStatus.PENDING || it.status.closed || it.owner?.id?.let { id -> id != manager.id } == true) return@change null
        it.copy(owner = manager, status = if (it.status == OrderStatus.NEW) OrderStatus.IN_WORK else it.status)
    }

    @Synchronized
    fun transfer(number: Long, manager: Long, replacement: Long?): WorkOrder? = change(number) {
        if (it.status.closed || it.owner?.id != manager) return@change null
        val owner = replacement?.let { id ->
            knownManagers[id] ?: return@change null
        }
        it.copy(owner = owner)
    }

    @Synchronized
    fun managers(except: Long): List<OrderOwner> =
        knownManagers.values.filter { it.id != except }.sortedBy(OrderOwner::name).take(8)

    @Synchronized
    fun setStatus(number: Long, manager: Long, status: OrderStatus): WorkOrder? = change(number) {
        if (it.owner?.id != manager || it.status.closed || status !in nextStatuses(it)) return@change null
        it.copy(status = status)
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
        if (!record.isOrder && !record.status.closed) save(record.copy(status = OrderStatus.COMPLETED))
    }

    @Synchronized
    fun allOrders(): List<WorkOrder> = entries.values.filter { it.isOrder && it.status != OrderStatus.PENDING }
        .sortedByDescending(WorkOrder::updatedAt)

    @Synchronized
    fun queue(): List<WorkOrder> = entries.values.filter { !it.status.closed && it.status != OrderStatus.PENDING }
        .sortedWith(compareBy<WorkOrder> { it.owner != null }.thenByDescending { it.updatedAt })

    @Synchronized
    fun clientOrders(client: Long): List<WorkOrder> = entries.values.filter {
        it.client == client && it.isOrder && it.status != OrderStatus.PENDING
    }.sortedByDescending(WorkOrder::updatedAt)

    private fun change(number: Long, transform: (WorkOrder) -> WorkOrder?): WorkOrder? {
        val existing = entries[number] ?: return null
        val changed = transform(existing) ?: return null
        return if (changed == existing) existing else save(changed.copy(updatedAt = Instant.now().toEpochMilli()))
    }

    private fun save(order: WorkOrder): WorkOrder {
        val snapshot = entries + (order.number to order)
        val managers = order.owner?.let { knownManagers + (it.id to it) } ?: knownManagers
        AppFiles.write(file, AppFiles.json.encodeToString(OrderBookData(snapshot.values.toList(), managers.values.toList())))
        entries[order.number] = order
        order.owner?.let { knownManagers[it.id] = it }
        return order
    }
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
