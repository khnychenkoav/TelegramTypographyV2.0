package com.azarin.typography.services

/**
 * Image prompts are creative briefs and must reach the image model as written.
 * Only personal identifiers are masked; the motif, style and product wording stay untouched.
 */
internal class RedactingCloudImage(
    private val cloud: LlmService,
    private val redact: (String) -> String? = { null },
    private val fallbackPrompt: String = "Печатный дизайн по описанию клиента, без надписей и чужих логотипов."
) : LlmService {
    override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>,
                                             newUserPrompt: String, onUsage: (TokenUsage) -> Unit): String =
        throw CloudPrivacyBlocked()

    override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? {
        val builtin = PersonalDataMasker.maskCreative(prompt)
        val reviewed = runCatching { redact(builtin) }.getOrNull() ?: builtin
        val safe = PersonalDataMasker.maskCreative(reviewed).takeIf { it.any(Char::isLetter) } ?: fallbackPrompt
        return cloud.generateImage(safe, onUsage)
    }
}
