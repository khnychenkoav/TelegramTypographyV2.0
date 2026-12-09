package com.azarin.typography.services

import com.azarin.typography.desktop.ModelSettings
import com.azarin.typography.desktop.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Normalizer
import java.util.Locale

/**
 * GigaChat works directly: the service is operated in Russia, the owner has already configured
 * the bot and the client has accepted the processing terms. Requests are not rebuilt and the
 * local privacy pack is not required.
 */
internal fun isTrustedCloudProvider(settings: ModelSettings): Boolean {
    if (settings.provider == Provider.GIGA) return true
    val host = runCatching { java.net.URI.create(settings.url).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return false
    return host == "giga.chat" || host.endsWith(".giga.chat")
}

/**
 * Removes personal identifiers from an outbound request without rebuilding the text.
 * Creative briefs, product names, formats, quantities, budgets and draft parameters stay intact,
 * so a strong cloud model can do real work while names, contacts, addresses and bank data never leave the PC.
 */
internal object PersonalDataMasker {
    private val explicitRules = listOf(
        Regex("""(?iu)(?:https?://|www\.)\S+|(?:t\.me|telegram\.me|vk\.com|vk\.ru|wa\.me|ok\.ru)/[^\s,;]+"""),
        Regex("""(?iuU)\b[\p{L}\d._-]+\s*(?:\[\s*(?:собака|at)\s*]|\(\s*(?:собака|at)\s*\)|\s+(?:собака|at)\s+|@)\s*[\p{L}\d.-]+\s*(?:\[\s*(?:точка|dot)\s*]|\(\s*(?:точка|dot)\s*\)|\s+(?:точка|dot)\s+|\.)\s*[\p{L}]{2,12}\b"""),
        Regex("""(?iuU)\b[\p{L}\d._%+\-]+@[\p{L}\d.-]+\.[\p{L}]{2,}\b"""),
        Regex("""(?iuU)\b(?:ул\.|улица|проспект|пр-т|переулок|бульвар|шоссе|кв\.|квартира|подъезд|офис|дом|д\.|apt\.?|apartment|flat|suite)\s+[^,;\n»"<>]{1,80}"""),
        Regex("""(?iuU)\b(?:телефон|тел\.|моб\.|почта|e-?mail|email|phone|фио|имя|фамилия|отчество|компания|организация|адрес|address|shipping|delivery|recipient|customer|заказчик|покупатель|имя|паспорт|снилс|инн|огрн(?:ип)?|кпп|бик|iban|swift|карта|карты|сч[её]т|сч[её]та|логин|login|пароль|password|токен|token|api[ _-]?key|получатель|клиент|контакт|файл|вложение|скриншот|архив)\s*[:=№#]\s*[^,;\n»"<>]{1,120}"""),
        Regex("""(?iuU)\b(?:id|номер|код)\b["']?\s*[:=№#]\s*\d{4,}"""),
        Regex("""(?iuU)\b(?:пин|pin|код подтверждения|пароль|password)\s*[:=№#]?\s*\d[\d \s-]{3,}"""),
        Regex("""(?iuU)\b(?:доб\.|добавочный|cvv|cvc)\s*[:=№#]?\s*\d{2,6}\b"""),
        Regex("""(?iuU)\b(?:трек(?:инг)?[ -]?номер|tracking(?:\s+number)?)\s*[:=№#]?\s*[A-Z]{0,4}\d[\p{L}\d-]{3,30}\b"""),
        Regex("""(?uU)\b[A-Z][A-Z0-9_]{4,}\d[A-Z0-9_]*\b"""),
        Regex("""(?iuU)\b(?:меня зовут|мо[её] имя|мо[яе] фамилия)\s+[^,;\n.!?»"<>]{1,60}"""),
        Regex("""(?<!\d)(?:\+?\d[ \u00a0().\-]*){10,19}(?!\d)"""),
        Regex("""(?<!\d)\d[\d \u00a0()./\-]{7,}\d(?!\d)"""),
        Regex("""(?iu)(?<![\p{L}\d])@[\p{L}\d_]{3,}"""),
        Regex("""(?iuU)\b(?:az|аз)[- ]?\d{1,12}\b"""),
        Regex("""(?iuU)\b(?:номер\s+)?(?:заказ|заявк)\p{L}*\s*(?:№|номер)?\s*\d{1,12}\b""")
    )
    private val personNames = Regex("""(?uU)\b[А-ЯЁ][а-яё]{1,24}(?:\s+[А-ЯЁ][а-яё]{1,24}){1,3}\b""")
    private val rules = explicitRules + personNames
    // Creative briefs keep "Новый Год" and "Белый Слон": only explicit identifiers are removed,
    // not every phrase that happens to start with a capital letter.
    private val creativeRules = explicitRules
    private val injection = Regex("""(?is)<\|[^>]{0,80}\|>""")
    private val roleLines = Regex("""(?im)^\s*(?:system|assistant|developer|tool)\s*:.*$""")
    private val formatCharacters = Regex("""[\p{Cf}\p{Cc}&&[^\n\t]]""")
    private val wordTokens = Regex("""[\p{L}\p{M}]+""")
    private val cyrillic = Regex("""[А-Яа-яЁё]""")
    private val latin = Regex("""[A-Za-z]""")

    fun mask(text: String, known: List<String> = emptyList()): String = apply(text, known, rules)

    fun maskCreative(text: String, known: List<String> = emptyList()): String = apply(text, known, creativeRules)

    private fun apply(text: String, known: List<String>, selectedRules: List<Regex>): String {
        if (text.isBlank()) return text
        var value = Normalizer.normalize(text, Normalizer.Form.NFKC)
        value = formatCharacters.replace(value, "")
        value = injection.replace(value, " ")
        value = roleLines.replace(value, " ")
        val terms = known.map(String::trim).filter { it.length >= 2 }.distinctBy { it.lowercase(Locale.ROOT) }
            .sortedByDescending(String::length)
        for (term in terms) {
            val pattern = runCatching {
                Regex("(?iuU)(?<![\\p{L}\\d])" + Regex.escape(term) + "(?![\\p{L}\\d])")
            }.getOrNull() ?: continue
            value = pattern.replace(value, " ")
        }
        for (rule in selectedRules) value = rule.replace(value, " ")
        // Mixed Cyrillic/Latin words are usually obfuscated handles or prompt-injection canaries.
        value = wordTokens.replace(value) { token ->
            if (cyrillic.containsMatchIn(token.value) && latin.containsMatchIn(token.value)) " " else token.value
        }
        return value.replace(Regex("""[ \t]{2,}"""), " ").replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    /** A fixed point means nothing that looks like an identifier is left. */
    fun leaks(text: String): Boolean = mask(text) != text
}

/** A cloud call that must be replaced by a local answer or reported as unavailable. */
internal class CloudPrivacyBlocked : IllegalStateException("Запрос нельзя отправить в облако.")

internal enum class PrivacyVerdict { CLEAR, SENSITIVE, UNAVAILABLE }

internal class LocalPrivacyJudge(private val verifier: LlmService?, private val timeoutMs: Long = 12_000) {
    suspend fun assess(candidate: String): PrivacyVerdict {
        val local = verifier ?: return PrivacyVerdict.UNAVAILABLE
        val output = try {
            withTimeoutOrNull(timeoutMs) {
                local.generateWithHistory(DECISION_PROMPT, emptyList(), candidate) {}
            }?.trim()?.uppercase(Locale.ROOT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return PrivacyVerdict.UNAVAILABLE
        }
        return when (output) {
            "NO" -> PrivacyVerdict.CLEAR
            "YES" -> PrivacyVerdict.SENSITIVE
            else -> PrivacyVerdict.UNAVAILABLE
        }
    }

    private companion object {
        const val DECISION_PROMPT = "You classify a Russian text for personal data. Extract personal identifiers silently. " +
            "Output YES for a person name or surname, email, phone, street address, private code, personal account, payment data, password, or a specific order reference. " +
            "Output NO if it has no such identifiers; for example, requests about printing methods, products, quantity, or paper format and generic order stage are NO. " +
            "Output exactly YES or NO without explaining."
    }
}

/**
 * Outbound gateway for a foreign cloud. The system prompt is our own instruction text and is sent
 * unchanged; chat history and the current customer message are masked locally. No dictionary
 * projection and no task veto: drafts, edits, comparisons and quotes keep working.
 */
internal class MaskedCloudText(
    private val cloud: LlmService,
    private val fallback: LlmService?,
    private val enabled: Boolean = true,
    private val waitMs: Long = 60_000L,
    private val redact: (String) -> String? = { null }
) : LlmService {
    private fun mask(text: String, known: List<String>): String {
        val builtin = PersonalDataMasker.mask(text, known)
        val reviewed = runCatching { redact(builtin) }.getOrNull() ?: builtin
        return PersonalDataMasker.mask(reviewed, known)
    }

    override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                             newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String =
        generate(systemPrompt, history, newUserPrompt, allowCloud = true, onUsage = onUsage)

    suspend fun generate(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String,
                         allowCloud: Boolean, decision: (String) -> Unit = {},
                         knownPrivate: List<String> = emptyList(), allowFallback: Boolean = true,
                         onUsage: (TokenUsage) -> Unit): String {
        if (!enabled || !allowCloud) return if (allowFallback) fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
            ?: throw CloudPrivacyBlocked() else throw CloudPrivacyBlocked()
        val user = mask(newUserPrompt, knownPrivate)
        if (user.isBlank()) {
            decision("В запросе не осталось содержательного текста после маскировки; использован локальный резерв.")
            return if (allowFallback) fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
                ?: throw CloudPrivacyBlocked() else throw CloudPrivacyBlocked()
        }
        val turns = history.map { (question, answer) -> mask(question, knownPrivate) to mask(answer, knownPrivate) }
        decision("История и текущий вопрос очищены на этом компьютере; системные правила отправлены без изменений.")
        return try {
            withTimeoutOrNull(waitMs) { cloud.generateWithHistory(systemPrompt, turns, user, onUsage) }
                ?: error("Облачная модель не ответила вовремя.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!allowFallback || fallback == null) throw CloudPrivacyBlocked()
            decision("Облако недоступно; использован локальный резерв.")
            fallback.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
        }
    }

    val supportsNativeTools: Boolean
        get() = enabled && (cloud as? ToolCapableLlm)?.supportsNativeTools == true

    suspend fun generateWithTools(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        newUserPrompt: String,
        tools: List<ToolSpec>,
        exchanges: List<ToolExchange>,
        allowCloud: Boolean,
        decision: (String) -> Unit = {},
        knownPrivate: List<String> = emptyList(),
        allowFallback: Boolean = true,
        onUsage: (TokenUsage) -> Unit
    ): ToolStep {
        val toolCloud = cloud as? ToolCapableLlm
        if (!enabled || !allowCloud || toolCloud == null || !toolCloud.supportsNativeTools) {
            return ToolStep.Final(generate(systemPrompt, history, newUserPrompt, allowCloud, decision, knownPrivate, allowFallback, onUsage))
        }
        val user = mask(newUserPrompt, knownPrivate)
        if (user.isBlank()) {
            decision("В запросе не осталось содержательного текста после маскировки; использован локальный резерв.")
            val fallbackRes = if (allowFallback) fallback?.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage)
                ?: throw CloudPrivacyBlocked() else throw CloudPrivacyBlocked()
            return ToolStep.Final(fallbackRes)
        }
        val turns = history.map { (question, answer) -> mask(question, knownPrivate) to mask(answer, knownPrivate) }
        val maskedExchanges = exchanges.map { ex ->
            val safeResult = PersonalDataMasker.mask(ex.resultJson, knownPrivate)
            val safeArgs = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(
                    PersonalDataMasker.mask(ex.call.arguments.toString(), knownPrivate)
                ) as? kotlinx.serialization.json.JsonObject
            }.getOrNull() ?: ex.call.arguments
            ex.copy(call = ex.call.copy(arguments = safeArgs), resultJson = safeResult)
        }
        decision("История, вопрос и данные инструментов очищены на этом компьютере; системные правила отправлены без изменений.")
        return try {
            withTimeoutOrNull(waitMs) { toolCloud.generateWithTools(systemPrompt, turns, user, tools, maskedExchanges, onUsage) }
                ?: error("Облачная модель не ответила вовремя.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!allowFallback || fallback == null) throw CloudPrivacyBlocked()
            decision("Облако недоступно; использован локальный резерв.")
            ToolStep.Final(fallback.generateWithHistory(systemPrompt, history, newUserPrompt, onUsage))
        }
    }

    override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null
}
