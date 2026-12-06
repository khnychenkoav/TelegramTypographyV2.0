package com.azarin.typography.desktop

import com.azarin.typography.services.TokenUsage
import com.azarin.typography.state.UserSession
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal enum class UsagePeriod(val label: String, val size: Int) {
    DAY("День", 24), WEEK("Неделя", 7), MONTH("Месяц", 30);
    override fun toString() = label
}

internal data class UsagePoint(val label: String, val tokens: Long, val estimated: Long, val photos: Long)
internal data class ContextUsage(val turns: Int, val chars: Int, val estimatedTokens: Long)

internal class UsageLedger(private val db: LocalDatabase) {
    fun tokens(scope: String, chat: Long, usage: TokenUsage) {
        record(scope, chat, if (usage.reported) usage.total else 0, if (usage.reported) 0 else usage.total, 0)
    }

    fun image(scope: String, chat: Long) = record(scope, chat, 0, 0, 1)

    private fun record(scope: String, chat: Long, tokens: Long, estimated: Long, photos: Int) {
        db.read {
            exec("INSERT INTO model_usage VALUES (?,?,?,?,?,?)", scope, System.currentTimeMillis(), chat.coerceAtLeast(0),
                tokens, estimated, photos)
        }
    }

    fun context(scope: String, chat: Long): ContextUsage = db.read {
        val history = select("SELECT payload FROM sessions WHERE scope=? AND chat=?", scope, chat) {
            AppFiles.json.decodeFromString<UserSession>(getString(1)).conversationHistory
        }.singleOrNull().orEmpty()
        val chars = history.sumOf { it.first.length + it.second.length }
        ContextUsage(history.size, chars, (chars.toLong() + 2) / 3)
    }

    fun series(scope: String, period: UsagePeriod, chat: Long? = null, now: Instant = Instant.now()): List<UsagePoint> {
        val local = now.atZone(ZoneId.systemDefault())
        val hourly = period == UsagePeriod.DAY
        val last = if (hourly) local.truncatedTo(ChronoUnit.HOURS) else local.toLocalDate().atStartOfDay(local.zone)
        val starts = (period.size - 1 downTo 0).map { if (hourly) last.minusHours(it.toLong()) else last.minusDays(it.toLong()) }
        val end = if (hourly) last.plusHours(1) else last.plusDays(1)
        val pattern = DateTimeFormatter.ofPattern(if (hourly) "HH:mm" else "dd.MM")
        val aggregates = Array(starts.size) { LongArray(3) }
        val bins = starts.map { it.toInstant().toEpochMilli() }
        val from = bins.first()
        val until = end.toInstant().toEpochMilli()
        db.read {
            val condition = if (chat == null) "" else " AND chat=?"
            val args = listOfNotNull(scope, from, until, chat).toTypedArray()
            select("SELECT at,tokens,estimated,photos FROM model_usage WHERE scope=? AND at>=? AND at<?$condition", *args) {
                val match = bins.binarySearch(getLong(1))
                val index = if (match >= 0) match else -match - 2
                val point = aggregates[index]
                point[0] += getLong(2)
                point[1] += getLong(3)
                point[2] += getLong(4)
            }
        }
        return starts.mapIndexed { index, at ->
            val values = aggregates[index]
            UsagePoint(pattern.format(at), values[0], values[1], values[2])
        }
    }
}
