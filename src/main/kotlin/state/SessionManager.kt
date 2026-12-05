package org.example.state

import java.util.concurrent.ConcurrentHashMap

class SessionManager {
    private val sessions = ConcurrentHashMap<Long, UserSession>()

    fun getSession(userId: Long): UserSession {
        return sessions.computeIfAbsent(userId) { UserSession() }
    }

    fun updateSession(userId: Long, newSession: UserSession) {
        sessions[userId] = newSession
    }

    fun updateMessage(chatId: Long, expected: UserSession, messageId: Long, photo: Boolean = false) {
        sessions.computeIfPresent(chatId) { _, current ->
            if (current === expected) {
                current.lastBotMessageId = messageId
                current.lastBotMessageWasPhoto = photo
            }
            current
        }
    }

    fun resetSession(userId: Long) {
        sessions[userId] = UserSession()
    }
}
