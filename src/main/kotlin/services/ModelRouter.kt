package com.azarin.typography.services

import com.azarin.typography.desktop.ModelSettings
import com.azarin.typography.desktop.Provider

enum class ModelRole { FAST, SMART }

class ModelRouter(fast: ModelSettings, smart: ModelSettings, image: ModelSettings = ModelSettings(),
                  onAttempt: (String, ModelAttempt) -> Unit = { _, _ -> }) {
    private val fastService = fast.takeUnless { it.provider == Provider.OFF }?.let { HttpModelService(it) { event -> onAttempt("Быстрая модель", event) } }
    private val smartService = smart.takeUnless { it.provider == Provider.OFF }
        ?.let { HttpModelService(it) { event -> onAttempt("Экспертная модель", event) } }
    val imageService = image.takeUnless { it.provider == Provider.OFF }
        ?.let { HttpModelService(it) { event -> onAttempt("Изображения", event) } }

    fun select(role: ModelRole): Pair<ModelRole, LlmService>? = when (role) {
        ModelRole.FAST -> fastService?.let { ModelRole.FAST to it } ?: smartService?.let { ModelRole.SMART to it }
        ModelRole.SMART -> smartService?.let { ModelRole.SMART to it } ?: fastService?.let { ModelRole.FAST to it }
    }
}
