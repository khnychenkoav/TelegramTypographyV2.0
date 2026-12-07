package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

internal class PrivacyModelPack(dataDirectory: Path) {
    val directory: Path = dataDirectory.resolve("privacy-models-v1")
    val decisionWeights: Path get() = directory.resolve("T-Decision-1-0.8B-Q4_K_M.gguf")

    @Serializable
    internal data class Asset(val file: String, val bytes: Long, val sha256: String, val url: String)

    // The safe policy is never inferred from user-editable settings or a server-supplied manifest.
    private val catalog by lazy {
        val raw = requireNotNull(javaClass.getResourceAsStream("/privacy-model-pack.json")).use {
            it.reader(Charsets.UTF_8).readText()
        }
        Json.decodeFromString<List<Asset>>(raw).also { list ->
            require(list.size == 4 && list.map { it.file }.toSet().size == list.size)
            require(list.all { it.file.matches(Regex("[A-Za-z0-9._-]+")) && it.bytes in 1..1_100_000_000L &&
                it.sha256.matches(Regex("[a-f0-9]{64}")) && URI(it.url).host == "huggingface.co" &&
                URI(it.url).scheme == "https" })
        }
    }

    /** Quick UI hint only. The runner must call verified() before any model is loaded. */
    fun hasFiles() = catalog.all { runCatching { Files.size(directory.resolve(it.file)) == it.bytes }.getOrDefault(false) }

    fun verified(): Boolean = catalog.all(::isValid)

    @Synchronized
    fun download() {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL).build()
        Files.createDirectories(directory)
        val downloader = PrivacyAssetDownloader(client)
        for (asset in catalog) {
            if (isValid(asset)) continue
            val partial = directory.resolve(".${asset.file}.download.part")
            downloader.fetch(asset, partial)
            promote(partial, directory.resolve(asset.file))
        }
    }

    @Synchronized
    fun importZip(zip: Path) {
        ZipFile(zip.toFile()).use { archive ->
            install { asset ->
                val entries = archive.entries().asSequence().filter { it.name == asset.file }.toList()
                val entry = entries.singleOrNull()?.takeIf { !it.isDirectory && it.size == asset.bytes }
                    ?: throw OperationMessage("Архив не содержит подходящий файл: ${asset.file}.")
                archive.getInputStream(entry)
            }
        }
    }

    private fun isValid(asset: Asset): Boolean = runCatching {
        val destination = directory.resolve(asset.file)
        Files.isRegularFile(destination) && Files.size(destination) == asset.bytes &&
            privacyDigest(destination) == asset.sha256
    }.getOrDefault(false)

    private fun install(source: (Asset) -> InputStream) {
        Files.createDirectories(directory)
        for (asset in catalog) {
            if (isValid(asset)) continue
            val destination = directory.resolve(asset.file)
            val temporary = Files.createTempFile(directory, ".privacy-", ".part")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                source(asset).use { input ->
                    Files.newOutputStream(temporary).use { output ->
                        val bytes = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(bytes)
                            if (count < 0) break
                            written += count
                            if (written > asset.bytes) throw OperationMessage("Неверный размер файла: ${asset.file}.")
                            digest.update(bytes, 0, count)
                            output.write(bytes, 0, count)
                        }
                    }
                }
                if (written != asset.bytes || HexFormat.of().formatHex(digest.digest()) != asset.sha256)
                    throw OperationMessage("Файл пакета не прошёл проверку SHA-256: ${asset.file}.")
                promote(temporary, destination)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    private fun promote(partial: Path, destination: Path) {
        try {
            Files.move(partial, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(partial, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Transfers the exact pinned bytes, reusing only observed partial data. */
internal class PrivacyAssetDownloader(
    private val client: HttpClient,
    private val attempts: Int = 6,
    private val idleTimeoutMs: Long = 30_000,
    private val pause: (Int) -> Unit = { Thread.sleep((250L * it).coerceAtMost(1500)) }
) {
    fun fetch(asset: PrivacyModelPack.Asset, partial: Path) {
        val uri = URI.create(asset.url)
        require(uri.scheme == "https" || uri.scheme == "http" && uri.host == "127.0.0.1")
        if (Files.isSymbolicLink(partial)) throw IOException("Partial asset must not be a symbolic link")
        var lastFailure: IOException? = null
        for (attempt in 1..attempts) {
            val offset = if (Files.exists(partial)) Files.size(partial) else 0L
            if (offset >= asset.bytes) {
                if (offset == asset.bytes && privacyDigest(partial) == asset.sha256) return
                Files.deleteIfExists(partial)
            }
            try {
                fetchAvailable(asset, partial, uri)
                if (Files.size(partial) == asset.bytes) {
                    if (privacyDigest(partial) == asset.sha256) return
                    Files.deleteIfExists(partial)
                    throw IOException("SHA-256 mismatch")
                }
                lastFailure = IOException("The server ended the range early.")
            } catch (error: IOException) {
                if (Thread.currentThread().isInterrupted) throw error
                lastFailure = error
            }
            if (attempt < attempts) pause(attempt)
        }
        throw OperationMessage("Не удалось докачать файл ${asset.file}. Повторите попытку или установите ZIP.").also {
            lastFailure?.let(it::initCause)
        }
    }

    private fun fetchAvailable(asset: PrivacyModelPack.Asset, partial: Path, uri: URI) {
        val before = if (Files.exists(partial)) Files.size(partial) else 0L
        val query = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(10))
            .header("Accept-Encoding", "identity").header("Cache-Control", "no-cache")
        if (before > 0) query.header("Range", "bytes=$before-")
        val response = client.send(query.GET().build(), HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            if (response.uri().scheme != uri.scheme || response.uri().userInfo != null ||
                (uri.scheme == "http" && response.uri().host != "127.0.0.1") ||
                response.headers().firstValue("Content-Encoding").orElse("identity").lowercase() != "identity")
                throw IOException("Unexpected asset response")
            val append: Boolean
            val span: Long
            when (response.statusCode()) {
                200 -> { append = false; span = asset.bytes }
                206 -> {
                    val range = CONTENT_RANGE.matchEntire(response.headers().firstValue("Content-Range").orElse(""))
                        ?: throw IOException("Missing Content-Range")
                    val values = range.groupValues.drop(1).map { it.toLongOrNull() ?: throw IOException("Invalid Content-Range") }
                    val (start, end, size) = values
                    if (start != before || end < start || end >= asset.bytes || size != asset.bytes)
                        throw IOException("Range does not match the pinned asset")
                    append = before > 0
                    span = end - start + 1
                }
                else -> throw IOException("Asset HTTP ${response.statusCode()}")
            }
            val contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1)
            if (contentLength >= 0 && contentLength != span) throw IOException("Unexpected asset length")
            val flags = if (append) arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
                else arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
            val lastProgress = AtomicLong(System.nanoTime())
            val interval = (idleTimeoutMs / 2).coerceIn(50L, 500L)
            val expiration = monitor.scheduleWithFixedDelay({
                if (System.nanoTime() - lastProgress.get() >= TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs))
                    runCatching { input.close() }
            }, interval, interval, TimeUnit.MILLISECONDS)
            try {
                Files.newOutputStream(partial, *flags).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var received = 0L
                    while (received < span) {
                        val next = input.read(buffer, 0, minOf(buffer.size.toLong(), span - received).toInt())
                        if (next < 0) throw IOException("Asset connection closed early")
                        output.write(buffer, 0, next)
                        received += next
                        lastProgress.set(System.nanoTime())
                    }
                    // Do not request one byte past the declared response length: some Windows servers
                    // close a completed TLS response without a close_notify. The full digest is authoritative.
                }
            } finally {
                expiration.cancel(false)
            }
        }
    }

    private companion object {
        val monitor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "privacy-pack-download-watchdog").also { it.isDaemon = true }
        }.also { it.removeOnCancelPolicy = true }
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
    }
}

internal fun privacyDigest(path: Path): String = Files.newInputStream(path).use { stream ->
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = ByteArray(256 * 1024)
    while (true) {
        val count = stream.read(bytes)
        if (count < 0) break
        digest.update(bytes, 0, count)
    }
    HexFormat.of().formatHex(digest.digest())
}

