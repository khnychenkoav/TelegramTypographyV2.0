package com.azarin.typography.desktop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class PrivacyAssetDownloaderTest {
    private val bytes = ByteArray(4096) { (it % 233).toByte() }
    private val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun interruptedResponseIsResumedAndTheCompletedAssetIsVerified() {
        val seen = CopyOnWriteArrayList<String>()
        val count = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/asset") { request ->
            val start = request.requestHeaders.getFirst("Range") ?: "(none)"
            seen += start
            if (count.getAndIncrement() == 0) {
                request.responseHeaders.set("Connection", "close")
                request.sendResponseHeaders(200, bytes.size.toLong())
                runCatching { request.responseBody.use { it.write(bytes, 0, 1307) } }
                request.close()
            } else {
                request.responseHeaders.set("Content-Range", "bytes 1307-${bytes.lastIndex}/${bytes.size}")
                request.sendResponseHeaders(206, bytes.size.toLong() - 1307)
                request.responseBody.use { it.write(bytes, 1307, bytes.size - 1307) }
            }
        }
        server.start()
        try {
            val part = Files.createTempDirectory("privacy-resume").resolve("model.part")
            val file = PrivacyModelPack.Asset("model", bytes.size.toLong(), sha, "http://127.0.0.1:${server.address.port}/asset")
            assertFailsWith<OperationMessage> { PrivacyAssetDownloader(HttpClient.newHttpClient(), attempts = 1, idleTimeoutMs = 500).fetch(file, part) }
            assertEquals(1307L, Files.size(part))
            PrivacyAssetDownloader(HttpClient.newHttpClient(), attempts = 2, pause = {}).fetch(file, part)
            assertContentEquals(bytes, Files.readAllBytes(part))
            assertEquals(listOf("(none)", "bytes=1307-"), seen)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun ignoresIncorrectRangeAndRestartsWhenTheServerCannotResume() {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/asset") { request ->
            if (calls.getAndIncrement() == 0) {
                request.responseHeaders.set("Content-Range", "bytes 35-${bytes.lastIndex}/${bytes.size}")
                request.sendResponseHeaders(206, bytes.size.toLong() - 35)
                runCatching { request.responseBody.use { it.write(bytes, 35, bytes.size - 35) } }
            } else {
                request.sendResponseHeaders(200, bytes.size.toLong())
                request.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val part = Files.createTempDirectory("privacy-resume").resolve("model.part")
            Files.write(part, bytes.copyOf(33))
            val file = PrivacyModelPack.Asset("model", bytes.size.toLong(), sha, "http://127.0.0.1:${server.address.port}/asset")
            assertFailsWith<OperationMessage> { PrivacyAssetDownloader(HttpClient.newHttpClient(), attempts = 1, idleTimeoutMs = 500).fetch(file, part) }
            assertEquals(33L, Files.size(part))
            PrivacyAssetDownloader(HttpClient.newHttpClient(), attempts = 1, idleTimeoutMs = 500).fetch(file, part)
            assertContentEquals(bytes, Files.readAllBytes(part))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun refusesChecksumMismatchAndDoesNotKeepBadCompleteFile() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/asset") { request ->
            request.sendResponseHeaders(200, bytes.size.toLong())
            request.responseBody.use { it.write(ByteArray(bytes.size)) }
        }
        server.start()
        try {
            val part = Files.createTempDirectory("privacy-resume").resolve("model.part")
            val file = PrivacyModelPack.Asset("model", bytes.size.toLong(), sha, "http://127.0.0.1:${server.address.port}/asset")
            assertFailsWith<OperationMessage> { PrivacyAssetDownloader(HttpClient.newHttpClient(), attempts = 1, idleTimeoutMs = 500).fetch(file, part) }
            assertFalse(Files.exists(part))
        } finally {
            server.stop(0)
        }
    }
}
