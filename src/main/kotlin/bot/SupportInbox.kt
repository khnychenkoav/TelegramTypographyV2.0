package com.azarin.typography.bot

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.DialogState
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.exec
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal class SupportInbox(file: Path, private val db: LocalDatabase = LocalDatabase(file.toAbsolutePath().parent)) {
    private val scope = file.fileName.toString().removeSuffix(".json")
    private val active = DialogState(db, scope, "support-dialog", String.serializer())
    private val selected = DialogState(db, scope, "support-selection", Long.serializer())

    init {
        db.migrate(scope) {
            if (Files.isRegularFile(file)) {
                val text = Files.readString(file)
                val entries = if (text.trimStart().startsWith("[")) {
                    AppFiles.json.decodeFromString<Set<Long>>(text).associateWith { newToken() }
                } else AppFiles.json.decodeFromString<Map<Long, String>>(text)
                entries.forEach { (id, value) ->
                    exec("INSERT OR IGNORE INTO dialog_state VALUES (?, 'support-dialog', ?, ?)",
                        scope, id, AppFiles.json.encodeToString(value))
                }
            }
        }
    }

    fun isOpen(chatId: Long) = active[chatId] != null
    fun selectedBy(managerId: Long) = selected[managerId]
    fun select(managerId: Long, chatId: Long) { selected[managerId] = chatId }
    fun clearSelection(managerId: Long) { selected.forget(managerId) }
    fun token(chatId: Long): String? = active[chatId]
    fun newToken(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    fun open(chatId: Long, token: String = newToken()) {
        db.read {
            exec("INSERT OR IGNORE INTO dialog_state VALUES (?, 'support-dialog', ?, ?)",
                scope, chatId, AppFiles.json.encodeToString(token))
        }
    }

    fun close(chatId: Long, expected: String? = null): Boolean = db.transaction {
        val removed = if (expected == null) {
            exec("DELETE FROM dialog_state WHERE scope=? AND kind='support-dialog' AND chat=?", scope, chatId)
        } else {
            exec("DELETE FROM dialog_state WHERE scope=? AND kind='support-dialog' AND chat=? AND payload=?",
                scope, chatId, AppFiles.json.encodeToString(expected))
        }
        if (removed > 0) exec("DELETE FROM dialog_state WHERE scope=? AND kind='support-selection' AND payload=?", scope, chatId.toString())
        removed > 0
    }
}
