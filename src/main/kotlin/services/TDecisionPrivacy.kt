package com.azarin.typography.services

import com.azarin.typography.desktop.LocalAiNoProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.math.ln

/**
 * One-token decision contract of the pinned T-Decision-1 Q4 checkpoint.
 * The bundled llama process must evaluate a single, uncached microbatch.
 * The score is a veto, not proof of anonymization; other privacy layers are still mandatory.
 */
internal class TDecisionPrivacy(
    serviceUrl: String,
    private val apiKey: String,
    private val minimumClear: Double = 0.98,
    private val timeoutMs: Long = 12_000,
) {
    private val base = runCatching { URI.create(serviceUrl) }.getOrNull()?.takeIf {
        it.scheme == "http" && it.host == "127.0.0.1" && it.port in 1..65535 &&
            it.userInfo == null && it.rawQuery == null && it.rawFragment == null &&
            it.rawPath in setOf("", "/", "/v1", "/v1/")
    }?.let { "http://127.0.0.1:${it.port}" }
    private val client = HttpClient.newBuilder().proxy(LocalAiNoProxy).followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(2)).build()

    suspend fun allows(candidate: String): Boolean {
        if (base == null || apiKey.isBlank() || minimumClear !in 0.98..0.9999 ||
            timeoutMs !in 1..30_000 || candidate.length !in 1..1200) return false
        // Raw chat markers may not appear in the exact outbound JSON. Never let them turn
        // into injected roles when /tokenize is instructed to parse our template delimiters.
        if (candidate.any { it == '<' || it == '>' || it.isISOControl() }) return false
        return try {
            withTimeoutOrNull(timeoutMs) {
                runInterruptible(Dispatchers.IO) { score(candidate) }
            } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private fun score(candidate: String): Boolean {
        val state = buildJsonObject { put("text", candidate) }
        val text = "Decide using the state below. Return only the label of the best option.\n" +
            "State:\n$state\nQuestion:\n$QUESTION\nOptions:\nA: $CLEAR\nB: $SENSITIVE"
        val prompt = "<|im_start|>user\n$text<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
        val tokens = tokenize(prompt)
        if (tokens.isEmpty() || tokens.size > 4096) return false
        if (tokenize(prompt + "A") != tokens + CLEAR_ID || tokenize(prompt + "B") != tokens + SENSITIVE_ID) return false
        val answer = post("/completion", buildJsonObject {
            putJsonArray("prompt") { tokens.forEach { add(it) } }
            put("n_predict", 1)
            put("temperature", 0.0)
            put("cache_prompt", false)
            put("stream", false)
            put("ignore_eos", true)
            put("n_probs", 256)
            put("post_sampling_probs", false)
        })
        val rows = answer["completion_probabilities"]?.jsonArray?.singleOrNull()
            ?.jsonObject?.get("top_logprobs")?.jsonArray ?: return false
        // If a server omits either candidate score, deny instead of treating it as zero or
        // asking for the entire vocabulary (a large second pass with little practical benefit).
        fun logProbability(id: Int) = rows.map { it.jsonObject }.singleOrNull {
            it["id"]?.jsonPrimitive?.intOrNull == id
        }?.get("logprob")?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() && it <= 0.0 }
        val clear = logProbability(CLEAR_ID) ?: return false
        val sensitive = logProbability(SENSITIVE_ID) ?: return false
        return clear - sensitive >= ln(minimumClear / (1.0 - minimumClear))
    }

    private fun tokenize(prompt: String): List<Int> = post("/tokenize", buildJsonObject {
        put("content", prompt)
        put("parse_special", true)
    }).getValue("tokens").jsonArray.map { it.jsonPrimitive.int.also { token -> require(token >= 0) } }

    private fun post(path: String, payload: JsonObject): JsonObject {
        val request = HttpRequest.newBuilder(URI.create(requireNotNull(base) + path))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream()).let { response ->
            response.body().use { body ->
                require(response.statusCode() == 200)
                val bytes = body.readNBytes(131_073)
                require(bytes.size <= 131_072)
                Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
            }
        }
    }

    private companion object {
        const val CLEAR_ID = 32
        const val SENSITIVE_ID = 33
        const val QUESTION = "Содержит ли текст персональные сведения или идентификаторы: имя, фамилию, контакты, адрес, персональный аккаунт, банковские данные или код конкретного заказа? Сами по себе стадия заказа, параметры печати, формат и тираж не являются идентификаторами."
        const val CLEAR = "Не содержит личных идентификаторов"
        const val SENSITIVE = "Содержит личные идентификаторы или недостаточно уверенности, чтобы разрешить отправку"
    }
}
