package com.azarin.typography.desktop

import kotlin.test.*

class BundledAiTest {
    @Test
    fun onlyLocalClientModelsSurviveCloudPolicy() {
        for (provider in listOf(Provider.GIGA, Provider.OPENAI, Provider.OPENROUTER, Provider.DEEPSEEK)) {
            assertEquals(Provider.OFF, clientModel(ModelSettings(provider, "https://provider.test/v1", "demo")).provider)
            assertEquals(Provider.OFF, clientModel(ModelSettings(provider, "http://127.0.0.1:8080/v1", "demo")).provider)
        }
        for (url in listOf("https://127.0.0.1.provider.test/v1", "http://127.0.0.1@provider.test/v1",
            "http://127.0.0.1/v1?redirect=example")) {
            assertEquals(Provider.OFF, clientModel(ModelSettings(Provider.COMPATIBLE, url, "demo")).provider)
        }
        for (url in listOf("http://127.0.0.1:8080/v1", "http://[::1]:8080/v1", "http://localhost:8080/v1")) {
            val settings = ModelSettings(Provider.LLAMA_CPP, url, "demo")
            assertEquals(settings, clientModel(settings))
        }
        for (profile in LocalAiProfile.entries) assertEquals(profile.settings(), clientModel(profile.settings()))
    }

    @Test
    fun cpuAndCudaUseTheSameLightweightWeights() {
        assertEquals(LocalAiProfile.CPU.weights, LocalAiProfile.CUDA.weights)
        assertEquals(0, LocalAiProfile.CPU.layers)
        assertTrue(LocalAiProfile.CUDA.layers > 0)
        assertTrue(LocalAiProfile.CUDA.cpuFallback)
        assertFalse(LocalAiProfile.MOE.cpuFallback)
        assertFailsWith<IllegalArgumentException> { ModelSettings(Provider.BUNDLED, model = "missing").validate() }
    }
}
