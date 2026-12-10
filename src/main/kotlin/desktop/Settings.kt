package com.azarin.typography.desktop

import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.util.Base64
import java.nio.file.FileSystemException
import java.nio.file.AtomicMoveNotSupportedException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText

@Serializable
enum class Provider(val label: String) {
    OFF("Выключена"), BUNDLED("Встроенная llama.cpp"), OLLAMA("Ollama"), LLAMA_CPP("llama.cpp / LM Studio"),
    OPENAI("OpenAI"), DEEPSEEK("DeepSeek"), OPENROUTER("OpenRouter"),
    COMPATIBLE("Другой OpenAI-совместимый API"), GIGA("GigaChat");

    override fun toString() = label

    fun defaultUrl() = when (this) {
        OLLAMA -> "http://localhost:11434/v1"
        LLAMA_CPP -> "http://localhost:8080/v1"
        OPENAI -> "https://api.openai.com/v1"
        DEEPSEEK -> "https://api.deepseek.com"
        OPENROUTER -> "https://openrouter.ai/api/v1"
        GIGA -> "https://api.giga.chat/v1"
        else -> ""
    }
}

@Serializable
enum class TonePreset(val label: String, val directive: String) {
    FRIENDLY("Дружелюбный (по умолчанию)", "Общайтесь дружелюбно, спокойно и понятно, как заботливый менеджер типографии."),
    BUSINESS("Деловой B2B", "Общайтесь строго по-деловому, структурированно и лаконично, в стиле B2B-менеджера."),
    CONCISE("Максимально краткий", "Отвечайте максимально коротко: факты, цифры и один конкретный следующий шаг без лишних слов.");

    override fun toString() = label
}

@Serializable
data class BrandingSettings(
    val accentHex: String = "#2563eb",
    val logoPath: String = "",
    val windowTitle: String = "Панель типографии",
    val subtitle: String = "Панель типографии"
) {
    fun validate() {
        require(accentHex.matches(Regex("^#[0-9A-Fa-f]{6}$"))) { "Цвет акцента задаётся в HEX формате, например #943c12." }
        require(windowTitle.isNotBlank() && windowTitle.length <= 80) { "Заголовок окна: до 80 символов." }
        require(subtitle.length <= 60) { "Подзаголовок панели: до 60 символов." }
        require(logoPath.isBlank() || Files.isRegularFile(Path.of(logoPath))) { "Файл логотипа не найден." }
    }
}

@Serializable
enum class PaymentProvider(val title: String) {
    OFF("Выключено"),
    YOOKASSA("ЮKassa (API v3)"),
    TBANK("Т-Банк Эквайринг (v2)"),
    SBER("СберБанк Эквайринг"),
    ROBOKASSA("Робокасса"),
    STATIC_LINK("СБП / своя ссылка оплаты");
    override fun toString() = title
}

@Serializable
data class PaymentSettings(
    val provider: PaymentProvider = PaymentProvider.OFF,
    val testMode: Boolean = false,
    val autoSendOnEstimate: Boolean = true,
    val returnUrl: String = "https://t.me",
    val yookassaShopId: String = "",
    val yookassaSecretKey: String = "",
    val tbankTerminalKey: String = "",
    val tbankPassword: String = "",
    val sberUserName: String = "",
    val sberPassword: String = "",
    val sberGatewayUrl: String = "",
    val robokassaLogin: String = "",
    val robokassaPassword1: String = "",
    val robokassaPassword2: String = "",
    val robokassaHashAlg: String = "SHA-256",
    val staticPayUrl: String = ""
) {
    val isEnabled get() = provider != PaymentProvider.OFF
    fun validate() {
        when (provider) {
            PaymentProvider.OFF -> Unit
            PaymentProvider.YOOKASSA -> require(yookassaShopId.isNotBlank() && yookassaSecretKey.isNotBlank()) { "ЮKassa: укажите Shop ID и секретный ключ." }
            PaymentProvider.TBANK -> require(tbankTerminalKey.isNotBlank() && tbankPassword.isNotBlank()) { "Т-Банк: укажите TerminalKey и пароль терминала." }
            PaymentProvider.SBER -> require(sberUserName.isNotBlank() && sberPassword.isNotBlank()) { "СберБанк: укажите логин (userName) и пароль API." }
            PaymentProvider.ROBOKASSA -> require(robokassaLogin.isNotBlank() && robokassaPassword1.isNotBlank()) { "Робокасса: укажите MerchantLogin и Пароль #1." }
            PaymentProvider.STATIC_LINK -> require(staticPayUrl.startsWith("https://")) { "Укажите HTTPS-ссылку для оплаты." }
        }
    }
}

@Serializable
enum class VoiceModelPreset(val title: String, val fileName: String, val downloadUrl: String, val sizeHint: String) {
    TINY("Whisper Tiny (быстро, ~75 МБ)", "ggml-tiny.bin", "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin", "75 МБ"),
    BASE("Whisper Base (баланс, ~142 МБ)", "ggml-base.bin", "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin", "142 МБ"),
    SMALL_Q5("Whisper Small Q5 (точнее для RU, ~190 МБ)", "ggml-small-q5_1.bin", "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin", "190 МБ");
    override fun toString() = title
}

@Serializable
data class VoiceSettings(
    val enabled: Boolean = false,
    val model: VoiceModelPreset = VoiceModelPreset.BASE,
    val language: String = "ru"
)

@Serializable
data class MaxBotSettings(
    val enabled: Boolean = false,
    val token: String = "",
    val apiUrl: String = "https://platform-api2.max.ru"
) {
    fun validate() {
        if (!enabled) return
        require(token.isNotBlank()) { "MAX: вставьте токен бота." }
        require(apiUrl.startsWith("https://")) { "MAX: адрес API должен начинаться с https://." }
    }
}

fun defaultQuickReplies(): List<String> = listOf(
    "Нужен макет в кривых (PDF / AI / CDR, CMYK, вылеты по 2 мм).",
    "Уточните, пожалуйста, адрес доставки или удобный пункт самовывоза.",
    "Срок изготовления — 2–3 рабочих дня после согласования макета.",
    "Макет проверили, всё отлично — запускаем в печать!",
    "Заказ готов! Можно забирать в выбранном пункте выдачи."
)

@Serializable
data class MessageTemplates(
    val afterQuote: String = "Если оценка подходит, можно оформить заявку. Хотите другую бумагу, отделку, тираж или цену? Напишите, что для вас важно. Можно отложить решение.",
    val reviewRequest: String = "Заказ получен, всё ли хорошо? Оцените от 1 до 5.",
    val abandonedQuote: String = "Здравствуйте! Остались ли вопросы по недавнему расчёту? Могу сравнить другой формат, тираж или помочь оформить заявку."
) {
    fun validate() {
        require(afterQuote.length <= 600 && reviewRequest.length <= 400 && abandonedQuote.length <= 600) {
            "Шаблоны сообщений должны быть короче 600 символов."
        }
    }
}

@Serializable
data class PickupBranchConfig(
    val id: String,
    val label: String,
    val address: String,
    val mapQuery: String = ""
) {
    fun validate() {
        require(id.matches(Regex("[a-z0-9_-]{1,24}"))) { "Код точки выдачи: латиница, цифры, дефис или подчёркивание (до 24 символов)." }
        require(label.isNotBlank() && label.length <= 48) { "Название кнопки точки выдачи: до 48 символов." }
        require(address.isNotBlank() && address.length <= 160) { "Адрес или описание точки выдачи: до 160 символов." }
        require(mapQuery.length <= 120) { "Поисковый запрос для карт: до 120 символов." }
    }
}

fun defaultPickupBranches(): List<PickupBranchConfig> = listOf(
    PickupBranchConfig("krylova", "Крылова, 38", "Крылова, 38 · метро «Маршала Покрышкина»", "Азарин Крылова 38"),
    PickupBranchConfig("krasny", "Красный проспект, 31", "Красный проспект, 31 · метро «Площадь Ленина»", "Азарин Красный проспект 31"),
    PickupBranchConfig("koroleva", "Королёва, 40 к. 9", "Королёва, 40 к. 9 · фабрика резки", "Азарин Королёва 40"),
    PickupBranchConfig("delivery", "Доставка", "Доставка по Новосибирску", "")
)

@Serializable
data class ModelSettings(
    val provider: Provider = Provider.OFF,
    val url: String = "",
    val model: String = "",
    val key: String = "",
    val scope: String = "GIGACHAT_API_PERS",
    val certificate: String = "",
    val timeoutSeconds: Int = 0,
    val temperature: Double? = null,
    val maxTokens: Int = 0,
    @Transient internal val builtIn: Boolean = false
) {
    fun validate() {
        if (provider == Provider.OFF) return
        require(timeoutSeconds == 0 || timeoutSeconds in 3..300) { "Тайм-аут модели задаётся от 3 до 300 секунд." }
        require(temperature == null || (temperature.isFinite() && temperature in 0.0..2.0)) { "Температура модели должна быть от 0 до 2." }
        require(maxTokens == 0 || maxTokens in 64..16384) { "Максимум токенов ответа должен быть от 64 до 16384." }
        if (provider == Provider.BUNDLED) {
            require(LocalAiProfile.entries.any { it.name == model } || LocalModelLibrary.isRegisteredId(model)) { "Выберите профиль встроенной модели." }
            return
        }
        val address = runCatching { URI.create(url) }.getOrNull()
        require(address != null && address.scheme in setOf("http", "https") &&
            address.host != null && address.userInfo == null && address.query == null && address.fragment == null) {
            "Укажите адрес API, например http://localhost:11434/v1."
        }
        require(model.isNotBlank()) { "Укажите имя модели." }
        require(provider !in setOf(Provider.OPENAI, Provider.DEEPSEEK, Provider.OPENROUTER, Provider.GIGA) ||
            key.isNotBlank()) { "Введите ключ API." }
        require(address.scheme == "https" || address.host in setOf("localhost", "127.0.0.1", "[::1]") || key.isBlank()) {
            "Для передачи ключа по сети используйте HTTPS."
        }
        if (provider == Provider.GIGA) {
            require(scope in setOf("GIGACHAT_API_PERS", "GIGACHAT_API_B2B", "GIGACHAT_API_CORP")) { "Выберите тип доступа GigaChat." }
            require(address.scheme == "https") { "Для GigaChat требуется HTTPS." }
            require(certificate.isBlank() || Files.isRegularFile(Path.of(certificate))) { "Файл сертификата не найден." }
        }
    }
}

private const val OLD_GREETING = "Помогу рассчитать стоимость, принять макет или передать вопрос менеджеру."
private const val FRIENDLY_GREETING = "Помогу подобрать печать, рассчитать тираж или передать заявку менеджеру. Напишите, что хотите сделать, или выберите пункт ниже. Если у вас уже есть макет, можете прикрепить его прямо здесь."

internal const val STARTER_PACK_VERSION = 2

@Serializable
data class AppSettings(
    val token: String = "",
    val operatorChat: Long = 0,
    val shop: String = "Азарин",
    val greeting: String = FRIENDLY_GREETING,
    val information: String = AzarinDefaults.contacts,
    val fileRequirements: String = AzarinDefaults.files,
    val instructions: String = AzarinDefaults.assistant,
    val fast: ModelSettings = ModelSettings(),
    val smart: ModelSettings = ModelSettings(),
    val faqs: List<Faq> = AzarinDefaults.faqs,
    val flows: List<OrderFlow> = AzarinDefaults.flows(),
    val originalFaqs: Boolean = false,
    val image: ModelSettings = ModelSettings(),
    val starterPackVersion: Int = STARTER_PACK_VERSION,
    val telegramArtwork: Map<ArtworkSlot, String> = emptyMap(),
    val allowCloudText: Boolean = false,
    val fallbackToLocal: Boolean = true,
    val fallbackLocalProfile: String = "CPU",
    val advertisingEnabled: Boolean = false,
    val dailyExpertRequests: Int = 40,
    val dailyImages: Int = 4,
    val pickupBranches: List<PickupBranchConfig> = defaultPickupBranches(),
    val citySlug: String = "novosibirsk",
    val reviewDelayMinutes: Int = 150,
    val abandonedQuoteReminderMinutes: Int = 0,
    val tone: TonePreset = TonePreset.FRIENDLY,
    val branding: BrandingSettings = BrandingSettings(),
    val templates: MessageTemplates = MessageTemplates(),
    val slaAlertMinutes: Int = 30,
    val quickReplies: List<String> = defaultQuickReplies(),
    val payment: PaymentSettings = PaymentSettings(),
    val voice: VoiceSettings = VoiceSettings(),
    val maxBot: MaxBotSettings = MaxBotSettings()
) {
    fun validate() {
        require(shop.isNotBlank() && shop.length <= 100) { "Введите название типографии (до 100 символов)." }
        require(dailyExpertRequests in 0..1000 && dailyImages in 0..1000) { "Суточные лимиты должны быть от 0 до 1000." }
        require(greeting.length <= 1500 && information.length <= 3500 && fileRequirements.length <= 3500) {
            "Сократите приветствие до 1500, контакты и требования до 3500 символов."
        }
        listOf("Быстрая" to fast, "Экспертная" to smart, "Генерация изображений" to image).forEach { (name, model) ->
            try {
                model.validate()
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("$name модель. ${error.message}")
            }
        }
        require(telegramArtwork.values.all { it.isEmpty() || isArtworkFile(it) }) { "Неверная ссылка на картинку Telegram." }
        require(LocalAiProfile.entries.any { it.name == fallbackLocalProfile } ||
            LocalModelLibrary.isRegisteredId(fallbackLocalProfile)) { "Выберите локальный профиль для резерва." }
        if (allowCloudText) for (choice in listOf(fast, smart, image)) {
            if (choice.provider !in setOf(Provider.OFF, Provider.BUNDLED) && clientModel(choice) != choice) {
                require(URI.create(choice.url).scheme == "https") { "Облачной модели нужен адрес HTTPS." }
            }
        }
        require(image.provider in imageProviders) { "Выберите провайдера изображений." }
        faqs.forEach {
            require(it.triggers.isNotEmpty() && it.triggers.all(String::isNotBlank) && it.answer.length in 1..3500) {
                "Для каждого автоответа нужны фразы и ответ до 3500 символов."
            }
        }
        require(flows.size <= 120) { "Можно добавить до 120 сценариев." }
        require(flows.map { it.id }.distinct().size == flows.size) { "Сценарии должны иметь разные идентификаторы." }
        flows.forEach(OrderFlow::validate)
        require(pickupBranches.isNotEmpty() && pickupBranches.size <= 12) { "Укажите от 1 до 12 точек выдачи или способов доставки." }
        require(pickupBranches.map { it.id }.distinct().size == pickupBranches.size) { "Коды точек выдачи должны быть уникальными." }
        pickupBranches.forEach(PickupBranchConfig::validate)
        require(citySlug.isBlank() || citySlug.matches(Regex("[a-z0-9_-]{2,40}"))) { "Код города 2ГИС: латиница в нижнем регистре, например novosibirsk или moscow." }
        require(reviewDelayMinutes in 1..43200) { "Задержка запроса отзыва: от 1 минуты до 30 дней." }
        require(abandonedQuoteReminderMinutes in 0..10080) { "Напоминание о брошенном расчёте: 0 (выкл.) или до 7 дней (10080 мин)." }
        require(slaAlertMinutes in 0..1440) { "SLA-алерт по забытым заявкам: 0 (выкл.) или до 1440 мин." }
        require(quickReplies.size <= 20 && quickReplies.all { it.length <= 400 }) { "Быстрые ответы: до 20 шаблонов по 400 символов." }
        branding.validate()
        templates.validate()
        payment.validate()
        maxBot.validate()
    }

    fun validateTelegram() {
        require(!telegramToken(token).isNullOrEmpty()) { "Вставьте токен от @BotFather целиком в формате цифры:ключ." }
    }
}

val imageProviders = arrayOf(Provider.OFF, Provider.GIGA, Provider.OPENAI, Provider.COMPATIBLE)

fun telegramToken(text: String): String? {
    val clean = text.filterNot { Character.getType(it) == Character.FORMAT.toInt() }
    return Regex("(?<![A-Za-z0-9_-])(?:bot)?([0-9]+:[A-Za-z0-9_-]+)(?![A-Za-z0-9_-])")
        .findAll(clean).map { it.groupValues[1] }.distinct().singleOrNull()
}

class AppFiles(val directory: Path) {
    private val config = directory.resolve("settings.json")
    var secretReadIssue: String? = null
        private set

    init {
        if (directory == defaultDirectory()) {
            val old = directory.resolveSibling("TypographyBot")
            Files.createDirectories(directory)
            listOf("settings.json", "prices.json", "metrics.json", "users.txt").forEach { name ->
                val source = old.resolve(name)
                val target = directory.resolve(name)
                if (Files.isRegularFile(source) && !target.exists()) Files.copy(source, target)
            }
        }
    }

    fun readSettings(): AppSettings {
        if (!config.exists()) return if (BundledAi.installed()) {
            val defaultCpu = LocalAiProfile.CPU.settings()
            AppSettings(fast = defaultCpu, smart = defaultCpu)
        } else AppSettings()
        val document = json.parseToJsonElement(config.readText()).jsonObject
        val stored = json.decodeFromString<AppSettings>(document.toString())
        secretReadIssue = null
        val original = stored.mapSecrets { value ->
            runCatching { decrypt(value) }.getOrElse {
                secretReadIssue = "Ключи из другого профиля Windows. Введите заново токен Telegram и ключи моделей."
                ""
            }
        }
        if (Platform.isWindows() && secretReadIssue == null && listOf(stored.token, stored.fast.key, stored.smart.key, stored.image.key)
                .any { it.isNotBlank() && !it.startsWith(SECRET_PREFIX) }) writeSettings(original)
        val saved = original.copy(
            greeting = if (original.greeting == OLD_GREETING) FRIENDLY_GREETING else original.greeting,
            faqs = original.faqs.map(AzarinDefaults::refreshFaq)
        )
        if ("starterPackVersion" in document && saved.starterPackVersion >= STARTER_PACK_VERSION) return saved
        val legacy = "starterPackVersion" !in document
        val presetFaqs = if (legacy) AzarinDefaults.faqs else AzarinServices.faqs
        val presetFlows = if (legacy) AzarinDefaults.flows() else AzarinServices.flows()
        fun key(value: String) = value.trim().lowercase()
        val usedPhrases = saved.faqs.flatMap(Faq::triggers).map(::key).toMutableSet()
        val usedNames = saved.flows.map { key(it.name) }.toSet()
        val usedIds = saved.flows.map(OrderFlow::id).toSet()
        val newFaqs = presetFaqs.mapNotNull { preset ->
            val triggers = preset.triggers.filter { usedPhrases.add(key(it)) }
            preset.copy(triggers = triggers).takeIf { triggers.isNotEmpty() }
        }
        val newFlows = presetFlows.filter { it.id !in usedIds && key(it.name) !in usedNames }
            .take((120 - saved.flows.size).coerceAtLeast(0))
        val priorImage = listOf(saved.smart, saved.fast).firstOrNull { it.provider == Provider.GIGA }
        return saved.copy(
            information = saved.information.ifBlank { if (legacy) AzarinDefaults.contacts else "" },
            fileRequirements = saved.fileRequirements.ifBlank { if (legacy) AzarinDefaults.files else "" },
            instructions = saved.instructions.ifBlank { if (legacy) AzarinDefaults.assistant else "" },
            faqs = saved.faqs + newFaqs,
            flows = saved.flows + newFlows,
            originalFaqs = !legacy && saved.originalFaqs,
            image = if (legacy) priorImage ?: saved.image else saved.image,
            starterPackVersion = STARTER_PACK_VERSION
        )
    }

    fun writeSettings(settings: AppSettings) = write(config, json.encodeToString(settings.mapSecrets(::encrypt)))

    private fun AppSettings.mapSecrets(transform: (String) -> String) = copy(
        token = transform(token), fast = fast.copy(key = transform(fast.key)),
        smart = smart.copy(key = transform(smart.key)), image = image.copy(key = transform(image.key))
    )

    private fun encrypt(value: String): String {
        if (value.isBlank() || value.startsWith(SECRET_PREFIX) || !Platform.isWindows()) return value
        return SECRET_PREFIX + Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(value.toByteArray(), com.sun.jna.platform.win32.WinCrypt.CRYPTPROTECT_UI_FORBIDDEN))
    }

    private fun decrypt(value: String): String {
        if (!value.startsWith(SECRET_PREFIX)) return value
        require(Platform.isWindows()) { "Защищённые ключи можно открыть только в исходном профиле Windows." }
        return Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(value.removePrefix(SECRET_PREFIX)),
            com.sun.jna.platform.win32.WinCrypt.CRYPTPROTECT_UI_FORBIDDEN).decodeToString()
    }

    companion object {
        private const val SECRET_PREFIX = "dpapi:v1:"
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

        fun defaultDirectory(): Path = Path.of(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "TypographyBotData"
        )

        fun write(path: Path, text: String) = write(path, text.toByteArray(Charsets.UTF_8))

        fun write(path: Path, bytes: ByteArray) {
            Files.createDirectories(path.parent)
            val temporary = Files.createTempFile(path.parent, "typography-", ".tmp")
            try {
                Files.write(temporary, bytes)
                repeat(4) { attempt ->
                    try {
                        try {
                            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (_: AtomicMoveNotSupportedException) {
                            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
                        }
                        return
                    } catch (error: FileSystemException) {
                        if (attempt == 3) throw error
                        Thread.sleep(25L + attempt * 10)
                    }
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}
