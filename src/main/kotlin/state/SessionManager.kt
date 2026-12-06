package com.azarin.typography.state

import kotlinx.serialization.encodeToString
import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import java.util.concurrent.ConcurrentHashMap

class SessionManager internal constructor(private val db: LocalDatabase?, private val scope: String) {
    constructor() : this(null, "")
    private val sessions = ConcurrentHashMap<Long, UserSession>()

    fun getSession(userId: Long): UserSession = sessions.computeIfAbsent(userId) {
        db?.read {
            select("SELECT payload FROM sessions WHERE scope=? AND chat=?", scope, userId) {
                AppFiles.json.decodeFromString<UserSession>(getString(1))
            }.singleOrNull()
        } ?: UserSession()
    }

    fun updateSession(userId: Long, newSession: UserSession) {
        sessions.compute(userId) { _, _ ->
            write(userId, newSession)
            newSession
        }
    }

    fun updateMessage(chatId: Long, expected: UserSession, messageId: Long, photo: Boolean = false) {
        sessions.computeIfPresent(chatId) { _, current ->
            if (current === expected) {
                current.lastBotMessageId = messageId
                current.lastBotMessageWasPhoto = photo
                write(chatId, current)
            }
            current
        }
    }

    fun persistHistory(chatId: Long, history: MutableList<Pair<String, String>>) {
        sessions.computeIfPresent(chatId) { _, current ->
            if (current.conversationHistory === history) write(chatId, current)
            current
        }
    }

    private fun write(chatId: Long, session: UserSession) {
        if (db == null) return
        val data = synchronized(session.conversationHistory) { AppFiles.json.encodeToString(session) }
        db.read { exec("INSERT OR REPLACE INTO sessions VALUES (?,?,?)", scope, chatId, data) }
    }

    fun resetSession(userId: Long) = updateSession(userId, UserSession())
}
