package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Instant
import kotlin.io.path.readText
import kotlin.io.path.useLines

@Serializable
enum class ChatAuthor(val label: String) {
    CLIENT("Клиент"), BOT("Бот"), OPERATOR("Менеджер")
}

@Serializable
data class ChatClient(val chatId: Long, val name: String, val username: String = "", val preferredName: String? = null) {
    override fun toString() = listOf(preferredName ?: name.ifBlank { "Клиент $chatId" }, username.takeIf(String::isNotBlank)?.let { "@$it" })
        .filterNotNull().joinToString(" · ")
}

@Serializable
data class ChatMessage(
    val utc: Long, val author: ChatAuthor, val text: String,
    val managerId: Long? = null, val managerName: String? = null,
    val orderNumber: Long? = null, val orderScope: String? = null
)

class ChatArchive internal constructor(directory: Path, private val db: LocalDatabase) {
    constructor(directory: Path) : this(directory, LocalDatabase(directory.toAbsolutePath().parent))

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init {
        db.migrate("legacy-chats") {
            if (Files.isDirectory(directory)) Files.list(directory).use { paths ->
                paths.filter { it.fileName.toString().matches(Regex("[0-9]+[.]jsonl?")) }.forEach { path ->
                    val name = path.fileName.toString()
                    val id = name.substringBefore('.').toLong()
                    if (name.endsWith(".json")) {
                        val client = runCatching { json.decodeFromString<ChatClient>(path.readText()) }.getOrNull()
                        if (client != null) saveProfile(client)
                    } else {
                        path.useLines { lines ->
                            for (line in lines) {
                                val message = runCatching { json.decodeFromString<ChatMessage>(line) }.getOrNull() ?: continue
                                writeMessage(id, message)
                            }
                        }
                    }
                }
            }
        }
    }

    fun append(chatId: Long, author: ChatAuthor, text: String, client: ChatClient? = null,
               managerId: Long? = null, managerName: String? = null, orderNumber: Long? = null, orderScope: String? = null) {
        if (chatId <= 0L || text.isBlank()) return
        db.transaction {
            val existing = readProfile(chatId)
            val updated = client?.copy(preferredName = existing?.preferredName) ?: existing
            if (updated != null && updated != existing) saveProfile(updated)
            writeMessage(chatId, ChatMessage(Instant.now().toEpochMilli(), author, text.take(4096),
                managerId, managerName, orderNumber, orderScope))
        }
    }

    fun dataVersion() = db.read { select("SELECT revision FROM archive_revision WHERE id=1") { getLong(1) }.single() }

    fun profile(chatId: Long): ChatClient? = db.read { readProfile(chatId) }

    fun rememberName(chatId: Long, name: String) {
        db.transaction {
            val existing = readProfile(chatId) ?: ChatClient(chatId, "")
            if (existing.preferredName != name) saveProfile(existing.copy(preferredName = name))
        }
    }

    private fun Connection.readProfile(chatId: Long) =
        select("SELECT payload FROM profiles WHERE chat=?", chatId) { json.decodeFromString<ChatClient>(getString(1)) }.singleOrNull()

    private fun Connection.saveProfile(client: ChatClient) {
        exec("""INSERT INTO profiles(chat,payload) VALUES (?,?) ON CONFLICT(chat) DO UPDATE SET payload=excluded.payload""",
            client.chatId, json.encodeToString(client))
    }

    private fun Connection.writeMessage(chat: Long, message: ChatMessage) {
        exec("INSERT INTO history(chat,manager,order_number,order_scope,payload) VALUES (?,?,?,?,?)",
            chat, message.managerId, message.orderNumber, message.orderScope, json.encodeToString(message))
        exec("""INSERT INTO profiles(chat,updated,payload) VALUES (?,?,?)
            ON CONFLICT(chat) DO UPDATE SET updated=MAX(profiles.updated,excluded.updated)""",
            chat, message.utc, json.encodeToString(ChatClient(chat, "")))
    }

    fun clients(): List<ChatClient> = db.read {
        select("SELECT payload FROM profiles WHERE updated>0 ORDER BY updated DESC") { json.decodeFromString<ChatClient>(getString(1)) }
    }

    fun read(chatId: Long, limit: Int): Pair<List<ChatMessage>, Boolean> = db.read {
        val latest = select("SELECT payload FROM history WHERE chat=? ORDER BY id DESC LIMIT ?", chatId, limit + 1) {
            json.decodeFromString<ChatMessage>(getString(1))
        }
        latest.take(limit).asReversed() to (latest.size > limit)
    }

    internal fun managerOrders(scope: String): Map<Long, Set<Long>> = db.read {
        select("SELECT DISTINCT manager,order_number FROM history WHERE order_scope=? AND manager IS NOT NULL AND order_number IS NOT NULL",
            scope) { getLong(1) to getLong(2) }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    internal fun managerMessages(manager: Long, scope: String, order: Long) = db.read {
        select("SELECT payload FROM history WHERE manager=? AND order_scope=? AND order_number=? ORDER BY id", manager, scope, order) {
            json.decodeFromString<ChatMessage>(getString(1))
        }
    }
}
