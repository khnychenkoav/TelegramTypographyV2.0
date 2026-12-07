package com.azarin.typography.desktop

import com.azarin.typography.bot.PanelStatusUpdate
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import kotlin.io.path.readText

internal fun localLock(path: Path): AutoCloseable? {
    Files.createDirectories(path.toAbsolutePath().parent)
    val channel = FileChannel.open(path, CREATE, WRITE)
    try {
        channel.tryLock()?.let { lock -> return AutoCloseable { try { lock.release() } finally { channel.close() } } }
    } catch (_: OverlappingFileLockException) {
        // Another runtime in this JVM already owns the same directory.
    } catch (error: Exception) {
        channel.close()
        throw error
    }
    channel.close()
    return null
}

@Serializable
internal data class WorkerPulse(
    val time: Long, val started: Long?, val username: String?, val lastUpdate: Long?,
    val lastPoll: Long?, val issue: String, val pending: Long, val users: Int, val metrics: Map<String, Long>
)

internal class LocalWorker(private val directory: Path, private val db: LocalDatabase) {
    private val pulseFile = directory.resolve("worker-status.json")

    fun status(): WorkerPulse? = runCatching { AppFiles.json.decodeFromString<WorkerPulse>(pulseFile.readText()) }
        .getOrNull()?.takeIf { System.currentTimeMillis() - it.time in 0..5_000 }

    fun request(chat: Long?, text: String) {
        val result = exchange(chat, text)
        check(result == "OK") { result }
    }

    fun changeOrderStatus(update: PanelStatusUpdate): String {
        val result = exchange(null, "order-status:" + AppFiles.json.encodeToString(update))
        check(result.startsWith("OK:")) { result }
        return result.substringAfter("OK:")
    }

    private fun exchange(chat: Long?, text: String): String {
        check(status() != null) { "Фоновый бот недоступен." }
        val created = System.currentTimeMillis()
        val id = db.transaction {
            exec("INSERT INTO worker_requests(created,chat,body) VALUES (?,?,?)", created, chat, text)
            select("SELECT last_insert_rowid()") { getLong(1) }.single()
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45)
        while (System.nanoTime() < deadline) {
            val result = db.read { select("SELECT result FROM worker_requests WHERE id=?", id) { getString(1) }.singleOrNull() }
            if (result != null && result != "BUSY") {
                db.read { exec("DELETE FROM worker_requests WHERE id=?", id) }
                return result
            }
            Thread.sleep(100)
        }
        val removed = db.read { exec("DELETE FROM worker_requests WHERE id=? AND result IS NULL", id) }
        error(if (removed == 1) "Фоновый бот не принял запрос." else "Операция ещё выполняется. Проверьте результат перед повтором.")
    }

    fun serve(files: AppFiles, bot: BotRuntime) {
        val lock = localLock(directory.resolve("worker.lock")) ?: error("Фоновый бот уже запущен.")
        lock.use {
            val cleanup = Thread {
                runCatching { bot.stop() }
                runCatching { Files.deleteIfExists(pulseFile) }
            }
            Runtime.getRuntime().addShutdownHook(cleanup)
            try {
                db.read { exec("DELETE FROM worker_requests") }
                fun reload() {
                    val settings = files.readSettings()
                    files.secretReadIssue?.let { throw OperationMessage(it) }
                    bot.start(settings, PriceCatalog.load(directory.resolve("prices.json")))
                }
                val startupIssue = java.util.concurrent.atomic.AtomicReference("")
                runCatching { reload() }.onFailure {
                    startupIssue.set(diagnosticReason(it))
                    bot.journal.warning("Фоновый бот", startupIssue.get())
                }
                fun publish() {
                    val state = WorkerPulse(System.currentTimeMillis(), bot.startedAt?.toEpochMilli(), bot.username,
                        bot.lastUpdate?.toEpochMilli(), bot.lastPollAt?.toEpochMilli(), bot.issue.ifBlank { startupIssue.get() }, bot.metrics.pending.get(),
                        bot.users.count(), Metric.entries.associate { it.name to bot.metrics[it] })
                    AppFiles.write(pulseFile, AppFiles.json.encodeToString(state))
                }
                // Bot API calls can block independently while the panel still sees a live worker.
                val heartbeat = Thread.ofVirtual().start {
                    while (!Thread.currentThread().isInterrupted) {
                        runCatching { publish() }
                        try { Thread.sleep(1000) } catch (_: InterruptedException) { return@start }
                    }
                }
                try {
                    var nextFlush = Instant.now()
                    while (!Thread.currentThread().isInterrupted) {
                        val task = db.read {
                            select("SELECT id,chat,body FROM worker_requests WHERE result IS NULL ORDER BY id LIMIT 1") {
                                val chat = getLong(2)
                                val target = chat.takeUnless { wasNull() }
                                Triple(getLong(1), target, getString(3))
                            }.singleOrNull()?.takeIf {
                                exec("UPDATE worker_requests SET result='BUSY' WHERE id=? AND result IS NULL", it.first) == 1
                            }
                        }
                        if (task != null) {
                            val (id, chat, body) = task
                            val result = runCatching {
                                if (chat != null) bot.sendPanelReply(chat, body)
                                else when (body) {
                                    "reload" -> { reload(); startupIssue.set("") }
                                    "stop" -> { bot.stop(); startupIssue.set("") }
                                    else -> when {
                                        body.startsWith("order-status:") -> {
                                            val update = AppFiles.json.decodeFromString<PanelStatusUpdate>(body.substringAfter(':'))
                                            return@runCatching "OK:" + bot.changePanelOrderStatus(update)
                                        }
                                        body.startsWith("clear-context:") -> {
                                            val target = body.substringAfter(':').toLongOrNull()?.takeIf { it > 0 }
                                                ?: throw OperationMessage("Клиент не указан.")
                                            bot.clearPanelContext(files.readSettings().token, target)
                                        }
                                        else -> throw OperationMessage("Команда фонового бота не распознана.")
                                    }
                                }
                                "OK"
                            }.getOrElse { diagnosticReason(it) }
                            db.read { exec("UPDATE worker_requests SET result=? WHERE id=?", result, id) }
                        }
                        if (Instant.now().isAfter(nextFlush)) {
                            db.read { exec("DELETE FROM worker_requests WHERE created < ?", System.currentTimeMillis() - 120_000) }
                            bot.flushData()
                            nextFlush = Instant.now().plusSeconds(10)
                        }
                        Thread.sleep(250)
                    }
                } finally {
                    heartbeat.interrupt()
                    heartbeat.join()
                }
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(cleanup) }
                try { bot.stop() } finally { Files.deleteIfExists(pulseFile) }
            }
        }
    }
}
