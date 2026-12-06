package org.example.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.net.ConnectException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.net.ssl.SSLException

object BuildInfo {
    val version: String = java.util.Properties().let { properties ->
        BuildInfo::class.java.getResourceAsStream("/build-info.properties")?.use { properties.load(it) }
        properties.getProperty("version", "локальная сборка")
    }
}

@Serializable
internal enum class JournalLevel(val label: String) {
    INFO("Событие"), WARNING("Предупреждение"), ERROR("Ошибка")
}

@Serializable
internal data class JournalEntry(val timestamp: Long, val level: JournalLevel, val source: String, val detail: String)

internal class DiagnosticJournal(private val file: Path) {
    private val entries = ArrayDeque<JournalEntry>()
    private var revision = 0L
    private var savedRevision = 0L
    private val writeLock = Any()

    init {
        if (Files.isRegularFile(file)) runCatching {
            entries.addAll(AppFiles.json.decodeFromString<List<JournalEntry>>(Files.readString(file)).takeLast(LIMIT))
        }.onFailure {
            warning("Панель", "Не удалось открыть сохранённый журнал.")
        }
    }

    fun info(source: String, detail: String) = add(JournalLevel.INFO, source, detail)
    fun warning(source: String, detail: String) = add(JournalLevel.WARNING, source, detail)
    fun error(source: String, detail: String) = add(JournalLevel.ERROR, source, detail)

    // Callers supply fixed diagnostic messages. Do not pass client text, raw exceptions, or HTTP bodies.
    @Synchronized
    private fun add(level: JournalLevel, source: String, detail: String) {
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(JournalEntry(Instant.now().toEpochMilli(), level, source, detail))
        revision++
    }

    @Synchronized
    fun changesSince(seen: Long): Pair<Long, List<JournalEntry>>? =
        if (seen == revision) null else revision to entries.toList()

    fun flush() = synchronized(writeLock) {
        val (snapshotRevision, snapshot) = changesSince(savedRevision) ?: return@synchronized
        AppFiles.write(file, AppFiles.json.encodeToString(snapshot))
        savedRevision = snapshotRevision
    }

    private companion object {
        const val LIMIT = 300
    }
}

internal fun diagnosticReason(error: Throwable?): String = when (error) {
    is HttpTimeoutException, is java.net.SocketTimeoutException -> "Сервис не ответил вовремя."
    is SSLException -> "Ошибка TLS. Проверьте сертификат и адрес сервиса."
    is ConnectException -> "Соединение с сервисом не установлено."
    is UnknownHostException -> "Не найден сетевой адрес сервиса."
    is java.nio.file.FileSystemException -> "Ошибка доступа к локальному файлу."
    else -> Regex("""(?:Сервис модели вернул HTTP |Сервер Telegram ответил HTTP |Telegram отклонил токен \(HTTP )([1-5]\d{2})""")
        .find(error?.message.orEmpty())?.groupValues?.get(1)?.let { "Сервис вернул HTTP $it." }
        ?: "Операция завершилась ошибкой."
}
