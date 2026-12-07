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
    private val guards = Array(64) { Any() }

    private fun guard(chat: Long) = guards[chat.hashCode() and (guards.size - 1)]

    fun getSession(userId: Long): UserSession = sessions[userId] ?: synchronized(guard(userId)) {
        sessions[userId] ?: (db?.read {
            select("SELECT payload FROM sessions WHERE scope=? AND chat=?", scope, userId) {
                AppFiles.json.decodeFromString<UserSession>(getString(1))
            }.singleOrNull()
        } ?: UserSession()).also { sessions[userId] = it }
    }

    fun updateSession(userId: Long, newSession: UserSession) = synchronized(guard(userId)) {
        write(userId, newSession)
        sessions[userId] = newSession
    }

    fun updateMessage(chatId: Long, expected: UserSession, messageId: Long, photo: Boolean = false) {
        synchronized(guard(chatId)) {
            val current = sessions[chatId] ?: return
            if (current !== expected) return
            if (current.lastBotMessageId == messageId && current.lastBotMessageWasPhoto == photo) return
            write(chatId, current.copy(lastBotMessageId = messageId, lastBotMessageWasPhoto = photo))
            current.lastBotMessageId = messageId
            current.lastBotMessageWasPhoto = photo
        }
    }

    fun persistHistory(chatId: Long, history: MutableList<Pair<String, String>>) {
        synchronized(guard(chatId)) {
            val current = sessions[chatId] ?: return
            if (current.conversationHistory === history) write(chatId, current)
        }
    }

    private fun write(chatId: Long, session: UserSession) {
        if (db == null) return
        val data = synchronized(session.conversationHistory) { AppFiles.json.encodeToString(session) }
        db.read { exec("INSERT OR REPLACE INTO sessions VALUES (?,?,?)", scope, chatId, data) }
    }

    fun resetSession(userId: Long) = updateSession(userId, UserSession())

    internal fun clearAiContext(chat: Long) = synchronized(guard(chat)) {
        val current = getSession(chat).copy(conversationHistory = mutableListOf(), contextClearedAt = System.currentTimeMillis(),
            lastUserTextMessage = null)
        val store = db
        if (store != null) {
            store.transaction {
                exec("INSERT OR REPLACE INTO sessions VALUES (?,?,?)", scope, chat, AppFiles.json.encodeToString(current))
                exec("""DELETE FROM dialog_state WHERE scope=? AND chat=? AND kind IN (
                    'quote-order-parameters','retrieved-facts','handoff','asked-name','ai-choices','ai-draft','repeat-preview',
                    'customer-order-edit','reply-file','ai-quote-offer'
                )""", scope, chat)
            }
        }
        sessions[chat] = current
    }
}
