package com.azarin.typography.desktop

import kotlinx.serialization.KSerializer
import java.util.concurrent.ConcurrentHashMap

internal class DialogState<T : Any>(
    private val db: LocalDatabase?, private val scope: String, private val kind: String, private val serializer: KSerializer<T>
) {
    private val memory = ConcurrentHashMap<Long, T>()

    operator fun get(chat: Long): T? = if (db == null) memory[chat] else db.read {
        select("SELECT payload FROM dialog_state WHERE scope=? AND kind=? AND chat=?", scope, kind, chat) {
            AppFiles.json.decodeFromString(serializer, getString(1))
        }.singleOrNull()
    }

    operator fun set(chat: Long, value: T) {
        if (db == null) memory[chat] = value
        else db.read {
            exec("INSERT OR REPLACE INTO dialog_state VALUES (?,?,?,?)", scope, kind, chat, AppFiles.json.encodeToString(serializer, value))
        }
    }

    fun remove(chat: Long): T? {
        if (db == null) return memory.remove(chat)
        return db.transaction {
            val current = select("SELECT payload FROM dialog_state WHERE scope=? AND kind=? AND chat=?", scope, kind, chat) {
                AppFiles.json.decodeFromString(serializer, getString(1))
            }.singleOrNull()
            if (current != null) exec("DELETE FROM dialog_state WHERE scope=? AND kind=? AND chat=?", scope, kind, chat)
            current
        }
    }

    fun forget(chat: Long) {
        if (db == null) memory.remove(chat)
        else db.read { exec("DELETE FROM dialog_state WHERE scope=? AND kind=? AND chat=?", scope, kind, chat) }
    }
}
