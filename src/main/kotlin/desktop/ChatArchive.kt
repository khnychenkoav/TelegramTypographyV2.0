package org.example.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
data class ChatMessage(val utc: Long, val author: ChatAuthor, val text: String)

class ChatArchive(private val directory: Path) {
    private val cache = ConcurrentHashMap<Long, ChatClient>()
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val revision = AtomicLong()

    @Synchronized
    fun append(chatId: Long, author: ChatAuthor, text: String, client: ChatClient? = null) {
        if (chatId <= 0L || text.isBlank()) return
        Files.createDirectories(directory)
        if (client != null) {
            val existing = profile(chatId)
            val updated = client.copy(preferredName = existing?.preferredName)
            if (existing != updated) saveProfile(updated)
        }
        val line = json.encodeToString(ChatMessage(Instant.now().toEpochMilli(), author, text.take(4096)))
        Files.writeString(historyPath(chatId), "$line\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        revision.incrementAndGet()
    }

    fun profile(chatId: Long): ChatClient? {
        cache[chatId]?.let { return it }
        val saved = runCatching { json.decodeFromString<ChatClient>(profilePath(chatId).readText()) }.getOrNull()
            ?: return null
        return cache.putIfAbsent(chatId, saved) ?: saved
    }

    @Synchronized
    fun rememberName(chatId: Long, name: String) {
        val existing = profile(chatId) ?: ChatClient(chatId, "")
        if (existing.preferredName == name) return
        saveProfile(existing.copy(preferredName = name))
        revision.incrementAndGet()
    }

    private fun saveProfile(client: ChatClient) {
        AppFiles.write(profilePath(client.chatId), json.encodeToString(client))
        cache[client.chatId] = client
    }

    fun clients(): List<ChatClient> {
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { paths ->
            paths.filter { it.fileName.toString().matches(Regex("[0-9]+\\.jsonl")) }
                .map { path -> path.fileName.toString().substringBefore('.').toLongOrNull() }
                .filter { it != null }.map { id ->
                    val chatId = requireNotNull(id)
                    val client = profile(chatId) ?: ChatClient(chatId, "")
                    client to runCatching { Files.getLastModifiedTime(historyPath(chatId)).toMillis() }.getOrDefault(0)
                }.toList().sortedByDescending { it.second }.map { it.first }
        }
    }

    fun read(chatId: Long, limit: Int): Pair<List<ChatMessage>, Boolean> {
        val path = historyPath(chatId)
        if (!Files.isRegularFile(path)) return emptyList<ChatMessage>() to false
        val latest = ArrayDeque<ChatMessage>()
        var earlier = false
        path.useLines { lines ->
            lines.forEach { line ->
                val message = runCatching { json.decodeFromString<ChatMessage>(line) }.getOrNull()
                if (message != null) {
                    if (latest.size >= limit) {
                        earlier = true
                        latest.removeFirst()
                    }
                    latest.addLast(message)
                }
            }
        }
        return latest.toList() to earlier
    }

    private fun profilePath(id: Long) = directory.resolve("$id.json")
    private fun historyPath(id: Long) = directory.resolve("$id.jsonl")
}
