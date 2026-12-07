package com.azarin.typography.services

import com.azarin.typography.desktop.ModelSettings
import com.azarin.typography.desktop.Provider
import com.azarin.typography.desktop.clientModel
import java.net.URI

enum class ModelRole { FAST, SMART }

class ModelRouter(
    fast: ModelSettings, smart: ModelSettings, image: ModelSettings = ModelSettings(),
    private val allowCloudText: Boolean = false, localFallback: ModelSettings? = null,
    localPrivacyVerifier: ModelSettings? = null,
    private val redactPrivate: (String) -> String? = { null },
    private val hasPrivateSpans: (String) -> Boolean? = { null },
    private val decisionApproves: suspend (String) -> Boolean = { false },
    private val onAttempt: (String, ModelAttempt) -> Unit = { _, _ -> }
) {
    private val fallback = localFallback?.takeIf {
        it.builtIn && it.provider == Provider.LLAMA_CPP && clientModel(it) == it
    }?.let { HttpModelService(it) { event -> onAttempt("Локальная резервная модель", event) } }

    private val judge = LocalPrivacyJudge(localPrivacyVerifier?.takeIf {
        it.builtIn && it.provider == Provider.LLAMA_CPP && it.model == "azarin-compact" &&
            clientModel(it) == it && URI.create(it.url).host == "127.0.0.1"
    }?.let { HttpModelService(it.copy(timeoutSeconds = 12), privacyVerdict = true) })

    private fun text(settings: ModelSettings, label: String): LlmService? {
        if (settings.provider in setOf(Provider.OFF, Provider.BUNDLED)) return null
        if (clientModel(settings) == settings) return HttpModelService(settings) { event -> onAttempt(label, event) }
        if (!allowCloudText || runCatching { URI.create(settings.url).scheme != "https" }.getOrDefault(true)) return fallback
        return ProtectedCloudText(HttpModelService(settings) { event -> onAttempt(label, event) }, fallback, true,
            waitMs = settings.timeoutSeconds.takeIf { it > 0 }?.times(1_000L) ?: 30_000L, judge = judge, redact = redactPrivate, hasSpans = hasPrivateSpans, decisionModel = decisionApproves)
    }

    private val fastService = text(fast, "Быстрая модель")
    private val smartService = text(smart, "Экспертная модель")
    val imageService: LlmService? = when {
        image.provider in setOf(Provider.OFF, Provider.BUNDLED) -> null
        clientModel(image) == image -> HttpModelService(image) { event -> onAttempt("Изображения", event) }
        allowCloudText && runCatching { URI.create(image.url).scheme == "https" }.getOrDefault(false) ->
            ProtectedCloudImage(HttpModelService(image) { event -> onAttempt("Изображения", event) },
                judge, redactPrivate, hasPrivateSpans, decisionApproves)
        else -> null
    }

    internal fun cleanOrderQuestion(text: String, privateTerms: List<String>): String? {
        val precleaned = CloudRequestFilter.prepareForDetection(text, privateTerms) ?: return null
        return runCatching { redactPrivate(precleaned) }.getOrNull()
    }

    fun select(role: ModelRole): Pair<ModelRole, LlmService>? = when (role) {
        ModelRole.FAST -> fastService?.let { ModelRole.FAST to it } ?: smartService?.let { ModelRole.SMART to it }
        ModelRole.SMART -> smartService?.let { ModelRole.SMART to it } ?: fastService?.let { ModelRole.FAST to it }
    }
}
