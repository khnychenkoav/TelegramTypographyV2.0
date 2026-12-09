package com.azarin.typography.bot

import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.Metric
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.network.fold

internal data class DueAbandonedQuote(val chat: Long, val summary: String, val amount: String?)

internal class AbandonedQuoteTracker(private val db: LocalDatabase, private val scope: String) {
    fun schedule(chat: Long, summary: String, amount: String?, dueAt: Long) {
        db.transaction {
            exec(
                "INSERT INTO abandoned_quotes(scope,chat,summary,amount,due,sent) VALUES(?,?,?,?,?,0) " +
                    "ON CONFLICT(scope,chat) DO UPDATE SET summary=excluded.summary,amount=excluded.amount,due=excluded.due,sent=0",
                scope, chat, summary.take(300), amount, dueAt
            )
        }
    }

    fun cancel(chat: Long) {
        db.transaction { exec("DELETE FROM abandoned_quotes WHERE scope=? AND chat=?", scope, chat) }
    }

    fun due(now: Long): List<DueAbandonedQuote> = db.read {
        select("SELECT chat,summary,amount FROM abandoned_quotes WHERE scope=? AND sent=0 AND due<=? ORDER BY due ASC LIMIT 20", scope, now) {
            DueAbandonedQuote(getLong(1), getString(2), getString(3))
        }
    }

    fun markSent(chat: Long) {
        db.transaction { exec("UPDATE abandoned_quotes SET sent=1 WHERE scope=? AND chat=?", scope, chat) }
    }
}

internal fun ResponseHandler.sendDueAbandonedQuotes(bot: Bot) {
    if (settings.abandonedQuoteReminderMinutes <= 0) return
    val now = System.currentTimeMillis()
    val template = settings.templates.abandonedQuote.ifBlank {
        "Здравствуйте! Остались ли вопросы по недавнему расчёту? Могу сравнить другой формат, тираж или помочь оформить заявку."
    }
    for (item in abandonedQuotes.due(now)) {
        if (support.isOpen(item.chat) || pendingOrders[item.chat] != null) {
            abandonedQuotes.cancel(item.chat)
            continue
        }
        val detail = item.amount?.let { "\n\nПоследний ориентир: $it ₽." }.orEmpty()
        val text = template + detail
        val sent = bot.sendMessage(ChatId.fromId(item.chat), text, replyMarkup = keyboardFactory.aiChat())
            .fold({ true }, { false })
        if (sent) {
            abandonedQuotes.markSent(item.chat)
            archiveMessage(item.chat, ChatAuthor.BOT, text)
        } else {
            metrics.add(Metric.DELIVERY_ERRORS)
        }
    }
}
