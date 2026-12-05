package org.example.services

import org.example.desktop.ModelSettings
import org.example.desktop.Provider

enum class ModelRole { FAST, SMART }

class ModelRouter(fast: ModelSettings, smart: ModelSettings, image: ModelSettings = ModelSettings()) {
    private val fastService = fast.takeUnless { it.provider == Provider.OFF }?.let(::HttpModelService)
    private val smartService = smart.takeUnless { it.provider == Provider.OFF }?.let(::HttpModelService)
    val imageService = image.takeUnless { it.provider == Provider.OFF }?.let(::HttpModelService)

    fun select(role: ModelRole): Pair<ModelRole, LlmService>? = when (role) {
        ModelRole.FAST -> fastService?.let { ModelRole.FAST to it } ?: smartService?.let { ModelRole.SMART to it }
        ModelRole.SMART -> smartService?.let { ModelRole.SMART to it } ?: fastService?.let { ModelRole.FAST to it }
    }
}
