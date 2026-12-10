package com.azarin.typography.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

internal class LocalDatabase(directory: Path) : AutoCloseable {
    private val path = directory.toAbsolutePath().normalize().resolve("typography.sqlite3")

    private val connection = DriverManager.getConnection("jdbc:sqlite:" + path.also { Files.createDirectories(it.parent) })

    init {
        read {
            exec("PRAGMA busy_timeout=5000")
            exec("PRAGMA journal_mode=WAL")
            exec("PRAGMA synchronous=FULL")
            exec("CREATE TABLE IF NOT EXISTS migrations (name TEXT PRIMARY KEY)")
            exec("""CREATE TABLE IF NOT EXISTS consent_receipts (
                scope TEXT NOT NULL, telegram_user INTEGER NOT NULL, fingerprint TEXT NOT NULL,
                version TEXT NOT NULL, accepted_at TEXT NOT NULL, consent_text TEXT NOT NULL, policy_url TEXT NOT NULL,
                PRIMARY KEY(scope,telegram_user,fingerprint))""")
            exec("""CREATE TABLE IF NOT EXISTS consent_configuration (
                scope TEXT PRIMARY KEY, version TEXT NOT NULL, policy_url TEXT NOT NULL,
                consent_text TEXT NOT NULL, consent_url TEXT, generation TEXT NOT NULL)""")
            exec("""CREATE TABLE IF NOT EXISTS consent_withdrawals (
                id INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, telegram_user INTEGER NOT NULL,
                generation TEXT NOT NULL, withdrawn_at TEXT NOT NULL)""")
            exec("CREATE INDEX IF NOT EXISTS consent_withdrawals_user ON consent_withdrawals(scope,telegram_user,id DESC)")
            exec("CREATE INDEX IF NOT EXISTS consent_receipts_recent ON consent_receipts(scope,accepted_at DESC)")
            exec("""CREATE TABLE IF NOT EXISTS orders (
                scope TEXT, number INTEGER, client INTEGER, status TEXT, actual INTEGER, updated INTEGER, payload TEXT,
                submission TEXT, dialog TEXT,
                PRIMARY KEY(scope, number))""")
            exec("CREATE INDEX IF NOT EXISTS orders_client ON orders(scope, client, updated DESC)")
            exec("CREATE UNIQUE INDEX IF NOT EXISTS orders_submission ON orders(scope, client, submission)")
            exec("CREATE INDEX IF NOT EXISTS orders_dialog ON orders(scope, client, dialog, number DESC)")
            exec("CREATE INDEX IF NOT EXISTS orders_panel ON orders(scope, actual, updated DESC)")
            exec("CREATE TABLE IF NOT EXISTS managers (scope TEXT, id INTEGER, payload TEXT, PRIMARY KEY(scope,id))")
            exec("CREATE TABLE IF NOT EXISTS archive_revision (id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL)")
            exec("INSERT OR IGNORE INTO archive_revision VALUES (1,0)")
            exec("CREATE TABLE IF NOT EXISTS profiles (chat INTEGER PRIMARY KEY, updated INTEGER NOT NULL DEFAULT 0, payload TEXT)")
            exec("CREATE INDEX IF NOT EXISTS profiles_recent ON profiles(updated DESC)")
            exec("""CREATE TRIGGER IF NOT EXISTS archive_profile_insert AFTER INSERT ON profiles BEGIN
                UPDATE archive_revision SET revision=revision+1 WHERE id=1; END""")
            exec("""CREATE TRIGGER IF NOT EXISTS archive_profile_update AFTER UPDATE ON profiles BEGIN
                UPDATE archive_revision SET revision=revision+1 WHERE id=1; END""")
            exec("""CREATE TABLE IF NOT EXISTS history (
                id INTEGER PRIMARY KEY, chat INTEGER, manager INTEGER, order_number INTEGER, order_scope TEXT, payload TEXT)""")
            exec("CREATE INDEX IF NOT EXISTS history_chat ON history(chat,id DESC)")
            exec("CREATE INDEX IF NOT EXISTS history_manager ON history(manager,order_scope,order_number,id DESC)")
            exec("CREATE TABLE IF NOT EXISTS sessions (scope TEXT, chat INTEGER, payload TEXT, PRIMARY KEY(scope,chat))")
            exec("""CREATE TABLE IF NOT EXISTS limits (
                scope TEXT, chat INTEGER, category TEXT, day TEXT, count INTEGER, PRIMARY KEY(scope,chat,category,day))""")
            exec("CREATE INDEX IF NOT EXISTS limits_day ON limits(day)")
            exec("CREATE TABLE IF NOT EXISTS dialog_state (scope TEXT, kind TEXT, chat INTEGER, payload TEXT, PRIMARY KEY(scope,kind,chat))")
            exec("""CREATE TABLE IF NOT EXISTS telegram_files (
                scope TEXT, chat INTEGER, message INTEGER, at INTEGER, payload TEXT, PRIMARY KEY(scope,chat,message)
            )""")
            exec("CREATE TABLE IF NOT EXISTS client_notes (chat INTEGER PRIMARY KEY, detail TEXT NOT NULL)")
            exec("""CREATE TABLE IF NOT EXISTS manager_remarks (
                id INTEGER PRIMARY KEY, scope TEXT NOT NULL, manager INTEGER NOT NULL, client INTEGER, order_number INTEGER,
                created INTEGER NOT NULL, origin TEXT NOT NULL, detail TEXT NOT NULL, evidence TEXT, event TEXT,
                UNIQUE(scope,event))""")
            exec("CREATE INDEX IF NOT EXISTS manager_remarks_staff ON manager_remarks(scope,manager,created DESC)")
            exec("""CREATE TABLE IF NOT EXISTS clarification (
                id TEXT PRIMARY KEY, scope TEXT NOT NULL, client INTEGER NOT NULL, order_number INTEGER,
                status TEXT NOT NULL, updated INTEGER NOT NULL, source TEXT NOT NULL)""")
            exec("CREATE UNIQUE INDEX IF NOT EXISTS clarification_open ON clarification(scope,client) WHERE status <> 'CLOSED'")
            exec("""CREATE TABLE IF NOT EXISTS worker_requests (
                id INTEGER PRIMARY KEY AUTOINCREMENT, created INTEGER, chat INTEGER, body TEXT, result TEXT)""")
            exec("CREATE INDEX IF NOT EXISTS worker_requests_pending ON worker_requests(id) WHERE result IS NULL")
            exec("""CREATE TABLE IF NOT EXISTS inbox_topics (
                scope TEXT, group_id INTEGER, client INTEGER, thread INTEGER,
                PRIMARY KEY(scope,group_id,client), UNIQUE(scope,group_id,thread))""")
            exec("""CREATE TABLE IF NOT EXISTS inbox_wait (
                scope TEXT, group_id INTEGER, client INTEGER, since INTEGER, alerted INTEGER DEFAULT 0,
                PRIMARY KEY(scope,group_id,client))""")
            exec("CREATE INDEX IF NOT EXISTS inbox_due ON inbox_wait(scope,group_id,since) WHERE alerted=0")
            exec("""CREATE TABLE IF NOT EXISTS model_usage (
                scope TEXT, at INTEGER, chat INTEGER, tokens INTEGER DEFAULT 0, estimated INTEGER DEFAULT 0, photos INTEGER DEFAULT 0)""")
            exec("CREATE INDEX IF NOT EXISTS model_usage_period ON model_usage(scope,at)")
            exec("""CREATE TABLE IF NOT EXISTS order_reviews (
                scope TEXT NOT NULL, number INTEGER NOT NULL, client INTEGER NOT NULL,
                due INTEGER NOT NULL, sent INTEGER NOT NULL DEFAULT 0, sent_at INTEGER,
                rating INTEGER, rated_at INTEGER,
                PRIMARY KEY(scope, number))""")
            exec("CREATE INDEX IF NOT EXISTS order_reviews_due ON order_reviews(scope,sent,due)")
            exec("""CREATE TABLE IF NOT EXISTS ai_audit (
                id INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, request TEXT NOT NULL, chat INTEGER NOT NULL,
                at INTEGER NOT NULL, stage TEXT NOT NULL, details TEXT NOT NULL
            )""")
            exec("CREATE INDEX IF NOT EXISTS ai_audit_scope ON ai_audit(scope,id)")
            exec("CREATE INDEX IF NOT EXISTS ai_audit_client ON ai_audit(scope,chat,id)")
            exec("CREATE INDEX IF NOT EXISTS ai_audit_date ON ai_audit(at)")
            exec("""CREATE TABLE IF NOT EXISTS abandoned_quotes (
                scope TEXT NOT NULL, chat INTEGER NOT NULL, summary TEXT NOT NULL, amount TEXT,
                due INTEGER NOT NULL, sent INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(scope, chat))""")
            exec("CREATE INDEX IF NOT EXISTS abandoned_quotes_due ON abandoned_quotes(scope,sent,due)")
            exec("""CREATE TABLE IF NOT EXISTS order_payments (
                id INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, order_number INTEGER NOT NULL,
                order_code TEXT NOT NULL, client_id INTEGER NOT NULL, provider TEXT NOT NULL,
                external_id TEXT NOT NULL, amount_kopecks INTEGER NOT NULL, pay_url TEXT NOT NULL,
                status TEXT NOT NULL, created_at INTEGER NOT NULL, paid_at INTEGER NOT NULL DEFAULT 0)""")
            exec("CREATE INDEX IF NOT EXISTS order_payments_pending ON order_payments(scope,status,id)")
        }
        migrate("consent-document-url") {
            exec("ALTER TABLE consent_receipts ADD COLUMN consent_url TEXT")
        }
        migrate("consent-prompt-text") {
            exec("ALTER TABLE consent_receipts ADD COLUMN prompt_text TEXT")
        }
    }

    @Synchronized
    fun <T> read(action: Connection.() -> T): T = connection.action()

    @Synchronized
    override fun close() = connection.close()

    fun <T> snapshot(action: Connection.() -> T): T = inTransaction("BEGIN", action)

    fun <T> transaction(action: Connection.() -> T): T = inTransaction("BEGIN IMMEDIATE", action)

    private fun <T> inTransaction(begin: String, action: Connection.() -> T): T = read {
        exec(begin)
        try {
            val result = action()
            exec("COMMIT")
            result
        } catch (error: Throwable) {
            runCatching { exec("ROLLBACK") }
            throw error
        }
    }

    fun migrate(name: String, action: Connection.() -> Unit) = transaction {
        if (select("SELECT 1 FROM migrations WHERE name=?", name) { getInt(1) }.isEmpty()) {
            action()
            exec("INSERT INTO migrations(name) VALUES (?)", name)
        }
    }
}

internal fun Connection.exec(sql: String, vararg args: Any?): Int = prepareStatement(sql).use { stmt ->
    args.forEachIndexed { index, value -> stmt.setObject(index + 1, value) }
    if (stmt.execute()) 0 else stmt.updateCount
}

internal fun <T> Connection.select(sql: String, vararg args: Any?, row: ResultSet.() -> T): List<T> =
    prepareStatement(sql).use { stmt ->
        args.forEachIndexed { index, value -> stmt.setObject(index + 1, value) }
        stmt.executeQuery().use { result -> buildList { while (result.next()) add(result.row()) } }
    }
