package org.example.desktop

import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
    val certificate: String = ""
) {
    fun validate() {
        if (provider == Provider.OFF) return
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

@Serializable
data class AppSettings(
    val token: String = "",
    val operatorChat: Long = 0,
    val shop: String = "Азарин",
    val greeting: String = "Помогу рассчитать стоимость, принять макет или передать вопрос менеджеру.",
    val information: String = "",
    val fileRequirements: String = "",
    val instructions: String = "",
    val fast: ModelSettings = ModelSettings(),
    val smart: ModelSettings = ModelSettings(),
    val faqs: List<Faq> = emptyList(),
    val flows: List<OrderFlow> = emptyList(),
    val originalFaqs: Boolean = true
) {
    fun validate() {
        require(shop.isNotBlank() && shop.length <= 100) { "Введите название типографии (до 100 символов)." }
        require(greeting.length <= 1500 && information.length <= 3500 && fileRequirements.length <= 3500) {
            "Сократите приветствие до 1500, контакты и требования до 3500 символов."
        }
        listOf("Быстрая" to fast, "Экспертная" to smart).forEach { (name, model) ->
            try {
                model.validate()
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("$name модель. ${error.message}")
            }
        }
        faqs.forEach {
            require(it.triggers.isNotEmpty() && it.triggers.all(String::isNotBlank) && it.answer.length in 1..3500) {
                "Для каждого автоответа нужны фразы и ответ до 3500 символов."
            }
        }
        require(flows.size <= 12) { "Можно добавить до 12 сценариев." }
        require(flows.map { it.id }.distinct().size == flows.size) { "Сценарии должны иметь разные идентификаторы." }
        flows.forEach(OrderFlow::validate)
    }

    fun validateTelegram() {
        require(token.matches(Regex("[0-9]+:[A-Za-z0-9_-]+"))) { "Введите токен Telegram от @BotFather." }
    }
}

class AppFiles(val directory: Path) {
    private val config = directory.resolve("settings.json")

    fun readSettings() = if (config.exists()) json.decodeFromString<AppSettings>(config.readText()) else AppSettings()

    fun writeSettings(settings: AppSettings) = write(config, json.encodeToString(settings))

    companion object {
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

        fun defaultDirectory(): Path = Path.of(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "TypographyBot"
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
