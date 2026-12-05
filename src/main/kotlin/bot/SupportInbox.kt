package org.example.bot

import kotlinx.serialization.encodeToString
import org.example.desktop.AppFiles
import java.nio.file.Files
import java.nio.file.Path
import org.slf4j.LoggerFactory

internal class SupportInbox(private val file: Path) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val active: MutableSet<Long> = runCatching {
        if (Files.isRegularFile(file)) AppFiles.json.decodeFromString<Set<Long>>(Files.readString(file)).toMutableSet()
        else mutableSetOf()
    }.getOrElse {
        logger.warn("Не удалось прочитать список активных диалогов с менеджером.")
        mutableSetOf()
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
    fun open(chatId: Long) {
        if (active.add(chatId)) save()
    }

    @Synchronized
    fun close(chatId: Long): Boolean {
        val closed = active.remove(chatId)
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
