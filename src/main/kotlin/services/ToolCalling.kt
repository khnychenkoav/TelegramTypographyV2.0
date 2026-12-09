package com.azarin.typography.services

import kotlinx.serialization.json.JsonObject

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val parseError: String? = null
)

data class ToolExchange(
    val call: ToolCall,
    val resultJson: String,
    val round: Int = 0
)

sealed interface ToolStep {
    data class Final(val text: String) : ToolStep
    data class Calls(val calls: List<ToolCall>, val assistantText: String? = null) : ToolStep
}

interface ToolCapableLlm {
    val supportsNativeTools: Boolean

    suspend fun generateWithTools(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        newUserPrompt: String,
        tools: List<ToolSpec>,
        exchanges: List<ToolExchange> = emptyList(),
        onUsage: (TokenUsage) -> Unit = {}
    ): ToolStep
}
