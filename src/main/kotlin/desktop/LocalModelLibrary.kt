package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID

internal data class LocalModelEntry(val id: String, val title: String, val path: Path, val cuda: Boolean, val moe: Boolean = false) {
    fun settings() = ModelSettings(provider = Provider.BUNDLED, model = id)
}

internal class LocalModelLibrary(directory: Path) {
    private val registry = directory.resolve("gguf-library.json")
    private val downloads = directory.resolve("gguf-downloads")

    fun download(profile: LocalAiProfile): LocalModelEntry = synchronized(downloadLock) {
        val asset = downloadCatalog.getValue(profile)
        val destination = downloads.resolve(asset.file)
        Files.createDirectories(downloads)
        if (!Files.isRegularFile(destination) || Files.size(destination) != asset.bytes ||
            privacyDigest(destination) != asset.sha256
        ) {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL).build()
            val partial = downloads.resolve(".${asset.file}.download.part")
            PrivacyAssetDownloader(client).fetch(asset, partial)
            Files.move(partial, destination, StandardCopyOption.REPLACE_EXISTING)
        }
        register(destination)
    }

    @Serializable
    private data class Record(val id: String, val path: String, val cuda: Boolean = false, val moe: Boolean = false)

    private fun read(): List<Record> =
        if (Files.notExists(registry)) emptyList()
        else Json.decodeFromString<List<Record>>(Files.readString(registry))

    private fun Record.entry(): LocalModelEntry {
        val file = Path.of(path)
        val mode = when {
            cuda && moe -> "CUDA · эксперты в ОЗУ"
            cuda -> "CUDA"
            else -> "CPU"
        }
        return LocalModelEntry(id, "${file.fileName.toString().dropLast(5)} · $mode", file, cuda, moe)
    }

    private fun write(records: List<Record>) {
        Files.createDirectories(registry.toAbsolutePath().parent)
        val temporary = Files.createTempFile(registry.toAbsolutePath().parent, ".gguf-library-", ".tmp")
        try {
            Files.writeString(temporary, Json.encodeToString(records))
            try {
                Files.move(temporary, registry, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, registry, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun models(): List<LocalModelEntry> = synchronized(registryLock) { read().map { it.entry() } }

    fun resolve(id: String): LocalModelEntry? = models().firstOrNull { it.id == id }

    fun register(path: Path, cuda: Boolean = false, moe: Boolean = false): LocalModelEntry = synchronized(registryLock) {
        rejectExplicitNetworkPath(path)
        val file = path.toRealPath()
        verifyGguf(file)
        val records = read()
        records.firstOrNull { Path.of(it.path) == file && it.cuda == cuda && it.moe == moe }?.entry() ?: run {
            val record = Record("gguf:${UUID.randomUUID()}", file.toString(), cuda, moe)
            write(records + record)
            record.entry()
        }
    }

    fun remove(id: String): Boolean = synchronized(registryLock) {
        val records = read()
        val remaining = records.filterNot { it.id == id }
        if (records.size == remaining.size) false
        else {
            write(remaining)
            true
        }
    }

    companion object {
        private val registryLock = Any()
        private val downloadLock = Any()
        private val downloadCatalog = mapOf(
            LocalAiProfile.COMPACT to PrivacyModelPack.Asset(
                LocalAiProfile.COMPACT.weights, 428_970_080L,
                "da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4",
                "https://huggingface.co/ggml-org/Qwen3-0.6B-GGUF/resolve/afe8ad3577aa22500b3cd1c880f153b3b0e1cae8/Qwen3-0.6B-Q4_0.gguf"
            ),
            LocalAiProfile.CPU to PrivacyModelPack.Asset(
                LocalAiProfile.CPU.weights, 1_282_439_264L,
                "d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5",
                "https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/daeb8e2d528a760970442092f6bf1e55c3b659eb/Qwen3-1.7B-Q4_K_M.gguf"
            )
        )
        fun downloadable() = downloadCatalog.keys.toTypedArray()
        private val idPattern = Regex("gguf:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        fun isRegisteredId(id: String): Boolean = idPattern.matches(id)

        private fun rejectExplicitNetworkPath(file: Path) {
            if (file.toString().replace('\\', '/').startsWith("//"))
                throw OperationMessage("Выберите файл с локального диска, а не сетевого ресурса.")
        }

        fun verifyGguf(file: Path) {
            rejectExplicitNetworkPath(file)
            if (file.fileName?.toString()?.endsWith(".gguf", ignoreCase = true) != true ||
                !Files.isRegularFile(file) || !Files.isReadable(file)
            ) throw OperationMessage("Выберите доступный файл модели .gguf.")
            val bytes = Files.newInputStream(file).use { it.readNBytes(24) }
            if (bytes.size != 24 || !bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(71, 71, 85, 70))) {
                throw OperationMessage("Это не файл GGUF или файл повреждён.")
            }
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val version = header.getInt(4)
            if (version == 0x03000000) header.order(ByteOrder.BIG_ENDIAN)
            if (header.getInt(4) !in 2..3 || header.getLong(8) <= 0 ||
                header.getLong(16) < 0 || Files.size(file) <= 24
            ) throw OperationMessage("Версия GGUF не поддерживается или файл модели неполный.")
        }
    }
}
