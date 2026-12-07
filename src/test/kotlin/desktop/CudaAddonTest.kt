package com.azarin.typography.desktop

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class CudaAddonTest {
    private fun zip(path: java.nio.file.Path, entries: Map<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(path)).use { out ->
            entries.forEach { (name, bytes) ->
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    @Test
    fun installsAnArchiveWithOrWithoutARootFolder() {
        val folder = Files.createTempDirectory("cuda-addon")
        val zipFile = folder.resolve("cuda.zip")
        zip(zipFile, mapOf(
            "llama-b13043/llama-server.exe" to byteArrayOf(1, 2, 3),
            "llama-b13043/cudart64_12.dll" to byteArrayOf(4, 5),
            "llama-b13043/licenses/llama.cpp.txt" to "license".toByteArray()
        ))
        val addon = CudaAddon(folder)
        assertFalse(addon.installed())
        addon.importZip(zipFile)
        assertTrue(addon.installed())
        assertTrue(Files.isRegularFile(addon.engine))
        assertTrue(Files.isRegularFile(addon.directory.resolve("cudart64_12.dll")))
        assertTrue(Files.isRegularFile(addon.directory.resolve("licenses/llama.cpp.txt")))
    }

    @Test
    fun rejectsTraversalAndArchivesWithoutTheEngine() {
        val folder = Files.createTempDirectory("cuda-addon-bad")
        val traversal = folder.resolve("traversal.zip")
        zip(traversal, mapOf("../evil.dll" to byteArrayOf(1)))
        val addon = CudaAddon(folder)
        assertFailsWith<IllegalArgumentException> { addon.importZip(traversal) }
        assertFalse(addon.installed())

        val missing = folder.resolve("missing.zip")
        zip(missing, mapOf("cudart64_12.dll" to byteArrayOf(1)))
        assertFailsWith<IllegalArgumentException> { addon.importZip(missing) }
    }
}
