package org.example.services

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import org.example.desktop.ModelSettings
import org.example.desktop.Provider
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.UUID
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class HttpModelService(private val settings: ModelSettings) : LlmService {
    private val giga = settings.provider == Provider.GIGA
    private val base = settings.url.trimEnd('/')
    private var accessToken = ""
    private var expiresAt = 0L
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).apply {
        if (giga && settings.certificate.isNotBlank()) {
            val certs = Files.newInputStream(Path.of(settings.certificate)).use {
                CertificateFactory.getInstance("X.509").generateCertificates(it)
            }
            require(certs.isNotEmpty()) { "Файл не содержит сертификатов." }
            val defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(null as KeyStore?)
            }.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.asList() }
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                (defaults + certs).forEachIndexed { index, cert -> setCertificateEntry("ca-$index", cert) }
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            sslContext(SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) })
        }
    }.build()

    override suspend fun generateWithHistory(
        systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String
    ): String = runInterruptible(Dispatchers.IO) {
        val messages = listOf("system" to systemPrompt) +
            history.flatMap { listOf("user" to it.first, "assistant" to it.second) } + ("user" to newUserPrompt)
        complete(messages)
    }

    override suspend fun generateImage(prompt: String): ByteArray? {
        return runInterruptible(Dispatchers.IO) {
            if (!giga) return@runInterruptible generateCompatibleImage(prompt)
            val content = complete(listOf("user" to "Нарисуй: $prompt"), image = true)
            val id = Regex("<img[^>]+src=\"([A-Za-z0-9_-]+)\"").find(content)?.groupValues?.get(1)
                ?: return@runInterruptible null
            val request = request("$base/files/$id/content", bearer(), 60).GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            checkStatus(response.statusCode())
            response.body()
        }
    }

    private fun generateCompatibleImage(prompt: String): ByteArray {
        val payload = buildJsonObject { put("model", settings.model); put("prompt", prompt); put("n", 1) }
        val call = request("$base/images/generations", settings.key, 180).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build()
        val image = sendJson(call)["data"]?.jsonArray?.firstOrNull()?.jsonObject?.get("b64_json")?.jsonPrimitive?.contentOrNull
        require(image != null && image.length <= 18_000_000) {
            "Сервис изображений должен вернуть изображение в поле b64_json."
        }
        return Base64.getDecoder().decode(image)
    }

    private fun complete(messages: List<Pair<String, String>>, image: Boolean = false): String {
        val payload = buildJsonObject {
            put("model", settings.model)
            put("stream", false)
            if (image) put("function_call", "auto")
            putJsonArray("messages") {
                messages.forEach { (role, message) ->
                    add(buildJsonObject { put("role", role); put("content", message) })
                }
            }
        }
        val request = request("$base/chat/completions", bearer(), if (image) 150 else 60)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build()
        val content = sendJson(request)["choices"]?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
        return content?.trim()?.takeIf(String::isNotEmpty) ?: error("Модель вернула пустой ответ.")
    }

    @Synchronized
    private fun bearer(): String {
        if (!giga) return settings.key
        if (System.currentTimeMillis() + 30_000 >= expiresAt) {
            val auth = HttpRequest.newBuilder(URI.create("https://ngw.devices.sberbank.ru:9443/api/v2/oauth"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic ${settings.key}")
                .header("RqUID", UUID.randomUUID().toString())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("scope=${settings.scope}")).build()
            val token = sendJson(auth)
            accessToken = token.getValue("access_token").jsonPrimitive.content
            expiresAt = token.getValue("expires_at").jsonPrimitive.long
        }
        return accessToken
    }

    private fun request(url: String, token: String, timeout: Long) =
        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeout)).apply {
            if (token.isNotEmpty()) header("Authorization", "Bearer $token")
        }

    private fun sendJson(request: HttpRequest): JsonObject {
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        checkStatus(response.statusCode())
        return Json.parseToJsonElement(response.body()).jsonObject
    }

    private fun checkStatus(code: Int) {
        check(code in 200..299) { "Сервис модели вернул HTTP $code." }
    }
}
