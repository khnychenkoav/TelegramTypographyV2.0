package com.azarin.typography.services

import kotlinx.serialization.json.*

internal object NativeToolsCodec {
    fun buildToolPayload(
        model: String,
        isGiga: Boolean,
        isOpenAiOSeries: Boolean,
        isReasoning: Boolean,
        maxTokens: Int,
        temperature: Double?,
        messages: List<Pair<String, String>>,
        tools: List<ToolSpec>,
        exchanges: List<ToolExchange>
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("stream", false)
        if (isOpenAiOSeries) put("max_completion_tokens", maxTokens)
        else {
            put("max_tokens", maxTokens)
            if (!isReasoning) put("temperature", temperature ?: 0.3)
        }
        if (tools.isNotEmpty()) {
            if (isGiga) {
                put("function_call", "auto")
                putJsonArray("functions") {
                    tools.forEach { t ->
                        add(buildJsonObject {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parameters)
                        })
                    }
                }
            } else {
                put("tool_choice", "auto")
                putJsonArray("tools") {
                    tools.forEach { t ->
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", t.name)
                                put("description", t.description)
                                put("parameters", t.parameters)
                            }
                        })
                    }
                }
            }
        }
        putJsonArray("messages") {
            messages.forEach { (role, content) ->
                add(buildJsonObject { put("role", role); put("content", content) })
            }
            if (isGiga) {
                exchanges.forEach { ex ->
                    add(buildJsonObject {
                        put("role", "assistant")
                        put("content", "")
                        putJsonObject("function_call") {
                            put("name", ex.call.name)
                            put("arguments", ex.call.arguments)
                        }
                    })
                    add(buildJsonObject {
                        put("role", "function")
                        put("name", ex.call.name)
                        put("content", ex.resultJson)
                    })
                }
            } else {
                // Canonical OpenAI format: group parallel tool_calls of the same round into ONE assistant message,
                // followed by all corresponding role="tool" messages.
                val groups = groupByRound(exchanges)
                groups.forEach { group ->
                    add(buildJsonObject {
                        put("role", "assistant")
                        put("content", JsonNull)
                        putJsonArray("tool_calls") {
                            group.forEach { ex ->
                                add(buildJsonObject {
                                    put("id", ex.call.id)
                                    put("type", "function")
                                    putJsonObject("function") {
                                        put("name", ex.call.name)
                                        put("arguments", ex.call.arguments.toString())
                                    }
                                })
                            }
                        }
                    })
                    group.forEach { ex ->
                        add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", ex.call.id)
                            put("content", ex.resultJson)
                        })
                    }
                }
            }
        }
    }

    private fun groupByRound(exchanges: List<ToolExchange>): List<List<ToolExchange>> {
        if (exchanges.isEmpty()) return emptyList()
        val result = mutableListOf<MutableList<ToolExchange>>()
        for (ex in exchanges) {
            val last = result.lastOrNull()
            if (last != null && last.first().round == ex.round) last += ex
            else result += mutableListOf(ex)
        }
        return result
    }

    fun parseToolCalls(messageObj: JsonObject?): List<ToolCall> {
        if (messageObj == null) return emptyList()
        val openAiCalls = (messageObj["tool_calls"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val fn = obj["function"] as? JsonObject ?: return@mapIndexedNotNull null
            val name = fn["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return@mapIndexedNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: "call_$idx"
            val (args, err) = parseArguments(fn["arguments"])
            ToolCall(id, name, args, err)
        }
        if (openAiCalls.isNotEmpty()) return openAiCalls
        val gigaCall = messageObj["function_call"] as? JsonObject ?: return emptyList()
        val name = gigaCall["name"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: return emptyList()
        val id = gigaCall["id"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: "fn_0"
        val (args, err) = parseArguments(gigaCall["arguments"])
        return listOf(ToolCall(id, name, args, err))
    }

    private fun parseArguments(element: JsonElement?): Pair<JsonObject, String?> = when (element) {
        null, JsonNull -> buildJsonObject {} to null
        is JsonObject -> element to null
        is JsonPrimitive -> {
            val raw = element.content.trim()
            if (raw.isEmpty() || raw == "{}") buildJsonObject {} to null
            else runCatching { Json.parseToJsonElement(raw).jsonObject to null }
                .getOrElse { ex -> buildJsonObject {} to "Невалидный JSON в аргументах инструмента: ${ex.message?.take(120) ?: "ошибка разбора"}" }
        }
        else -> buildJsonObject {} to "Аргументы инструмента должны быть JSON-объектом."
    }
}
