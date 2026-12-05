package org.example.bot

import kotlinx.serialization.encodeToString
import org.example.desktop.AppFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.slf4j.LoggerFactory

internal class SupportInbox(private val file: Path) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val active: MutableMap<Long, String> = runCatching {
        if (!Files.isRegularFile(file)) mutableMapOf()
        else {
            val text = Files.readString(file)
            if (text.trimStart().startsWith("[")) AppFiles.json.decodeFromString<Set<Long>>(text).associateWith { newToken() }.toMutableMap()
            else AppFiles.json.decodeFromString<Map<Long, String>>(text).toMutableMap()
        }
    }.getOrElse {
        logger.warn("Не удалось прочитать список активных диалогов с менеджером.")
        mutableMapOf()
    }
    private val selected = mutableMapOf<Long, Long>()

    @Synchronized
    fun isOpen(chatId: Long) = chatId in active
    @Synchronized
    fun selectedBy(managerId: Long) = selected[managerId]
    @Synchronized
    fun select(managerId: Long, chatId: Long) { selected[managerId] = chatId }
    @Synchronized
    fun clearSelection(managerId: Long) { selected.remove(managerId) }

    @Synchronized
    fun token(chatId: Long): String? = active[chatId]

    fun newToken(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    @Synchronized
    fun open(chatId: Long, token: String = newToken()) {
        if (active.putIfAbsent(chatId, token) == null) save()
    }

    @Synchronized
    fun close(chatId: Long, expected: String? = null): Boolean {
        if (expected != null && active[chatId] != expected) return false
        val closed = active.remove(chatId) != null
        if (closed) save()
        selected.values.removeAll { it == chatId }
        return closed
    }

    private fun save() {
        runCatching { AppFiles.write(file, AppFiles.json.encodeToString(active)) }.onFailure {
            logger.warn("Не удалось сохранить список активных диалогов с менеджером.")
        }
    }
}
