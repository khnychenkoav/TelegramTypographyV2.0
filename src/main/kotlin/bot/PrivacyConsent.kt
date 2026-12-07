package com.azarin.typography.bot

import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64

@Serializable
internal data class ConsentTerms(val version: String, val policyUrl: String, val consentText: String) {
    init {
        require(version.matches(Regex("[A-Za-z0-9._-]{1,40}")))
        val url = URI(policyUrl)
        require(policyUrl.length <= 512 && url.scheme == "https" && url.host != null && url.userInfo == null)
        require(consentText.isNotBlank() && consentText.length <= 3500)
        require("[ЗАПОЛНИТЬ" !in consentText)
    }

    val fingerprint: String
        get() = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(Json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8)))
    val displayedText get() = "Согласие на обработку персональных данных (редакция $version)\n\n$consentText"

    companion object {
        fun read(directory: Path, scope: String): ConsentTerms? = runCatching {
            val file = directory.resolve("privacy-$scope.json")
            require(Files.size(file) in 1L..32_768L)
            Json.decodeFromString(serializer(), Files.readString(file))
        }.getOrNull()
    }
}

internal class PrivacyConsent(
    private val db: LocalDatabase,
    private val scope: String,
    private val terms: ConsentTerms?,
    private val clock: Clock = Clock.systemUTC()
) {
    private val key = terms?.fingerprint

    fun accepted(user: Long): Boolean {
        val current = key ?: return false
        return runCatching {
            db.read {
                select("SELECT 1 FROM consent_receipts WHERE scope=? AND telegram_user=? AND fingerprint=?",
                    scope, user, current) { getInt(1) }.isNotEmpty()
            }
        }.getOrDefault(false)
    }

    fun accept(user: Long, callback: String, message: String?): Boolean {
        val shown = terms ?: return false
        if (callback != ACCEPT + key || message != shown.displayedText || user <= 0) return false
        return runCatching {
            db.transaction {
                exec("""INSERT INTO consent_receipts
                    (scope,telegram_user,fingerprint,version,accepted_at,consent_text,policy_url)
                    VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT(scope,telegram_user,fingerprint) DO NOTHING""",
                    scope, user, key, shown.version, clock.instant().toString(), shown.displayedText, shown.policyUrl)
            }
        }.isSuccess
    }

    fun policy(bot: Bot, chat: Long) {
        bot.sendMessage(ChatId.fromId(chat), terms?.let { "Политика обработки персональных данных:\n${it.policyUrl}" }
            ?: UNAVAILABLE)
    }

    fun prompt(bot: Bot, chat: Long) {
        val shown = terms
        if (shown == null) {
            bot.sendMessage(ChatId.fromId(chat), UNAVAILABLE)
            return
        }
        bot.sendMessage(ChatId.fromId(chat), shown.displayedText, replyMarkup = InlineKeyboardMarkup.create(listOf(
            listOf(InlineKeyboardButton.Url("Открыть политику", shown.policyUrl)),
            listOf(InlineKeyboardButton.CallbackData("Согласен на обработку данных", ACCEPT + key)),
            listOf(InlineKeyboardButton.CallbackData("Не согласен", DECLINE))
        )))
    }

    companion object {
        const val PREFIX = "pd:"
        const val ACCEPT = "pd:yes:"
        const val DECLINE = "pd:no"
        private const val UNAVAILABLE =
            "Приём заявок временно недоступен: не настроены документы об обработке данных. Не присылайте контакты или файлы."
    }
}
