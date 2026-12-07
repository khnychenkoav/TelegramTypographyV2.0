package com.azarin.typography.desktop

import java.time.Instant
import java.util.UUID

internal data class AiAuditEvent(val request: String, val chat: Long, val at: Long, val stage: String, val details: String)

internal class AiAudit(private val db: LocalDatabase) {
    private var cleanupAt = 0L

    fun request(scope: String, chat: Long, kind: String, input: String): (String, String) -> Unit {
        val id = UUID.randomUUID().toString().take(12)
        val record: (String, String) -> Unit = { stage, detail ->
            runCatching { record(scope, AiAuditEvent(id, chat, Instant.now().toEpochMilli(), stage, detail.take(4050))) }
        }
        record(kind, input)
        return record
    }

    @Synchronized
    private fun record(scope: String, event: AiAuditEvent) {
        db.transaction {
            if (event.at - cleanupAt > 3_600_000) {
                exec("DELETE FROM ai_audit WHERE at<?", event.at - 30L * 24 * 3_600_000)
                cleanupAt = event.at
            }
            exec("INSERT INTO ai_audit(scope,request,chat,at,stage,details) VALUES (?,?,?,?,?,?)",
                scope, event.request, event.chat, event.at, event.stage, event.details)
        }
    }

    fun recent(scope: String, chat: Long?) = db.read {
        val query = "SELECT request,chat,at,stage,details FROM ai_audit WHERE scope=?" +
            if (chat == null) " ORDER BY id DESC LIMIT 1000" else " AND chat=? ORDER BY id DESC LIMIT 1000"
        select(query, *listOfNotNull(scope, chat).toTypedArray()) {
            AiAuditEvent(getString(1), getLong(2), getLong(3), getString(4), getString(5))
        }.groupBy(AiAuditEvent::request).values.take(180).map { it.asReversed() }
    }
}
