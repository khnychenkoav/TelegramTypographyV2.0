package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@Serializable
internal data class TelegramAttachment(
    val message: Long, val fileId: String, val name: String, val kind: String,
    val caption: String = "", val at: Long = System.currentTimeMillis()
) {
    val image get() = kind in setOf("Фото", "Прототип") || name.substringAfterLast('.').lowercase() in
        setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    override fun toString() = "$kind · $name"
}

internal class AttachmentArchive(private val db: LocalDatabase) {
    fun store(scope: String, chat: Long, file: TelegramAttachment) = db.read {
        exec("INSERT OR REPLACE INTO telegram_files VALUES (?,?,?,?,?)",
            scope, chat, file.message, file.at, AppFiles.json.encodeToString(file))
    }

    fun recent(scope: String, chat: Long, since: Long = 0, limit: Int = 150) = db.read {
        select("SELECT payload FROM telegram_files WHERE scope=? AND chat=? AND at>=? ORDER BY message DESC LIMIT ?",
            scope, chat, since, limit) { AppFiles.json.decodeFromString<TelegramAttachment>(getString(1)) }
    }

    fun find(scope: String, chat: Long, message: Long) = db.read {
        select("SELECT payload FROM telegram_files WHERE scope=? AND chat=? AND message=?",
            scope, chat, message) { AppFiles.json.decodeFromString<TelegramAttachment>(getString(1)) }.singleOrNull()
    }
}

internal class TelegramFileDownload(private val api: String, private val directory: Path) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()

    fun download(token: String, file: TelegramAttachment, destination: Path? = null): Path {
        val secret = telegramToken(token) ?: throw OperationMessage("Проверьте токен Telegram во вкладке Telegram.")
        return try {
            val host = api.trimEnd('/')
            val request = HttpRequest.newBuilder(URI.create("$host/bot$secret/getFile")).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                    buildJsonObject { put("file_id", file.fileId) }.toString())).build()
            val answer = Json.parseToJsonElement(http.send(request, HttpResponse.BodyHandlers.ofString()).body()).jsonObject
            val telegramPath = (answer["result"] as? JsonObject)?.get("file_path")?.jsonPrimitive?.contentOrNull
                ?: throw OperationMessage("Telegram не выдал файл. Возможно, он недоступен или превышает лимит скачивания бота.")
            if (!telegramPath.matches(Regex("[A-Za-z0-9._/-]+")) || telegramPath.split('/').any { it in setOf("", ".", "..") }) {
                throw IOException()
            }
            val target = destination ?: Files.createTempDirectory(directory, "telegram-")
                .resolve(file.name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").takeLast(96).trim(' ', '.').ifBlank { "file" })
            val data = http.send(HttpRequest.newBuilder(URI.create("$host/file/bot$secret/$telegramPath"))
                .timeout(Duration.ofSeconds(40)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            data.body().use { body ->
                if (data.statusCode() != 200) throw IOException()
                val part = Files.createTempFile(target.toAbsolutePath().parent, "telegram-", ".part")
                try {
                    Files.copy(body, part, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    Files.move(part, target)
                } catch (existing: java.nio.file.FileAlreadyExistsException) {
                    throw OperationMessage("В этой папке уже есть файл с таким именем. Укажите другое имя.")
                } finally {
                    Files.deleteIfExists(part)
                }
            }
            if (destination == null) {
                target.parent.toFile().deleteOnExit()
                target.toFile().deleteOnExit()
            }
            target
        } catch (known: OperationMessage) {
            throw known
        } catch (_: Exception) {
            throw OperationMessage("Не удалось скачать вложение. Проверьте подключение и доступ к папке.")
        }
    }
}
