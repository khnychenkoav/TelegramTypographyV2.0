package com.azarin.typography.state

import com.azarin.typography.desktop.AppFiles
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class UserRepository(private val storagePath: String = "data/users.txt") {

    private val logger = LoggerFactory.getLogger(javaClass)
    private val userIds: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap())

    init {
        loadUsers()
    }

    @Synchronized
    internal fun reload() {
        userIds.clear()
        loadUsers()
    }

    private fun loadUsers() {
        val file = File(storagePath)
        if (file.exists()) {
            try {
                file.forEachLine { line ->
                    line.toLongOrNull()?.let { userIds.add(it) }
                }
                logger.info("Загружено {} уникальных ID пользователей из {}", userIds.size, storagePath)
            } catch (e: Exception) {
                logger.error("Ошибка при загрузке ID пользователей из файла $storagePath", e)
            }
        } else {
            logger.info("Файл с пользователями {} не найден. Будет создан новый.", storagePath)
            file.absoluteFile.parentFile.mkdirs()
        }
    }

    /**
     * Добавляет пользователя, если его еще нет, и сохраняет в файл.
     */
    @Synchronized
    fun addUser(chatId: Long) {
        if (chatId !in userIds) {
            try {
                File(storagePath).appendText("$chatId\n")
                userIds.add(chatId)
            } catch (e: Exception) {
                logger.error("Не удалось сохранить нового пользователя в файл $storagePath", e)
            }
        }
    }

    /**
     * Возвращает список всех ID пользователей.
     */
    @Synchronized
    fun removeUser(chatId: Long) {
        if (chatId !in userIds) return
        val updated = userIds - chatId
        AppFiles.write(File(storagePath).absoluteFile.toPath(), updated.joinToString("\n", postfix = "\n"))
        userIds.remove(chatId)
    }

    operator fun contains(chatId: Long) = chatId in userIds

    fun count() = userIds.size

    fun getAllUserIds(): Set<Long> {
        return userIds.toSet()
    }
}
