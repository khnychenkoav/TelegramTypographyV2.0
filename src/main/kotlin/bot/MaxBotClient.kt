package com.azarin.typography.bot

import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

internal const val MAX_CHAT_BASE = 8_000_000_000_000L

internal fun isMaxChat(chatId: Long): Boolean = chatId >= MAX_CHAT_BASE
internal fun maxUserIdFromChat(chatId: Long): Long = chatId - MAX_CHAT_BASE
internal fun chatIdFromMaxUser(userId: Long): Long = MAX_CHAT_BASE + userId

internal data class MaxButton(val text: String, val payload: String? = null, val url: String? = null)

internal data class MaxAttachment(val type: String, val url: String?, val fileName: String?)

internal sealed class MaxUpdate {
    data class BotStarted(val userId: Long, val chatId: Long, val userName: String) : MaxUpdate()
    data class MessageCreated(
        val userId: Long,
        val chatId: Long,
        val userName: String,
        val text: String,
        val attachments: List<MaxAttachment>
    ) : MaxUpdate()
    data class MessageCallback(
        val callbackId: String,
        val userId: Long,
        val chatId: Long,
        val userName: String,
        val payload: String
    ) : MaxUpdate()
}

internal data class MaxUpdatesBatch(val marker: Long?, val updates: List<MaxUpdate>)

internal data class MaxBotProfile(val userId: Long, val name: String, val username: String?)

/**
 * Pure HTTP client for MAX Messenger Bot API (https://platform-api2.max.ru).
 * Uses `Authorization: <token>` header per current MAX API specification.
 */
internal class MaxBotClient(
    private val token: String,
    baseUrl: String = "https://platform-api2.max.ru",
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
) {
    private val api = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    fun getMe(): MaxBotProfile {
        val req = request("$api/me").timeout(Duration.ofSeconds(12)).GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) error("MAX API /me вернул HTTP ${resp.statusCode()}.")
        val obj = json.parseToJsonElement(resp.body()).jsonObject
        return MaxBotProfile(
            userId = obj["user_id"]?.jsonPrimitive?.longOrNull ?: 0L,
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "MAX Bot",
            username = obj["username"]?.jsonPrimitive?.contentOrNull
        )
    }

    fun getUpdates(marker: Long?, timeoutSeconds: Int = 30): MaxUpdatesBatch {
        val params = buildList {
            add("timeout=${timeoutSeconds.coerceIn(0, 90)}")
            add("limit=100")
            add("types=message_created,message_callback,bot_started")
            if (marker != null) add("marker=$marker")
        }.joinToString("&")
        val req = request("$api/updates?$params").timeout(Duration.ofSeconds((timeoutSeconds + 15).toLong())).GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) error("MAX API /updates вернул HTTP ${resp.statusCode()}.")
        return parseUpdatesBatch(resp.body())
    }

    internal fun parseUpdatesBatch(rawJson: String): MaxUpdatesBatch {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val nextMarker = root["marker"]?.jsonPrimitive?.longOrNull
        val items = root["updates"]?.jsonArray.orEmpty().mapNotNull { el ->
            val obj = el.jsonObject
            when (obj["update_type"]?.jsonPrimitive?.contentOrNull) {
                "bot_started" -> {
                    val user = obj["user"]?.jsonObject
                    val uid = user?.get("user_id")?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    val cid = obj["chat_id"]?.jsonPrimitive?.longOrNull ?: uid
                    val name = user["name"]?.jsonPrimitive?.contentOrNull ?: "Клиент MAX"
                    MaxUpdate.BotStarted(uid, cid, name)
                }
                "message_created" -> {
                    val msg = obj["message"]?.jsonObject ?: return@mapNotNull null
                    val sender = msg["sender"]?.jsonObject
                    val uid = sender?.get("user_id")?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    if (sender["is_bot"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
                    val cid = msg["recipient"]?.jsonObject?.get("chat_id")?.jsonPrimitive?.longOrNull ?: uid
                    val name = sender["name"]?.jsonPrimitive?.contentOrNull ?: "Клиент MAX"
                    val body = msg["body"]?.jsonObject
                    val text = body?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val atts = body?.get("attachments")?.jsonArray.orEmpty().mapNotNull { aEl ->
                        val a = aEl.jsonObject
                        val type = a["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val payload = a["payload"]?.jsonObject
                        val url = payload?.get("url")?.jsonPrimitive?.contentOrNull
                        val fname = a["filename"]?.jsonPrimitive?.contentOrNull ?: payload?.get("filename")?.jsonPrimitive?.contentOrNull
                        MaxAttachment(type, url, fname)
                    }
                    MaxUpdate.MessageCreated(uid, cid, name, text, atts)
                }
                "message_callback" -> {
                    val cb = obj["callback"]?.jsonObject ?: return@mapNotNull null
                    val cbId = cb["callback_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val user = cb["user"]?.jsonObject
                    val uid = user?.get("user_id")?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    val name = user["name"]?.jsonPrimitive?.contentOrNull ?: "Клиент MAX"
                    val payload = cb["payload"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val cid = cb["message"]?.jsonObject?.get("recipient")?.jsonObject?.get("chat_id")?.jsonPrimitive?.longOrNull ?: uid
                    MaxUpdate.MessageCallback(cbId, uid, cid, name, payload)
                }
                else -> null
            }
        }
        return MaxUpdatesBatch(nextMarker, items)
    }

    fun sendMessage(userId: Long, text: String, buttons: List<List<MaxButton>> = emptyList()): Boolean {
        val chunks = text.chunked(3900).ifEmpty { listOf("") }
        var ok = true
        chunks.forEachIndexed { idx, chunk ->
            val attachButtons = if (idx == chunks.lastIndex) buttons else emptyList()
            val body = buildMessageJson(chunk, attachButtons)
            val req = request("$api/messages?user_id=$userId")
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            val resp = runCatching { http.send(req, HttpResponse.BodyHandlers.ofString()) }.getOrNull()
            if (resp == null || resp.statusCode() !in 200..299) ok = false
        }
        return ok
    }

    fun sendPhoto(userId: Long, imageBytes: ByteArray, fileName: String, caption: String = "", buttons: List<List<MaxButton>> = emptyList()): Boolean =
        sendUploadedMedia(userId, "image", imageBytes, fileName, "image/png", caption, buttons)

    fun sendDocument(userId: Long, fileBytes: ByteArray, fileName: String, caption: String = "", buttons: List<List<MaxButton>> = emptyList()): Boolean =
        sendUploadedMedia(userId, "file", fileBytes, fileName, "application/octet-stream", caption, buttons)

    private fun sendUploadedMedia(
        userId: Long,
        type: String,
        bytes: ByteArray,
        fileName: String,
        contentType: String,
        caption: String,
        buttons: List<List<MaxButton>>
    ): Boolean {
        val uploadedToken = uploadBinary(type, bytes, fileName, contentType) ?: return false
        val body = buildJsonObject {
            if (caption.isNotBlank()) put("text", caption.take(3900))
            putJsonArray("attachments") {
                addJsonObject {
                    put("type", type)
                    putJsonObject("payload") { put("token", uploadedToken) }
                }
                if (buttons.isNotEmpty()) add(buildKeyboardAttachment(buttons))
            }
        }.toString()
        val req = request("$api/messages?user_id=$userId")
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val resp = runCatching { http.send(req, HttpResponse.BodyHandlers.ofString()) }.getOrNull()
        return resp != null && resp.statusCode() in 200..299
    }

    fun answerCallback(callbackId: String, notification: String? = null): Boolean {
        val body = buildJsonObject {
            if (!notification.isNullOrBlank()) put("notification", notification.take(200))
        }.toString()
        val req = request("$api/answers?callback_id=${URLEncoder.encode(callbackId, Charsets.UTF_8)}")
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val resp = runCatching { http.send(req, HttpResponse.BodyHandlers.ofString()) }.getOrNull()
        return resp != null && resp.statusCode() in 200..299
    }

    fun downloadUrl(url: String): ByteArray? = runCatching {
        val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() in 200..299) resp.body() else null
    }.getOrNull()

    private fun uploadBinary(type: String, bytes: ByteArray, fileName: String, contentType: String): String? = runCatching {
        val initReq = request("$api/uploads?type=$type").timeout(Duration.ofSeconds(15)).POST(HttpRequest.BodyPublishers.noBody()).build()
        val initResp = http.send(initReq, HttpResponse.BodyHandlers.ofString())
        if (initResp.statusCode() !in 200..299) return null
        val initObj = json.parseToJsonElement(initResp.body()).jsonObject
        val uploadUrl = initObj["url"]?.jsonPrimitive?.contentOrNull ?: return null
        val preToken = initObj["token"]?.jsonPrimitive?.contentOrNull

        val boundary = "----MaxUpload${UUID.randomUUID().toString().replace("-", "")}"
        val out = ByteArrayOutputStream()
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"data\"; filename=\"$fileName\"\r\nContent-Type: $contentType\r\n\r\n".toByteArray())
        out.write(bytes)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val upReq = HttpRequest.newBuilder(URI.create(uploadUrl))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build()
        val upResp = http.send(upReq, HttpResponse.BodyHandlers.ofString())
        if (upResp.statusCode() !in 200..299) return null
        if (!preToken.isNullOrBlank()) return preToken
        val upObj = runCatching { json.parseToJsonElement(upResp.body()).jsonObject }.getOrNull()
        upObj?.get("token")?.jsonPrimitive?.contentOrNull
            ?: upObj?.get("photos")?.jsonObject?.values?.firstOrNull()?.jsonObject?.get("token")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    internal fun buildMessageJson(text: String, buttons: List<List<MaxButton>>): String = buildJsonObject {
        put("text", text)
        if (buttons.isNotEmpty()) {
            putJsonArray("attachments") { add(buildKeyboardAttachment(buttons)) }
        }
    }.toString()

    private fun buildKeyboardAttachment(buttons: List<List<MaxButton>>): JsonObject = buildJsonObject {
        put("type", "inline_keyboard")
        putJsonObject("payload") {
            putJsonArray("buttons") {
                buttons.filter { it.isNotEmpty() }.forEach { row ->
                    addJsonArray {
                        row.forEach { btn ->
                            addJsonObject {
                                if (!btn.url.isNullOrBlank()) {
                                    put("type", "link")
                                    put("text", btn.text.take(64))
                                    put("url", btn.url)
                                } else {
                                    put("type", "callback")
                                    put("text", btn.text.take(64))
                                    put("payload", (btn.payload ?: btn.text).take(128))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun request(url: String): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create(url)).header("Authorization", token.trim())
}
