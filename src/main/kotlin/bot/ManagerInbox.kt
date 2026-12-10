package com.azarin.typography.bot

import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.TelegramFile
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.network.fold
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal class ManagerInbox(
    private val group: Long,
    private val scope: String,
    token: String,
    private val apiAddress: String,
    private val db: LocalDatabase,
    private val name: (Long) -> String,
    private val onIssue: (String) -> Unit
) {
    private val api = "${apiAddress.trimEnd('/')}/bot$token"
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build()
    private var forum: Boolean? = null
    private var checkedAt = 0L
    private var topicWarning = 0L

    private data class Result(val body: JsonElement?, val topicInvalid: Boolean = false)

    private fun call(method: String, data: JsonObject): Result = runCatching {
        val request = HttpRequest.newBuilder(URI.create("$api/$method")).timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(data.toString())).build()
        val envelope = Json.parseToJsonElement(http.send(request, HttpResponse.BodyHandlers.ofString()).body()).jsonObject
        if (envelope["ok"]?.jsonPrimitive?.booleanOrNull == true) Result(envelope["result"])
        else Result(null, envelope["description"]?.jsonPrimitive?.contentOrNull?.let {
            it.contains("thread not found", true) || it.contains("topic closed", true) || it.contains("topic_deleted", true)
        } == true)
    }.getOrDefault(Result(null))

    @Synchronized
    private fun isForum(): Boolean {
        if (group >= 0) return false
        val now = System.currentTimeMillis()
        if (now - checkedAt < 60_000) return forum == true
        checkedAt = now
        val result = call("getChat", buildJsonObject { put("chat_id", group) })
        if (result.body is JsonObject) forum = result.body["is_forum"]?.jsonPrimitive?.booleanOrNull == true
        return forum == true
    }

    private fun existing(client: Long) = db.read {
        select("SELECT thread FROM inbox_topics WHERE scope=? AND group_id=? AND client=?", scope, group, client) {
            getLong(1)
        }.singleOrNull()
    }

    @Synchronized
    private fun topic(client: Long): Long? {
        if (!isForum()) return null
        existing(client)?.let { return it }
        if (System.currentTimeMillis() - topicWarning < 30_000) return null
        val title = if (client == 0L) "Важное" else "${name(client).replace(Regex("[\\r\\n]+"), " ").take(75)} · $client"
        val result = call("createForumTopic", buildJsonObject {
            put("chat_id", group)
            put("name", title)
        }).body as? JsonObject
        val thread = result?.get("message_thread_id")?.jsonPrimitive?.longOrNull
        if (thread == null || thread <= 0) {
            topicWarning = System.currentTimeMillis()
            onIssue("Не удалось создать тему. Проверьте право «Управление темами» у бота. Сообщения идут в общий чат.")
            return null
        }
        db.read { exec("INSERT OR REPLACE INTO inbox_topics VALUES (?,?,?,?)", scope, group, client, thread) }
        return thread
    }

    fun clientInThread(thread: Long?): Long? = thread?.let {
        db.read {
            select("SELECT client FROM inbox_topics WHERE scope=? AND group_id=? AND thread=? AND client>0", scope, group, it) {
                getLong(1)
            }.singleOrNull()
        }
    }

    fun useImportantTopic(thread: Long): Boolean {
        if (thread <= 0 || !isForum() || clientInThread(thread) != null) return false
        db.read { exec("INSERT OR REPLACE INTO inbox_topics VALUES (?,?,0,?)", scope, group, thread) }
        return true
    }

    fun ensureHelpTopic(bot: Bot) {
        if (group >= 0 || !isForum()) return
        if (existing(HELP_TOPIC_KEY) != null) return
        val result = call("createForumTopic", buildJsonObject {
            put("chat_id", group)
            put("name", "📖 Помощь")
        }).body as? JsonObject
        val thread = result?.get("message_thread_id")?.jsonPrimitive?.longOrNull ?: return
        if (thread <= 0) return
        db.read { exec("INSERT OR REPLACE INTO inbox_topics VALUES (?,?,?,?)", scope, group, HELP_TOPIC_KEY, thread) }
        val guide = """
            📖 Памятка для менеджеров

            1. Работа с заявками в 1 клик:
            • В карточке заказа сразу доступны кнопки смены статуса (▶️ В работу, ✅ Согласован, 🏭 В печать, 📦 Готов, 🏁 Выдан, ❌ Отменить).
            • Карточка обновляется на месте — чат не засоряется дублями. При первом клике заказ автоматически закрепляется за вами.

            2. Как указать цену / оценку:
            • Нажмите «💰 Цена» и ответьте (Reply) на сообщение бота — можно просто числом (40000), диапазоном (15000–50000) или строкой «Цена: 40000».

            3. Как писать клиенту:
            • В теме клиента просто пишите сообщение — оно уйдёт клиенту (если диалог открыт).
            • Чтобы открыть/закрыть диалог с клиентом, нажмите кнопку в карточке заказа.

            4. Полезные команды в чате менеджеров:
            • /orders — очередь заявок с фильтрами (Все · Свободные · Мои · В работе).
            • /ask <вопрос> или ? <вопрос> — спросить ИИ-помощника (расчёт по прайсу, подсказка по ответу клиенту). Ответ виден только менеджерам!
            • В карточке заказа: «📎 Все файлы» — перешлёт в тему все файлы клиента и сгенерированные прототипы; «📑 Диалог в PDF» — пришлёт всю переписку с клиентом в виде PDF.
            • /important — назначить текущую тему для напоминаний о ждущих клиентах.
        """.trimIndent()
        routed(HELP_TOPIC_KEY, thread, "sendMessage") { put("text", guide) }
    }

    fun hasClientTopic(client: Long) = isForum() && existing(client) != null

    fun seedUnprocessed(orders: List<WorkOrder>) {
        if (group == 0L) return
        db.transaction {
            orders.filter { it.status == OrderStatus.NEW && it.owner == null }.sortedBy(WorkOrder::updatedAt).forEach {
                exec("INSERT OR IGNORE INTO inbox_wait(scope,group_id,client,since) VALUES (?,?,?,?)", scope, group, it.client, it.updatedAt)
            }
        }
    }

    fun post(bot: Bot, client: Long?, text: String, markup: InlineKeyboardMarkup? = null, replyTo: Long? = null): Boolean {
        if (group == 0L) return false
        val thread = client?.let(::topic)
        if (thread == null) return bot.sendMessage(ChatId.fromId(group), text, replyMarkup = markup, replyToMessageId = replyTo)
            .fold({ true }, { false })
        return routed(requireNotNull(client), thread, "sendMessage") {
            put("text", text)
            markup?.let {
                putJsonObject("reply_markup") {
                    putJsonArray("inline_keyboard") {
                        it.inlineKeyboard.forEach { row ->
                            add(buildJsonArray { row.forEach { button ->
                                val action = button as? InlineKeyboardButton.CallbackData ?: return@forEach
                                add(buildJsonObject { put("text", action.text); put("callback_data", action.callbackData) })
                            } })
                        }
                    }
                }
            }
            replyTo?.let {
                putJsonObject("reply_parameters") { put("message_id", it); put("allow_sending_without_reply", true) }
            }
        }.body != null
    }

    fun mirrorPanelReply(bot: Bot, client: Long, text: String) {
        if (isForum()) post(bot, client, "Ответ из панели:\n\n${text.take(3900)}")
    }

    fun copy(bot: Bot, client: Long, message: Long): Long? {
        if (group == 0L) return null
        val thread = topic(client)
        if (thread == null) return bot.copyMessage(ChatId.fromId(group), ChatId.fromId(client), message).first?.body()?.result?.messageId
        return (routed(client, thread, "copyMessage") {
            put("from_chat_id", client)
            put("message_id", message)
        }.body as? JsonObject)?.get("message_id")?.jsonPrimitive?.longOrNull
    }

    fun photo(bot: Bot, client: Long, image: String): Boolean {
        if (group == 0L) return false
        val thread = topic(client)
        if (thread == null) return bot.sendPhoto(ChatId.fromId(group), TelegramFile.ByFileId(image)).first?.body()?.result != null
        return routed(client, thread, "sendPhoto") { put("photo", image) }.body != null
    }

    fun file(bot: Bot, client: Long, file: TelegramAttachment): Boolean =
        if (file.message > 0) copy(bot, client, file.message) != null
        else photo(bot, client, file.fileId)

    fun document(bot: Bot, client: Long, fileName: String, bytes: ByteArray, caption: String = ""): Boolean {
        if (group == 0L) return false
        val thread = topic(client)
        if (thread == null) {
            return bot.sendDocument(
                ChatId.fromId(group),
                TelegramFile.ByByteArray(bytes, fileName),
                caption = caption.takeIf { it.isNotBlank() }
            ).first?.body()?.result != null
        }
        return runCatching {
            val boundary = "----TypographyBot${System.nanoTime()}"
            val body = java.io.ByteArrayOutputStream()
            fun field(name: String, value: String) {
                body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray(Charsets.UTF_8))
            }
            field("chat_id", group.toString())
            field("message_thread_id", thread.toString())
            if (caption.isNotBlank()) field("caption", caption.take(1000))
            body.write("--$boundary\r\nContent-Disposition: form-data; name=\"document\"; filename=\"$fileName\"\r\nContent-Type: application/pdf\r\n\r\n".toByteArray(Charsets.UTF_8))
            body.write(bytes)
            body.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            val req = HttpRequest.newBuilder(URI.create("$api/sendDocument"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build()
            val env = Json.parseToJsonElement(http.send(req, HttpResponse.BodyHandlers.ofString()).body()).jsonObject
            env["ok"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
    }

    private fun routed(client: Long, thread: Long, method: String, content: JsonObjectBuilder.() -> Unit): Result {
        fun send(target: Long?) = call(method, buildJsonObject {
            put("chat_id", group)
            if (target != null) put("message_thread_id", target)
            content()
        })
        val result = send(thread)
        if (!result.topicInvalid) return result
        db.read { exec("DELETE FROM inbox_topics WHERE scope=? AND group_id=? AND client=? AND thread=?", scope, group, client, thread) }
        return send(topic(client))
    }

    fun received(client: Long, at: Long = System.currentTimeMillis()) {
        db.read {
            exec("""INSERT INTO inbox_wait(scope,group_id,client,since) VALUES (?,?,?,?)
                ON CONFLICT(scope,group_id,client) DO UPDATE SET since=excluded.since,alerted=0 WHERE inbox_wait.since=0""",
                scope, group, client, at)
        }
    }

    fun handled(client: Long) {
        db.read { exec("UPDATE inbox_wait SET since=0,alerted=0 WHERE scope=? AND group_id=? AND client=?", scope, group, client) }
    }

    fun remind(bot: Bot, now: Long = System.currentTimeMillis(), slaMinutes: Int = 30) {
        if (group == 0L || slaMinutes <= 0) return
        val thresholdMs = slaMinutes.toLong() * 60_000L
        val due = db.read {
            select("""SELECT client,since FROM inbox_wait WHERE scope=? AND group_id=? AND alerted=0 AND since>0 AND since<=?
                ORDER BY since LIMIT 30""", scope, group, now - thresholdMs) { getLong(1) to getLong(2) }
        }
        if (due.isEmpty()) return
        val lines = due.map { (client, since) ->
            val minutes = (now - since) / 60_000
            val thread = existing(client)
            val link = thread?.takeIf { group.toString().startsWith("-100") }?.let {
                " · https://t.me/c/${group.toString().removePrefix("-100")}/$it"
            }.orEmpty()
            "• ${name(client).take(65)} · $client · ждёт $minutes мин$link"
        }
        if (post(bot, 0, "⏰ SLA-алерт: ждут ответа > $slaMinutes мин (${due.size})\n\n${lines.joinToString("\n")}")) {
            db.transaction {
                due.forEach { (client, since) ->
                    exec("UPDATE inbox_wait SET alerted=1 WHERE scope=? AND group_id=? AND client=? AND since=?",
                        scope, group, client, since)
                }
            }
        }
    }

    private companion object {
        const val HELP_TOPIC_KEY = -1L
    }
}
