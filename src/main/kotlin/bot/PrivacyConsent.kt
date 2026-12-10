package com.azarin.typography.bot

import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.github.kotlintelegrambot.network.fold
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Clock
import java.util.Base64
import java.util.UUID
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private fun digest(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

private fun checkedPrivacyUrl(link: String) {
    val url = runCatching { URI(link) }.getOrNull()
    require(link.length <= 512 && url?.scheme == "https" && url.host != null && url.userInfo == null) {
        "Укажите полную публичную ссылку, начиная с https://, без логина и пароля."
    }
}

@Serializable
internal data class ConsentTerms(val version: String, val policyUrl: String, val consentText: String, val consentUrl: String? = null) {
    init {
        require(version.matches(Regex("[A-Za-z0-9._-]{1,40}"))) { "Номер редакции: до 40 латинских букв, цифр, точек, дефисов или подчёркиваний." }
        checkedPrivacyUrl(policyUrl)
        consentUrl?.let(::checkedPrivacyUrl)
        require(consentText.isNotBlank() && consentText.length <= 3500 && "[ЗАПОЛНИТЬ" !in consentText) {
            "Введите полный текст согласия без заглушек (до 3500 символов)."
        }
    }

    val fingerprint get() = digest(Json.encodeToString(serializer(), this))
    val displayedText get() = "Согласие на обработку персональных данных\n\n$consentText"

    companion object {
        const val DEFAULT_POLICY_URL =
            "https://raw.githubusercontent.com/khnychenkoav/TelegramTypographyV2.0/master/docs/legal/privacy-policy.pdf"
        const val DEFAULT_PDN_CONSENT_URL =
            "https://raw.githubusercontent.com/khnychenkoav/TelegramTypographyV2.0/master/docs/legal/pdn-consent.pdf"
        const val DEFAULT_ADS_CONSENT_URL =
            "https://raw.githubusercontent.com/khnychenkoav/TelegramTypographyV2.0/master/docs/legal/ads-consent.pdf"

        val template = """
            Настоящим я, действуя свободно, своей волей и в своём интересе, подтверждаю свою дееспособность и даю конкретное, предметное, информированное и сознательное согласие Обществу с ограниченной ответственностью «Алмаз» (типография «Азарин», ИНН 5406578426, КПП 540601001, ОГРН 1155476017597, юридический адрес: 630005, Новосибирская область, г. Новосибирск, ул. Крылова, д. 38, email: azarinfp@yandex.ru, далее — Оператор) на обработку моих персональных данных на следующих условиях:

            1. Перечень персональных данных:
            • идентификатор пользователя в Telegram (user_id), имя, фамилия и имя пользователя (@username);
            • контактные данные, переданные мной в чате (номер телефона, адрес электронной почты, ссылки на мессенджеры и соцсети);
            • сведения, содержащиеся в моих сообщениях, параметрах заявок, комментариях к заказам, адресе доставки и прикреплённых макетах/файлах.

            2. Цели обработки персональных данных:
            • консультирование по полиграфической продукции и расчёт стоимости тиражей;
            • приём, оформление, согласование макетов и исполнение заявок на изготовление и доставку продукции;
            • обратная связь по статусу заказа, уточнению параметров и выдаче готовой продукции.

            3. Способы обработки, хранение и передача данных:
            Обработка включает сбор, запись, систематизацию, накопление, хранение, уточнение, извлечение, использование, обезличивание, блокирование, удаление и уничтожение с использованием средств автоматизации и без них.
            Локальная база данных Оператора размещена на территории Российской Федерации. Я уведомлён(а), что переписка ведётся через мессенджер Telegram (Telegram FZ-LLC), инфраструктура которого может использовать серверы за пределами РФ; при нежелании использовать Telegram я могу оформить заказ по телефону +7 (383) 285-38-50 или по email azarinfp@yandex.ru. При использовании автоматизированного ИИ-помощника применяются российские/локальные модели, а при обращении к внешним ИИ-сервисам персональные данные предварительно автоматически маскируются (обезличиваются) на стороне Оператора.

            4. Срок действия и порядок отзыва согласия:
            Согласие действует с момента его подтверждения в Telegram-боте в течение 3 (трёх) лет с даты последнего обращения либо до момента его отзыва.
            Я уведомлён(а), что могу отозвать согласие в любой момент через команду /privacy («Настройки → Согласие»), направив письмо на azarinfp@yandex.ru или письменное обращение по адресу: 630005, г. Новосибирск, ул. Крылова, д. 38.
            С Политикой обработки персональных данных Оператора ознакомлен(а). Это согласие не распространяется на рекламные рассылки.
        """.trimIndent()

        val advertisingTemplate = """
            Настоящим я, действуя свободно, своей волей и в своём интересе, в соответствии с ч. 1 ст. 18 Федерального закона от 13.03.2006 № 38-ФЗ «О рекламе» и ст. 15 Федерального закона от 27.07.2006 № 152-ФЗ «О персональных данных», даю предварительное согласие Обществу с ограниченной ответственностью «Алмаз» (типография «Азарин», ИНН 5406578426, КПП 540601001, ОГРН 1155476017597, адрес: 630005, Новосибирская область, г. Новосибирск, ул. Крылова, д. 38, email: azarinfp@yandex.ru, далее — Оператор) на получение сообщений рекламного и информационного характера.

            1. Содержание и каналы рассылки:
            Согласие распространяется на получение информации о скидках, акциях, специальных предложениях, новых видах полиграфической продукции и услугах типографии «Азарин» посредством сообщений в Telegram-боте, а также по указанным мной контактным данным (телефон, электронная почта, мессенджеры).

            2. Добровольность и независимость от заказа:
            Настоящее согласие является полностью добровольным и оформляется отдельно от согласия на обработку персональных данных. Отказ от данного согласия или его последующий отзыв не препятствуют консультированию, расчёту стоимости, оформлению и исполнению заказов.

            3. Срок действия и порядок отзыва:
            Согласие действует до момента его отзыва. Отозвать согласие и немедленно прекратить получение рассылок можно в любой момент:
            • в Telegram-боте — командой /privacy («Настройки → Согласие → Рекламная рассылка») или /unsubscribe;
            • по электронной почте azarinfp@yandex.ru с темой «Отказ от рассылки»;
            • письменно по адресу: 630005, г. Новосибирск, ул. Крылова, д. 38.
        """.trimIndent()

        fun read(directory: Path, scope: String): ConsentTerms? = runCatching {
            val file = directory.resolve("privacy-$scope.json")
            require(Files.size(file) in 1L..32_768L)
            Json.decodeFromString(serializer(), Files.readString(file))
        }.getOrNull()
    }
}

internal data class ConsentReceipt(
    val user: Long, val version: String, val time: String, val text: String,
    val policyUrl: String, val consentUrl: String?, val active: Boolean, val prompt: String?
)

internal class PrivacyConsent(
    private val db: LocalDatabase,
    private val scope: String,
    private val terms: ConsentTerms?,
    private val clock: Clock = Clock.systemUTC(),
    private val advertising: Boolean = false
) {
    private data class Prompt(val user: Long, val dataKey: String, val adsKey: String?, val text: String, val at: Instant)
    private val prompts = ConcurrentHashMap<String, Prompt>()
    private data class Configuration(val terms: ConsentTerms, val generation: String? = null) {
        fun key(personal: String?): String =
            if (generation == null && personal == null) terms.fingerprint
            else digest("${terms.fingerprint}:${generation.orEmpty()}:${personal.orEmpty()}")
    }

    private fun Connection.current(): Configuration? =
        select("SELECT version,policy_url,consent_text,consent_url,generation FROM consent_configuration WHERE scope=?", scope) {
            Configuration(ConsentTerms(getString(1), getString(2), getString(3), getString(4)), getString(5))
        }.singleOrNull() ?: terms?.let { Configuration(it) }

    private fun Connection.personal(user: Long): String? =
        select("SELECT generation FROM consent_withdrawals WHERE scope=? AND telegram_user=? ORDER BY id DESC LIMIT 1",
            scope, user) { getString(1) }.singleOrNull()

    fun currentTerms() = db.read { current()?.terms }

    private fun Connection.save(shown: ConsentTerms) {
        exec("""INSERT INTO consent_configuration(scope,version,policy_url,consent_text,consent_url,generation)
            VALUES (?,?,?,?,?,?) ON CONFLICT(scope) DO UPDATE SET version=excluded.version,
            policy_url=excluded.policy_url,consent_text=excluded.consent_text,consent_url=excluded.consent_url,
            generation=excluded.generation""", scope, shown.version, shown.policyUrl, shown.consentText, shown.consentUrl,
            UUID.randomUUID().toString())
    }

    fun saveTerms(shown: ConsentTerms) = db.transaction {
        if (shown != current()?.terms) save(shown)
    }

    /** Records consent directly (used by MAX client inline consent flow). */
    fun acceptDirect(user: Long): Boolean = db.transaction {
        val active = current() ?: return@transaction false
        val key = active.key(personal(user))
        if (!hasReceipt(user, key)) insertReceipt(user, active.terms, key, active.terms.displayedText)
        true
    }

    fun renewForAll() = db.transaction {
        val shown = requireNotNull(current()) { "Сначала сохраните текст и ссылку на политику." }
        save(shown.terms)
    }

    private fun Connection.hasReceipt(user: Long, key: String) =
        select("SELECT 1 FROM consent_receipts WHERE scope=? AND telegram_user=? AND fingerprint=?",
            scope, user, key) { getInt(1) }.isNotEmpty()

    private fun Connection.insertReceipt(user: Long, shown: ConsentTerms, key: String, prompt: String) {
        exec("""INSERT INTO consent_receipts
            (scope,telegram_user,fingerprint,version,accepted_at,consent_text,policy_url,consent_url,prompt_text)
            VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(scope,telegram_user,fingerprint) DO NOTHING""",
            scope, user, key, shown.version, clock.instant().toString(), display(shown),
            shown.policyUrl, shown.consentUrl, prompt)
    }

    fun acceptPrompt(user: Long, id: String, acceptAds: Boolean, ads: PrivacyConsent): Boolean {
        val issued = prompts[id]?.takeIf { it.user == user && it.at.plusSeconds(1800).isAfter(clock.instant()) } ?: return false
        if (user <= 0) return false
        return db.transaction {
            val data = current() ?: return@transaction false
            val dataKey = data.key(personal(user))
            if (dataKey != issued.dataKey) return@transaction false
            val advertisingTerms = if (acceptAds) with(ads) {
                current()?.takeIf { it.terms.consentUrl != null && it.key(personal(user)) == issued.adsKey }
            } ?: return@transaction false else null
            insertReceipt(user, data.terms, dataKey, issued.text)
            if (advertisingTerms != null) with(ads) { insertReceipt(user, advertisingTerms.terms, requireNotNull(issued.adsKey), issued.text) }
            else if (issued.adsKey != null) with(ads) {
                if (current()?.key(personal(user)) == issued.adsKey && hasReceipt(user, issued.adsKey)) removeAgreement(user)
            }
            prompts.entries.removeIf { it.value.user == user }
            true
        }
    }

    fun showChoices(bot: Bot, chat: Long, ads: PrivacyConsent, full: Boolean = false) {
        val state = db.snapshot {
            val data = current() ?: return@snapshot null
            val key = data.key(personal(chat))
            val ad = with(ads) { current()?.takeIf { it.terms.consentUrl != null } }
            val adKey = with(ads) { ad?.key(personal(chat)) }
            Triple(data to key, ad to adKey, hasReceipt(chat, key) to (adKey?.let { with(ads) { hasReceipt(chat, it) } } ?: false))
        }
        if (state == null) {
            bot.sendMessage(ChatId.fromId(chat), UNAVAILABLE)
            return
        }
        val (data, advertisingTerms, active) = state
        val (terms, dataKey) = data
        val (ad, adKey) = advertisingTerms
        val (dataActive, adActive) = active
        val text = if (full) display(terms.terms) else buildString {
            append(if (dataActive) "Согласие на обработку данных действует." else DATA_NOTICE)
            if (ad != null) append(if (adActive) "\nРекламная подписка включена." else "\nРеклама — по желанию. Можно пользоваться ботом без подписки.")
        }
        val id = UUID.randomUUID().toString()
        val rows = buildList {
            add(listOf(terms.terms.consentUrl?.let { InlineKeyboardButton.Url("Читать согласие", it) }
                ?: InlineKeyboardButton.CallbackData("Читать согласие", READ),
                InlineKeyboardButton.Url("Политика", terms.terms.policyUrl)))
            ad?.terms?.consentUrl?.let { add(listOf(InlineKeyboardButton.Url("Условия рассылки", it))) }
            if (!dataActive) {
                if (ad != null) add(listOf(orderButton("Согласен на данные и рекламу", BOTH + id)))
                add(listOf(orderButton(if (ad == null) "Согласен" else "Только обработка данных", DATA + id)))
                add(listOf(orderButton("Не согласен", DECLINE)))
            } else {
                if (adActive) add(listOf(orderButton("Отписаться от рекламы", AD_WITHDRAW_ASK)))
                else if (ad != null) add(listOf(orderButton("Подписаться на рекламу", BOTH + id)))
                add(listOf(orderButton("Отозвать согласие на обработку", WITHDRAW_ASK)))
                add(listOf(orderButton("‹ Назад", "menu:settings")))
            }
        }
        val now = clock.instant()
        prompts.entries.removeIf { it.value.at.plusSeconds(1800).isBefore(now) }
        prompts.entries.filter { it.value.user == chat }.sortedByDescending { it.value.at }.drop(3)
            .forEach { prompts.remove(it.key, it.value) }
        val issued = Prompt(chat, dataKey, adKey, text, now)
        prompts[id] = issued
        bot.sendMessage(ChatId.fromId(chat), text, replyMarkup = InlineKeyboardMarkup.create(rows))
            .fold({}, { prompts.remove(id, issued) })
    }

    fun accepted(user: Long): Boolean = runCatching {
        db.snapshot { current()?.let { hasReceipt(user, it.key(personal(user))) } ?: false }
    }.getOrDefault(false)

    fun accept(user: Long, callback: String, message: String?): Boolean = runCatching {
        db.transaction {
            val shown = current() ?: return@transaction false
            val key = shown.key(personal(user))
            if (advertising && shown.terms.consentUrl == null) return@transaction false
            val validText = message == display(shown.terms) || message == notice ||
                advertising && shown.terms.consentUrl != null && message == DATA_NOTICE
            if (callback != acceptPrefix + key || !validText || user <= 0) return@transaction false
            insertReceipt(user, shown.terms, key, requireNotNull(message))
            true
        }
    }.getOrDefault(false)

    fun withdraw(user: Long, callback: String?): Boolean = runCatching {
        db.transaction {
            val shown = current() ?: return@transaction false
            val key = shown.key(personal(user))
            if ((callback != null && callback != withdrawPrefix + key) || !hasReceipt(user, key)) return@transaction false
            removeAgreement(user)
            true
        }
    }.getOrDefault(false)

    private fun Connection.removeAgreement(user: Long) {
        exec("INSERT INTO consent_withdrawals(scope,telegram_user,generation,withdrawn_at) VALUES (?,?,?,?)",
            scope, user, UUID.randomUUID().toString(), clock.instant().toString())
    }

    fun receipts(beforeRow: Long = Long.MAX_VALUE, limit: Int = 200): List<Pair<Long, ConsentReceipt>> = db.snapshot {
        val shown = current()
        select("""SELECT r.rowid,r.telegram_user,r.version,r.accepted_at,r.consent_text,r.policy_url,r.consent_url,r.fingerprint,
            (SELECT w.generation FROM consent_withdrawals w WHERE w.scope=r.scope AND w.telegram_user=r.telegram_user
                ORDER BY w.id DESC LIMIT 1),
            r.prompt_text FROM consent_receipts r WHERE r.scope=? AND r.rowid < ? ORDER BY r.rowid DESC LIMIT ?""",
            scope, beforeRow, limit.coerceIn(1, 200)) {
            getLong(1) to ConsentReceipt(getLong(2), getString(3), getString(4), getString(5), getString(6),
                getString(7), shown?.key(getString(9)) == getString(8), getString(10))
        }
    }

    private fun display(shown: ConsentTerms): String = if (advertising)
        "Согласие на получение рекламы\n\n${shown.consentText}" else shown.displayedText

    fun activeRecipients(): List<Long> = db.snapshot {
        val shown = current() ?: return@snapshot emptyList()
        select("""SELECT r.telegram_user,r.fingerprint,
            (SELECT w.generation FROM consent_withdrawals w WHERE w.scope=r.scope AND w.telegram_user=r.telegram_user
                ORDER BY w.id DESC LIMIT 1)
            FROM consent_receipts r WHERE r.scope=?""", scope) {
            getLong(1).takeIf { shown.key(getString(3)) == getString(2) }
        }.filterNotNull().distinct()
    }

    fun policy(bot: Bot, chat: Long) {
        bot.sendMessage(ChatId.fromId(chat), runCatching { currentTerms() }.getOrNull()?.let {
            "Политика обработки персональных данных:\n${it.policyUrl}"
        } ?: UNAVAILABLE)
    }

    fun advertisingOptions(chat: Long): List<InlineKeyboardButton> = runCatching {
        db.snapshot {
            val current = current() ?: return@snapshot emptyList()
            val link = current.terms.consentUrl ?: return@snapshot emptyList()
            val key = current.key(personal(chat))
            val checkbox = if (hasReceipt(chat, key))
                InlineKeyboardButton.CallbackData("☑ Получать рекламу", AD_WITHDRAW + key)
            else InlineKeyboardButton.CallbackData("☐ Получать рекламу", AD_ACCEPT + key)
            listOf(checkbox, InlineKeyboardButton.Url("Условия рассылки", link))
        }
    }.getOrDefault(emptyList())

    private val notice get() = if (advertising) AD_NOTICE else DATA_NOTICE

    fun prompt(bot: Bot, chat: Long, settings: Boolean = false,
               marketing: List<InlineKeyboardButton> = emptyList(), fullDocument: Boolean = false,
               editNotice: Long? = null) {
        val state = runCatching {
            db.snapshot {
                current()?.let {
                    val key = it.key(personal(chat))
                    Triple(it.terms, key, settings && hasReceipt(chat, key))
                }
            }
        }.getOrNull()
        if (state == null) {
            if (editNotice == null)
                bot.sendMessage(ChatId.fromId(chat), if (advertising) "Рекламная подписка пока недоступна." else UNAVAILABLE)
            return
        }
        val (shown, key, active) = state
        val showFull = fullDocument || active
        val buttons = buildList {
            if (!showFull) {
                val read = shown.consentUrl?.let {
                    InlineKeyboardButton.Url(if (advertising) "Условия рассылки" else "Читать согласие", it)
                } ?: InlineKeyboardButton.CallbackData("Читать согласие", if (advertising) AD_READ else READ)
                add(listOf(read))
            }
            if (active) {
                add(listOf(InlineKeyboardButton.CallbackData(
                    if (advertising) "Отписаться от рекламы" else "Отозвать согласие", withdrawAsk)))
            } else {
                add(listOf(
                    InlineKeyboardButton.CallbackData(if (advertising) "Подписаться" else "Согласен", acceptPrefix + key),
                    InlineKeyboardButton.CallbackData(
                        if (advertising) "Не подписываться" else "Не согласен", if (advertising) AD_DECLINE else DECLINE)
                ))
            }
            if (!advertising && marketing.isNotEmpty()) {
                if (active) add(listOf(InlineKeyboardButton.CallbackData("Рекламная рассылка", AD_VIEW)))
                else add(marketing)
            }
            if (active || advertising) add(listOf(InlineKeyboardButton.CallbackData(
                "‹ Назад", if (advertising) VIEW else "menu:settings")))
        }
        val markup = InlineKeyboardMarkup.create(buttons)
        if (editNotice == null) {
            bot.sendMessage(ChatId.fromId(chat), if (showFull) display(shown) else notice, replyMarkup = markup)
        } else {
            bot.editMessageReplyMarkup(chatId = ChatId.fromId(chat), messageId = editNotice, replyMarkup = markup)
        }
    }

    fun confirmWithdrawal(bot: Bot, chat: Long) {
        val key = runCatching {
            db.snapshot { current()?.key(personal(chat))?.takeIf { hasReceipt(chat, it) } }
        }.getOrNull()
        if (key == null) {
            prompt(bot, chat)
            return
        }
        bot.sendMessage(ChatId.fromId(chat),
            if (advertising) "Отписаться от рекламной рассылки? Это не повлияет на заказы."
            else "Отозвать согласие? Бот перестанет принимать новые обращения. Уже оформленные заказы автоматически не удалятся.",
            replyMarkup = InlineKeyboardMarkup.create(listOf(
                listOf(InlineKeyboardButton.CallbackData("Да, отозвать", withdrawPrefix + key)),
                listOf(InlineKeyboardButton.CallbackData("Назад", if (advertising) AD_VIEW else VIEW))
            )))
    }

    private val acceptPrefix get() = if (advertising) AD_ACCEPT else ACCEPT
    private val withdrawPrefix get() = if (advertising) AD_WITHDRAW else WITHDRAW
    private val withdrawAsk get() = if (advertising) AD_WITHDRAW_ASK else WITHDRAW_ASK

    companion object {
        const val AD_PREFIX = "ad:"
        const val AD_VIEW = "ad:view"
        const val AD_READ = "ad:read"
        const val AD_ACCEPT = "ad:yes:"
        const val AD_DECLINE = "ad:no"
        const val AD_WITHDRAW = "ad:out:"
        const val AD_WITHDRAW_ASK = "ad:withdraw"
        fun advertisingScope(id: String) = "$id:advertising"

        const val PREFIX = "pd:"
        const val ACCEPT = "pd:yes:"
        const val DATA = "pd:data:"
        const val BOTH = "pd:both:"
        const val DECLINE = "pd:no"
        const val VIEW = "pd:view"
        const val READ = "pd:read"
        const val WITHDRAW_ASK = "pd:withdraw"
        const val WITHDRAW = "pd:out:"
        const val DATA_NOTICE = "Чтобы пользоваться ботом, подтвердите согласие на обработку персональных данных."
        const val AD_NOTICE = "Хотите получать предложения и акции типографии в Telegram? Подписка необязательна."
        private const val UNAVAILABLE = "Бот пока не принимает заявки. Попробуйте позже."
    }
}
