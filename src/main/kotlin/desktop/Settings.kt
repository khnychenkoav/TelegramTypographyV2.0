package org.example.desktop

import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

@Serializable
enum class Provider(val label: String) {
    OFF("Выключена"), OLLAMA("Ollama"), LLAMA_CPP("llama.cpp / LM Studio"),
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
data class ModelSettings(
    val provider: Provider = Provider.OFF,
    val url: String = "",
    val model: String = "",
    val key: String = "",
    val scope: String = "GIGACHAT_API_PERS",
    val certificate: String = "",
    val timeoutSeconds: Int = 0
) {
    fun validate() {
        if (provider == Provider.OFF) return
        require(timeoutSeconds == 0 || timeoutSeconds in 3..300) { "Тайм-аут модели задаётся от 3 до 300 секунд." }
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
    val starterPackVersion: Int = STARTER_PACK_VERSION
) {
    fun validate() {
        require(shop.isNotBlank() && shop.length <= 100) { "Введите название типографии (до 100 символов)." }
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
        require(image.provider in imageProviders) { "Выберите провайдера изображений." }
        faqs.forEach {
            require(it.triggers.isNotEmpty() && it.triggers.all(String::isNotBlank) && it.answer.length in 1..3500) {
                "Для каждого автоответа нужны фразы и ответ до 3500 символов."
            }
        }
        require(flows.size <= 120) { "Можно добавить до 120 сценариев." }
        require(flows.map { it.id }.distinct().size == flows.size) { "Сценарии должны иметь разные идентификаторы." }
        flows.forEach(OrderFlow::validate)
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
        if (!config.exists()) return AppSettings()
        val document = json.parseToJsonElement(config.readText()).jsonObject
        val original = json.decodeFromString<AppSettings>(document.toString())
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

    fun writeSettings(settings: AppSettings) = write(config, json.encodeToString(settings))

    companion object {
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

        fun defaultDirectory(): Path = Path.of(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "TypographyBotData"
        )

        fun write(path: Path, text: String) {
            Files.createDirectories(path.parent)
            val temporary = Files.createTempFile(path.parent, "typography-", ".tmp")
            try {
                temporary.writeText(text)
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}
