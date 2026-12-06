package com.azarin.typography.bot

import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

internal const val POLL_SECONDS = 8

internal class PollingTransport(
    private val onHealthy: () -> Unit,
    private val failed: (String, Int?, java.io.IOException?) -> Unit = { _, _, _ -> }
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val method = original.url.pathSegments.lastOrNull()
        if (method != "getUpdates") {
            val operation = method?.takeIf { it.matches(Regex("[a-zA-Z]{3,30}")) } ?: "Bot API"
            return try {
                chain.proceed(original).also { response ->
                    if (!response.isSuccessful && operation != "sendChatAction") failed(operation, response.code, null)
                }
            } catch (error: java.io.IOException) {
                if (operation != "sendChatAction") failed(operation, null, error)
                throw error
            }
        }

        val payload = buildJsonObject {
            original.url.queryParameter("offset")?.toLongOrNull()?.let { put("offset", it) }
            put("timeout", POLL_SECONDS)
            putJsonArray("allowed_updates") { add("message"); add("callback_query") }
        }
        // POST prevents an intermediary from replaying a cached response for an old offset.
        val request = original.newBuilder()
            .url(original.url.newBuilder().query(null).build())
            .header("Cache-Control", "no-store")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            chain.withConnectTimeout(POLL_SECONDS, TimeUnit.SECONDS)
                .withReadTimeout(POLL_SECONDS + 12, TimeUnit.SECONDS)
                .proceed(request).also { response ->
                    if (response.isSuccessful) onHealthy() else failed("getUpdates", response.code, null)
                }
        } catch (error: java.io.IOException) {
            failed("getUpdates", null, error)
            throw error
        }
    }
}

internal fun describePollingError(message: String): String = when {
    message.contains("webhook", ignoreCase = true) ->
        "У бота активен вебхук. Остановите прежнюю интеграцию и отключите вебхук перед запуском панели."
    message.startsWith("409") || message.contains("terminated by other getUpdates", ignoreCase = true) ->
        "Telegram сообщает о втором запущенном экземпляре бота (409). Остановите его на другом ПК или сервере."
    message.startsWith("401") || message.startsWith("404") ->
        "Telegram отклонил токен при получении сообщений. Проверьте его во вкладке Telegram."
    message.startsWith("429") -> "Telegram временно ограничил запросы (429). Повторяю подключение автоматически."
    message.contains("Unable to invoke no-args constructor", ignoreCase = true) ->
        "Библиотека Telegram не смогла прочитать обновление. Проверьте версию Windows-сборки."
    message.contains("timed out", ignoreCase = true) || message.contains("timeout", ignoreCase = true) ->
        "Telegram не ответил вовремя. Панель повторяет запрос."
    message.contains("handshake", ignoreCase = true) || message.contains("certificate", ignoreCase = true) ->
        "Сбой защищённого соединения Bot API. Проверьте время Windows, сертификаты и прокси."
    else -> Regex("^([1-5][0-9]{2})(?: |$)").find(message)?.groupValues?.get(1)?.let {
        "Bot API ответил HTTP $it. Панель повторяет запрос."
    } ?: "Панель не смогла прочитать обновления Telegram. Проверьте соединение с Bot API."
}
