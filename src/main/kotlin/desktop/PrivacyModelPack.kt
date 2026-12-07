package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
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
        install { asset ->
            val request = HttpRequest.newBuilder(URI(asset.url)).timeout(Duration.ofMinutes(10)).GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() != 200 || response.uri().scheme != "https") {
                response.body().close()
                throw OperationMessage("Не удалось скачать пакет защиты. Используйте архив со страницы релиза.")
            }
            response.body()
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
            Files.newInputStream(destination).use { stream ->
                val digest = MessageDigest.getInstance("SHA-256")
                val bytes = ByteArray(256 * 1024)
                while (true) {
                    val count = stream.read(bytes)
                    if (count < 0) break
                    digest.update(bytes, 0, count)
                }
                HexFormat.of().formatHex(digest.digest()) == asset.sha256
            }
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
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}
