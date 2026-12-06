package com.azarin.typography.desktop

import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

internal data class ManagerRemark(
    val created: Long, val origin: String, val detail: String,
    val client: Long?, val order: Long?, val evidence: String?
)

internal data class Clarification(val id: String, val client: Long, val order: Long?, val status: String, val source: String)

internal class CustomerRecords(private val db: LocalDatabase) {
    fun notes(chat: Long): String = db.read {
        select("SELECT detail FROM client_notes WHERE chat=?", chat) { getString(1) }.singleOrNull().orEmpty()
    }

    fun saveNotes(chat: Long, detail: String) {
        require(chat > 0 && detail.length <= 8_000) { "Заметка должна быть до 8000 символов." }
        db.read {
            if (detail.isBlank()) exec("DELETE FROM client_notes WHERE chat=?", chat)
            else exec("INSERT OR REPLACE INTO client_notes VALUES (?,?)", chat, detail.trim())
        }
    }

    fun noteSummary(chat: Long): String {
        val notes = notes(chat)
        if (notes.isBlank()) return ""
        val short = notes.lineSequence().map(String::trim).filter(String::isNotBlank)
            .take(5).joinToString("\n") { "• ${it.take(180)}" }
        val tail = if (notes.length > 900 || notes.lineSequence().count { it.isNotBlank() } > 5)
            "\nПолная заметка доступна во вкладке «Клиенты»." else ""
        return "Внутренние заметки клиента\n$short$tail"
    }

    fun remarks(scope: String, manager: Long): List<ManagerRemark> = db.read {
        select("""SELECT created,origin,detail,client,order_number,evidence FROM manager_remarks
            WHERE scope=? AND manager=? ORDER BY created DESC,id DESC""", scope, manager) {
            ManagerRemark(getLong(1), getString(2), getString(3), optionalLong(4), optionalLong(5), getString(6))
        }
    }

    fun remark(scope: String, manager: Long, client: Long?, order: Long?, detail: String,
               evidence: String? = null, event: String? = null): Boolean {
        require(detail.isNotBlank() && detail.length <= 1500) { "Введите замечание до 1500 символов." }
        val now = Instant.now().toEpochMilli()
        return db.transaction {
            if (event != null && select("""SELECT 1 FROM manager_remarks
                    WHERE scope=? AND manager=? AND client IS ? AND origin='ИИ' AND created >= ? LIMIT 1""",
                    scope, manager, client, now - 86_400_000) { getInt(1) }.isNotEmpty()) return@transaction false
            exec("""INSERT OR IGNORE INTO manager_remarks(scope,manager,client,order_number,created,origin,detail,evidence,event)
                VALUES (?,?,?,?,?,?,?,?,?)""", scope, manager, client, order, now, if (event == null) "Панель" else "ИИ",
                detail.trim(), evidence, event) == 1
        }
    }

    fun openCase(scope: String, client: Long): Clarification? = db.read {
        select("SELECT id,client,order_number,status,source FROM clarification WHERE scope=? AND client=? AND status <> 'CLOSED'",
            scope, client, row = ::case).singleOrNull()
    }

    fun getCase(scope: String, id: String): Clarification? = db.read {
        select("SELECT id,client,order_number,status,source FROM clarification WHERE scope=? AND id=?",
            scope, id, row = ::case).singleOrNull()
    }

    fun reserveCase(scope: String, chat: Long, order: Long?, source: String): Clarification = db.transaction {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        exec("INSERT OR IGNORE INTO clarification VALUES (?,?,?,?,'NEW',?,?)",
            id, scope, chat, order, Instant.now().toEpochMilli(), source.take(1600))
        select("SELECT id,client,order_number,status,source FROM clarification WHERE scope=? AND client=? AND status <> 'CLOSED'",
            scope, chat, row = ::case).single()
    }

    fun caseStatus(scope: String, id: String, expected: String, next: String): Boolean = db.read {
        exec("UPDATE clarification SET status=?,updated=? WHERE scope=? AND id=? AND status=?",
            next, Instant.now().toEpochMilli(), scope, id, expected) == 1
    }

    fun restoreCases(scope: String) {
        db.read { exec("UPDATE clarification SET status='OPEN' WHERE scope=? AND status='SENDING'", scope) }
    }

    private fun case(row: ResultSet) = with(row) { Clarification(getString(1), getLong(2), optionalLong(3), getString(4), getString(5)) }
    private fun ResultSet.optionalLong(column: Int) = getLong(column).let { if (wasNull()) null else it }
}
