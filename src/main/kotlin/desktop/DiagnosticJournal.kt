package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import com.azarin.typography.services.ModelAttempt
import com.azarin.typography.services.ModelHttpException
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

internal class DiagnosticJournal(private val file: Path, private val external: Path? = null) {
    private val entries = ArrayDeque<JournalEntry>()
    private var revision = 0L
    private var savedRevision = 0L
    private val writeLock = Any()
    private var externalTime = -1L
    private var externalEntries = emptyList<JournalEntry>()
    private var viewRevision = 0L
    private var localViewRevision = -1L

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

    fun modelAttempt(source: String, event: ModelAttempt) {
        val operation = "${event.operation} · ${event.provider.label} · запрос ${event.id} · попытка ${event.attempt}/4 · ${event.durationMs} мс"
        when {
            event.failure == null -> info(source, "$operation\nОтвет получен.")
            event.retry -> warning(source, "$operation\n${diagnosticReason(event.failure)} Будет повтор.")
            else -> error(source, "$operation\n${diagnosticReason(event.failure)}")
        }
    }

    // Callers supply fixed diagnostic messages. Do not pass client text, raw exceptions, or HTTP bodies.
    @Synchronized
    private fun add(level: JournalLevel, source: String, detail: String) {
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(JournalEntry(Instant.now().toEpochMilli(), level, source, detail))
        revision++
    }

    @Synchronized
    fun changesSince(seen: Long): Pair<Long, List<JournalEntry>>? {
        val time = external?.let { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(-1L) } ?: -1L
        if (time != externalTime) {
            externalEntries = if (time < 0) emptyList() else runCatching {
                AppFiles.json.decodeFromString<List<JournalEntry>>(Files.readString(external))
            }.getOrDefault(externalEntries)
            externalTime = time
            viewRevision++
        }
        if (revision != localViewRevision) {
            localViewRevision = revision
            viewRevision++
        }
        return if (seen == viewRevision) null else viewRevision to (entries + externalEntries).sortedBy { it.timestamp }.takeLast(LIMIT)
    }

    fun flush() = synchronized(writeLock) {
        val state = synchronized(this) { if (revision == savedRevision) null else revision to entries.toList() }
        val (snapshotRevision, snapshot) = state ?: return@synchronized
        AppFiles.write(file, AppFiles.json.encodeToString(snapshot))
        savedRevision = snapshotRevision
    }

    private companion object {
        const val LIMIT = 300
    }
}

internal class OperationMessage(message: String) : IllegalStateException(message)

internal fun diagnosticReason(error: Throwable?): String = when (error) {
    is OperationMessage -> error.message.orEmpty()
    is ModelHttpException -> when (error.status) {
        401, 403 -> "HTTP ${error.status}. Проверьте ключ и разрешение на модель."
        404 -> "HTTP 404. Проверьте адрес API и имя модели."
        429 -> "HTTP 429. Провайдер ограничил частоту запросов или исчерпан лимит."
        else -> "Сервис вернул HTTP ${error.status}."
    }
    is HttpTimeoutException, is java.net.SocketTimeoutException -> "Сервис не ответил вовремя."
    is SSLException -> "Ошибка TLS. Проверьте сертификат и адрес сервиса."
    is ConnectException -> "Соединение с сервисом не установлено."
    is UnknownHostException -> "Не найден сетевой адрес сервиса."
    is kotlinx.serialization.SerializationException -> "Ответ сервиса имеет неожиданный формат JSON."
    is java.nio.file.FileSystemException -> "Ошибка доступа к локальному файлу."
    else -> Regex("""(?:Сервис модели вернул HTTP |Сервер Telegram ответил HTTP |Telegram отклонил токен \(HTTP )([1-5]\d{2})""")
        .find(error?.message.orEmpty())?.groupValues?.get(1)?.let { "Сервис вернул HTTP $it." }
        ?: "Операция завершилась ошибкой."
}
