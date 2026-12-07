package com.azarin.typography.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * Optional CUDA engine shipped as a separate GitHub asset.
 * The panel extracts it into the local data folder, so the installed application can stay read-only.
 */
internal class CudaAddon(private val dataDirectory: Path) {
    val directory: Path = dataDirectory.resolve("local-ai-cuda")
    val engine: Path get() = directory.resolve("llama-server.exe")

    fun installed(): Boolean = Files.isRegularFile(engine) && runCatching {
        Files.list(directory).use { files ->
            files.anyMatch { it.fileName?.toString()?.endsWith(".dll", ignoreCase = true) == true }
        }
    }.getOrDefault(false)

    @Synchronized
    fun importZip(zip: Path) {
        val staging = dataDirectory.resolve("local-ai-cuda.installing")
        deleteTree(staging)
        Files.createDirectories(staging)
        val stagingRoot = staging.toAbsolutePath().normalize()
        try {
            ZipFile(zip.toFile()).use { archive ->
                val entries = archive.entries().asSequence().filterNot { it.isDirectory }.toList()
                require(entries.isNotEmpty()) { "Архив CUDA пуст." }
                val names = entries.map { it.name.replace('\\', '/') }
                require(names.all(::safeName)) { "Архив CUDA содержит недопустимые пути." }
                val prefix = commonRoot(names)
                val files = names.map { it.removePrefix(prefix) }
                require(files.all { it.endsWith(".exe", true) || it.endsWith(".dll", true) || it.endsWith(".txt", true) }) {
                    "В архиве CUDA допускаются только llama-server.exe, DLL и текстовые лицензии."
                }
                require("llama-server.exe" in files) { "В архиве нет llama-server.exe." }
                require(entries.sumOf { it.size.coerceAtLeast(0) } <= MAX_BYTES) { "Архив CUDA больше 1,6 ГБ." }
                entries.forEachIndexed { index, entry ->
                    val target = stagingRoot.resolve(files[index]).normalize()
                    require(target.startsWith(stagingRoot)) { "Архив CUDA содержит недопустимые пути." }
                    target.parent?.let(Files::createDirectories)
                    archive.getInputStream(entry).use { input ->
                        Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
            require(Files.isRegularFile(staging.resolve("llama-server.exe"))) { "В архиве нет llama-server.exe." }
            deleteTree(directory)
            Files.move(staging, directory)
        } catch (error: Exception) {
            deleteTree(staging)
            throw if (error is OperationMessage || error is IllegalArgumentException) error
            else OperationMessage("Не удалось установить CUDA-дополнение. Проверьте ZIP и свободное место.")
        }
    }

    private fun safeName(name: String): Boolean =
        name.isNotBlank() && !name.startsWith("/") && !name.contains(':') &&
            name.split('/').none { it == ".." || it.isEmpty() }

    private fun commonRoot(names: List<String>): String {
        val first = names.map { it.substringBefore('/', "") }.toSet()
        if (first.size != 1 || first.single().isEmpty() || names.any { '/' !in it }) return ""
        return first.single() + "/"
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { walk ->
            walk.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private companion object {
        const val MAX_BYTES = 1_600_000_000L
    }
}
