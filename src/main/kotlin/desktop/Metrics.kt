package com.azarin.typography.desktop

import kotlinx.serialization.encodeToString
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.exists
import kotlin.io.path.readText

enum class Metric(val label: String) {
    MESSAGES("Сообщения"), CLICKS("Нажатия кнопок"), QUOTES("Готовые расчёты"),
    ORDERS("Отправленные заявки"), OPERATOR("Вопросы менеджеру"), FAQ("Автоответы"),
    FAST("Ответы быстрой модели"), SMART("Ответы экспертной модели"), AI_ERRORS("Ошибки ИИ"),
    DELIVERY_ERRORS("Ошибки доставки"), AI_TOTAL_MS("Время ответов ИИ"),
    TOOL_CALLS("Вызовы инструментов ИИ"), TOOL_ERRORS("Ошибки инструментов ИИ")
}

class Metrics(private val file: Path, private val onIncrement: (Metric) -> Unit = {}) {
    private val counters = ConcurrentHashMap<Metric, AtomicLong>()
    val pending = AtomicLong()
    private var saved = emptyMap<String, Long>()
    var lastIssue: String = ""
        private set

    init { reload() }

    @Synchronized
    internal fun reload() {
        if (file.exists()) {
            try {
                saved = AppFiles.json.decodeFromString<Map<String, Long>>(file.readText())
                Metric.entries.forEach { counters[it] = AtomicLong(saved[it.name] ?: 0) }
            } catch (_: Exception) {
                lastIssue = "Не удалось прочитать сохранённые метрики."
            }
        }
    }

    fun add(metric: Metric, count: Long = 1) {
        counters.computeIfAbsent(metric) { AtomicLong() }.addAndGet(count)
        onIncrement(metric)
    }

    operator fun get(metric: Metric) = counters[metric]?.get() ?: 0L

    @Synchronized
    fun flush() {
        val snapshot = Metric.entries.associate { it.name to get(it) }
        if (snapshot != saved) {
            AppFiles.write(file, AppFiles.json.encodeToString(snapshot))
            saved = snapshot
        }
    }
}
