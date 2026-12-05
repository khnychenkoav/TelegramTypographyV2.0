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

    fun isOpen(chatId: Long) = chatId in active
    fun selectedBy(managerId: Long) = selected[managerId]
    fun select(managerId: Long, chatId: Long) { selected[managerId] = chatId }
    fun clearSelection(managerId: Long) { selected.remove(managerId) }

    fun open(chatId: Long) {
        if (active.add(chatId)) save()
    }

    fun close(chatId: Long) {
        if (active.remove(chatId)) save()
        selected.values.removeAll { it == chatId }
    }

    private fun save() {
        runCatching { AppFiles.write(file, AppFiles.json.encodeToString(active)) }.onFailure {
            logger.warn("Не удалось сохранить список активных диалогов с менеджером.")
        }
    }
}
