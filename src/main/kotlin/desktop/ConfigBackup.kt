package com.azarin.typography.desktop

import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class ConfigImportResult(val settings: AppSettings, val catalog: PriceCatalog?, val artworkCount: Int)

internal object ConfigBackup {
    fun exportZip(destination: Path, settings: AppSettings, catalog: PriceCatalog, dataDirectory: Path) {
        val safeSettings = settings.copy(
            token = "",
            fast = settings.fast.copy(key = ""),
            smart = settings.smart.copy(key = ""),
            image = settings.image.copy(key = "")
        )
        ZipOutputStream(Files.newOutputStream(destination)).use { zip ->
            zip.putNextEntry(ZipEntry("settings.json"))
            zip.write(AppFiles.json.encodeToString(safeSettings).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            val pricesPath = dataDirectory.resolve("prices.json")
            if (Files.isRegularFile(pricesPath)) {
                zip.putNextEntry(ZipEntry("prices.json"))
                zip.write(Files.readAllBytes(pricesPath))
                zip.closeEntry()
            } else {
                val temp = Files.createTempFile("prices-export-", ".json")
                try {
                    catalog.save(temp)
                    zip.putNextEntry(ZipEntry("prices.json"))
                    zip.write(Files.readAllBytes(temp))
                    zip.closeEntry()
                } finally {
                    Files.deleteIfExists(temp)
                }
            }

            val artworkDir = dataDirectory.resolve("artwork")
            if (Files.isDirectory(artworkDir)) {
                Files.list(artworkDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.forEach { file ->
                        zip.putNextEntry(ZipEntry("artwork/${file.fileName}"))
                        zip.write(Files.readAllBytes(file))
                        zip.closeEntry()
                    }
                }
            }
        }
    }

    fun importZip(source: Path, currentSettings: AppSettings, dataDirectory: Path): ConfigImportResult {
        var importedSettings: AppSettings? = null
        var importedCatalog: PriceCatalog? = null
        var artworkCount = 0
        val artworkDir = dataDirectory.resolve("artwork")

        ZipInputStream(Files.newInputStream(source)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || entry.name.contains("..")) continue
                val bytes = zip.readBytes()
                when {
                    entry.name == "settings.json" -> {
                        val decoded = AppFiles.json.decodeFromString<AppSettings>(bytes.decodeToString())
                        importedSettings = decoded.copy(
                            token = currentSettings.token,
                            fast = decoded.fast.copy(key = currentSettings.fast.key),
                            smart = decoded.smart.copy(key = currentSettings.smart.key),
                            image = decoded.image.copy(key = currentSettings.image.key)
                        )
                    }
                    entry.name == "prices.json" -> {
                        val temp = Files.createTempFile("prices-import-", ".json")
                        try {
                            Files.write(temp, bytes)
                            importedCatalog = PriceCatalog.load(temp)
                        } finally {
                            Files.deleteIfExists(temp)
                        }
                    }
                    entry.name.startsWith("artwork/") && entry.name.substringAfter('/').none { it == '/' || it == '\\' } -> {
                        Files.createDirectories(artworkDir)
                        Files.write(artworkDir.resolve(entry.name.substringAfter('/')), bytes)
                        artworkCount++
                    }
                }
                zip.closeEntry()
            }
        }
        val finalSettings = importedSettings ?: error("В архиве не найден файл settings.json.")
        finalSettings.validate()
        return ConfigImportResult(finalSettings, importedCatalog, artworkCount)
    }
}
