package com.azarin.typography.services

import com.azarin.typography.desktop.ModelSettings
import com.azarin.typography.desktop.Provider
import com.azarin.typography.desktop.clientModel
import java.net.URI

enum class ModelRole { FAST, SMART }

class ModelRouter(
    fast: ModelSettings, smart: ModelSettings, image: ModelSettings = ModelSettings(),
    private val allowCloudText: Boolean = false, localFallback: ModelSettings? = null,
    private val redactPrivate: (String) -> String? = { null },
    private val onAttempt: (String, ModelAttempt) -> Unit = { _, _ -> },
    fastOverride: LlmService? = null,
    smartOverride: LlmService? = null
) {
    private val fallback = localFallback?.takeIf {
        it.builtIn && it.provider == Provider.LLAMA_CPP && clientModel(it) == it
    }?.let { HttpModelService(it) { event -> onAttempt("Локальная резервная модель", event) } }

    private fun https(settings: ModelSettings) =
        runCatching { URI.create(settings.url).scheme == "https" }.getOrDefault(false)

    private fun text(settings: ModelSettings, label: String): LlmService? {
        if (settings.provider in setOf(Provider.OFF, Provider.BUNDLED)) return null
        if (clientModel(settings) == settings) return HttpModelService(settings) { event -> onAttempt(label, event) }
        // A Russian provider receives the full conversation, price list and drafts directly.
        if (isTrustedCloudProvider(settings) && https(settings))
            return HttpModelService(settings) { event -> onAttempt(label, event) }
        if (!allowCloudText || !https(settings)) return fallback
        return MaskedCloudText(HttpModelService(settings) { event -> onAttempt(label, event) }, fallback, true,
            waitMs = settings.timeoutSeconds.takeIf { it > 0 }?.times(1_000L)?.plus(30_000L) ?: 150_000L,
            redact = redactPrivate)
    }

    private val fastService = fastOverride ?: text(fast, "Быстрая модель")
    private val smartService = smartOverride ?: text(smart, "Экспертная модель")
    val imageService: LlmService? = when {
        image.provider in setOf(Provider.OFF, Provider.BUNDLED) -> null
        clientModel(image) == image -> HttpModelService(image) { event -> onAttempt("Изображения", event) }
        isTrustedCloudProvider(image) && https(image) ->
            RedactingCloudImage(HttpModelService(image) { event -> onAttempt("Изображения", event) }, redact = { null })
        allowCloudText && https(image) ->
            RedactingCloudImage(HttpModelService(image) { event -> onAttempt("Изображения", event) }, redactPrivate)
        else -> null
    }

    fun select(role: ModelRole): Pair<ModelRole, LlmService>? = when (role) {
        ModelRole.FAST -> fastService?.let { ModelRole.FAST to it } ?: smartService?.let { ModelRole.SMART to it }
        ModelRole.SMART -> smartService?.let { ModelRole.SMART to it } ?: fastService?.let { ModelRole.FAST to it }
    }
}
