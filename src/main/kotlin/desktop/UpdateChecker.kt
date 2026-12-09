package com.azarin.typography.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal data class ReleaseUpdate(
    val latestVersion: String,
    val currentVersion: String,
    val hasUpdate: Boolean,
    val releaseUrl: String,
    val notes: String
)

internal object UpdateChecker {
    private const val RELEASES_API = "https://api.github.com/repos/khnychenkoav/TelegramTypographyV2.0/releases/latest"

    fun check(currentVersion: String = BuildInfo.version, apiUrl: String = RELEASES_API): ReleaseUpdate {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
        val req = HttpRequest.newBuilder(URI.create(apiUrl))
            .timeout(Duration.ofSeconds(12))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TypographyBot/$currentVersion")
            .GET().build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) error("GitHub вернул HTTP ${resp.statusCode()}.")
        val obj = Json.parseToJsonElement(resp.body()).jsonObject
        val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.removePrefix("v")?.trim()
            ?: error("Не удалось прочитать версию релиза.")
        val url = obj["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val body = obj["body"]?.jsonPrimitive?.contentOrNull.orEmpty().take(1200)
        return ReleaseUpdate(tag, currentVersion, isNewer(tag, currentVersion), url, body)
    }

    internal fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }
}
