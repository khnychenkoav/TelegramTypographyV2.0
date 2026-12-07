package com.azarin.typography.bot

import kotlinx.serialization.Serializable
import com.azarin.typography.desktop.TelegramAttachment

@Serializable
internal data class PendingOrder(
    val text: String,
    val imageId: String? = null,
    val title: String = orderTitle(text),
    val submission: String = java.util.UUID.randomUUID().toString(),
    val estimateRub: String? = null,
    val files: List<TelegramAttachment> = emptyList(),
    val estimateDeliveredAt: Long? = null,
    val contact: String? = null,
    val pickupBranch: String? = null
)

internal fun rubleEstimate(raw: String?): String? = raw?.trim()?.replace(" ", "")?.replace(',', '.')?.toBigDecimalOrNull()
    ?.takeIf { it.signum() > 0 && it <= java.math.BigDecimal("1000000000") && it.scale() in 0..2 }
    ?.stripTrailingZeros()?.toPlainString()?.replace('.', ',')

private val spokenEstimate = Regex(
    """(?iuU)^\h*(?:цена|оценка|ориентировочн(?:ая стоимость|о)|примерно|итого)\h*[:—-]?\h*(\d[\d \u00a0]*(?:[.,]\d{1,2})?)\h*(?:₽|руб(?:\.|лей)?|р\.)\h*[.!]?\h*$"""
)

internal fun managerEstimate(text: String): String? = text.lineSequence().mapNotNull { line ->
    spokenEstimate.matchEntire(line)?.groupValues?.get(1)?.replace('\u00a0', ' ')?.let(::rubleEstimate)
}.singleOrNull()

private fun orderTitle(text: String): String {
    Regex("""(?im)^(?:Изделие|Продукт):\h*(\S[^\r\n]*)""").find(text)?.groupValues?.get(1)?.let { return it.trim().take(100) }
    val lines = text.lineSequence().filter(String::isNotBlank).iterator()
    val heading = if (lines.hasNext()) lines.next() else "Заявка"
    val specific = heading.substringAfter(" · ", "")
    if (specific.isNotBlank()) return specific.take(100)
    return if (lines.hasNext()) lines.next().trimStart('•', ' ', '*', '−', '-').take(100) else heading.take(100)
}

private val email = Regex("[A-Za-z0-9.!#$%&'*+/=?^_{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")
private val telegramHandle = Regex("@[A-Za-z0-9_]{5,32}")
private val phone = Regex("\\+?[0-9][0-9 ()-]{5,24}")
private val contactLink = Regex("(?:https?://)?(?:t\\.me/[A-Za-z][A-Za-z0-9_]{4,31}|wa\\.me/[1-9][0-9]{6,14}|vk\\.com/[A-Za-z0-9_.-]{2,64})/?",
    RegexOption.IGNORE_CASE)

internal fun orderContact(value: String): String? {
    val contact = value.trim().takeIf { it.length in 5..200 && '\n' !in it && '\r' !in it } ?: return null
    if (email.matches(contact) || telegramHandle.matches(contact) || contactLink.matches(contact)) return contact
    return contact.takeIf { phone.matches(it) && it.count(Char::isDigit) in 7..15 }
}

private val nameWords = Regex("[\\p{L}][\\p{L}\\u2019' -]{0,62}[\\p{L}]")
private val nonNames = setOf("admin", "user", "test", "anon", "unknown", "none", "нет", "клиент", "админ", "администратор",
    "да", "ок", "окей", "мем", "хаха", "бумага", "тираж", "аноним", "тест", "пользователь", "никто", "хз", "аватар", "кот", "без имени", "не важно", "неважно")
private val introductions = Regex(
    """(?iu)^\s*(?:(?:нет|на самом деле)[, ]+)?(?:меня зовут|мо[её] имя\s*[:—-]?|(?:пожалуйста,?\s*)?(?:зовите|зови|называйте|называй) меня|обращайтесь ко мне как к)\s+([^.!?,\n]+)(.*)$"""
)

internal fun likelyName(value: String): String? {
    val name = value.trim().replace(Regex("\\s+"), " ")
    val words = name.split(' ')
    return name.takeIf {
        nameWords.matches(it) && words.size in 1..3 && words.all { word -> word.count(Char::isLetter) >= 2 } &&
            (words.size == 1 || words.none { word -> word.lowercase() in nonNames }) &&
            it.lowercase() !in nonNames && it.lowercase().filter(Char::isLetter).toSet().size >= 2 && it.any { char -> char.lowercaseChar() in "аеёиоуыэюяaeiouy" }
    }
}

internal fun introducedName(text: String): String? = introductions.matchEntire(text)?.groupValues?.get(1)?.let(::likelyName)

internal fun isNameOnlyMessage(text: String): Boolean {
    val tail = introductions.matchEntire(text)?.groupValues?.get(2)?.trim(' ', '.', ',', '!', '?') ?: return false
    return tail.isEmpty() || Regex("""(?iu)^(?:пожалуйста,?\s*)?(?:обращайтесь|запомните|подтвердите)(?:\s.*)?$""").matches(tail)
}

internal fun validatedNameReply(text: String, proposed: String?, askedForName: Boolean): String? {
    val candidate = likelyName(proposed.orEmpty()) ?: return null
    if (askedForName && likelyName(text.trim().trimEnd('.', '!')).equals(candidate, ignoreCase = true)) return candidate
    val change = Regex("(?iu)мо[её] имя|меня зовут|зовите меня|зови меня|называйте меня|называй меня")
    val lastName = text.trim().trimEnd('.', '!').endsWith(" $candidate", ignoreCase = true)
    return candidate.takeIf { lastName && change.containsMatchIn(text) }
}
