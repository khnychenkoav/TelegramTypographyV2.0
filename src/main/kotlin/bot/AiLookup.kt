package com.azarin.typography.bot

import kotlinx.serialization.json.*
import com.azarin.typography.desktop.ChatArchive
import java.time.Instant

internal data class LookupRequest(val type: String, val query: String, val number: Long?)

internal class AiLookup(private val archive: ChatArchive, private val orders: OrderBook) {
    /** Reuses the same chat-scoped order store as the model's existing lookup tool.
     * An explicit number never falls back to a different order. No history is read here. */
    fun orderForCloud(chat: Long, number: Long?, selected: Long?, namedProduct: Product?): WorkOrder? {
        val owned = orders.clientOrders(chat)
        if (number != null) return owned.firstOrNull { it.number == number }
        if (selected != null && namedProduct == null) return owned.firstOrNull { it.number == selected }
        val candidates = if (namedProduct == null) owned else owned.filter {
            namedProduct.pattern.containsMatchIn(it.productName())
        }
        return candidates.singleOrNull { !it.status.closed } ?: candidates.singleOrNull()
    }

    fun retrieve(chat: Long, input: LookupRequest, currentText: String, since: Long = 0): String = buildJsonObject {
        put("source", input.type)
        when (input.type) {
            "orders" -> {
                val candidates = orders.clientOrders(chat)
                val terms = words(input.query)
                val matches = if (input.number != null) candidates.filter { it.number == input.number }
                    else if (terms.isEmpty()) candidates else candidates.filter { order ->
                        val body = (order.title + " " + (order.confirmedDetails ?: order.brief)).lowercase()
                        terms.any { it in body }
                    }
                putJsonArray("matches") {
                    matches.take(4).forEach { order -> add(buildJsonObject {
                        put("number", order.code)
                        put("status", order.status.label)
                        put("title", redactLookupData(order.productName()))
                        val parameters = order.confirmedDetails ?: order.brief.lineSequence()
                            .filterNot { it.startsWith("Идея:", ignoreCase = true) }.joinToString("\n")
                        put("parameters", redactLookupData(parameters).take(750))
                        order.communicatedEstimate?.let { put("estimated_price_rub", it) }
                        order.artwork?.let { put("artwork_version", redactLookupData(it)) }
                    }) }
                }
                if (matches.isEmpty() && input.number == null) {
                    put("previous_conversation", history(chat, terms, currentText, since))
                }
            }
            "history" -> put("matches", history(chat, words(input.query), currentText, since))
        }
    }.toString()

    private fun history(chat: Long, terms: List<String>, currentText: String, since: Long): JsonArray {
        val entries = archive.read(chat, 1800).first.filter { it.utc >= since }
        val history = if (entries.lastOrNull()?.text == currentText) entries.dropLast(1) else entries
        val selected = if (terms.isEmpty()) history.takeLast(8) else {
            val indexes = history.indices.mapNotNull { index ->
                val body = history[index].text.lowercase()
                val score = terms.count { it in body }
                if (score == 0) null else index to score
            }.sortedWith(compareByDescending<Pair<Int, Int>> { it.second }.thenByDescending { it.first })
                .take(3).flatMap { (index, _) -> listOf(index - 1, index, index + 1) }
                .distinct().filter { it in history.indices }.sorted().takeLast(8)
            indexes.map(history::get)
        }
        return buildJsonArray {
            selected.forEach { message -> add(buildJsonObject {
                put("from", message.author.label)
                put("date", Instant.ofEpochMilli(message.utc).toString())
                put("text", redactLookupData(message.text).take(420))
            }) }
        }
    }

    private fun words(query: String) = Regex("""[\p{L}\d]{3,}""").findAll(query.lowercase())
        .map { it.value }.filterNot { it in common }.map { if (it.length >= 6) it.dropLast(2) else it }
        .distinct().take(6).toList()

    private companion object {
        val common = setOf("заказ", "заказы", "последний", "предыдущий", "прошлый", "ранее", "история", "было", "сделать", "повторить", "такой", "дата", "полная", "переписка")
    }
}

internal fun redactLookupData(value: String) = value
    .replace(Regex("""(?i)\b(?:bot)?\d{6,}:[a-z0-9_-]{20,}|\b(?:sk-|ghp_)[a-z0-9_-]{16,}"""), "[ключ скрыт]")
    .replace(Regex("""[\w.+-]+@[\w.-]+\.[\p{L}]{2,}|\+\d[\d ()-]{7,19}\d"""), "[контакт скрыт]")
