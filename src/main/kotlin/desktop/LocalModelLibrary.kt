package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class LocalModelEntry(val id: String, val title: String, val path: Path, val cuda: Boolean) {
    fun settings() = ModelSettings(provider = Provider.BUNDLED, model = id)
}

internal class LocalModelLibrary(directory: Path) {
    private val registry = directory.resolve("gguf-library.json")

    @Serializable
    private data class Record(val id: String, val path: String, val cuda: Boolean = false)

    private fun read(): List<Record> =
        if (Files.notExists(registry)) emptyList()
        else Json.decodeFromString<List<Record>>(Files.readString(registry))

    private fun Record.entry(): LocalModelEntry {
        val file = Path.of(path)
        val mode = if (cuda) "CUDA" else "CPU"
        return LocalModelEntry(id, "${file.fileName.toString().dropLast(5)} · $mode", file, cuda)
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

    fun register(path: Path, cuda: Boolean = false): LocalModelEntry = synchronized(registryLock) {
        rejectExplicitNetworkPath(path)
        val file = path.toRealPath()
        verifyGguf(file)
        val records = read()
        records.firstOrNull { Path.of(it.path) == file && it.cuda == cuda }?.entry() ?: run {
            val record = Record("gguf:${UUID.randomUUID()}", file.toString(), cuda)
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
