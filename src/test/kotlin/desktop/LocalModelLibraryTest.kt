package com.azarin.typography.desktop

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalModelLibraryTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun remembersStableIdAndRemovalNeverDeletesWeights() {
        val registry = dir.resolve("settings")
        val weights = dir.resolve("Модель с пробелами.GGUF")
        writeHeader(weights)
        val library = LocalModelLibrary(registry)
        val imported = library.register(weights)
        assertTrue(LocalModelLibrary.isRegisteredId(imported.id))
        assertEquals("Модель с пробелами · CPU", imported.title)
        assertEquals(imported.id, imported.settings().model)
        assertEquals(imported, library.register(weights))
        val gpu = library.register(weights, cuda = true)
        assertTrue(gpu.cuda)
        assertTrue(gpu.id != imported.id)
        assertEquals(imported, LocalModelLibrary(registry).resolve(imported.id))
        assertTrue(library.remove(imported.id))
        assertNull(LocalModelLibrary(registry).resolve(imported.id))
        assertTrue(Files.isRegularFile(weights))
        assertFalse(library.remove(imported.id))
    }

    @Test
    fun validatesHeaderAndRechecksReplacedWeightsBeforeUse() {
        val library = LocalModelLibrary(dir.resolve("settings"))
        val weights = dir.resolve("weights.gguf")
        Files.writeString(weights, "not a model")
        assertFailsWith<OperationMessage> { library.register(weights) }
        writeHeader(weights, version = 91)
        assertFailsWith<OperationMessage> { library.register(weights) }
        writeHeader(weights, order = ByteOrder.BIG_ENDIAN)
        val registered = library.register(weights)
        Files.delete(weights)
        assertEquals(registered, library.resolve(registered.id))
        assertFailsWith<OperationMessage> { LocalModelLibrary.verifyGguf(registered.path) }
        assertFalse(LocalModelLibrary.isRegisteredId("gguf:../other"))
    }

    private fun writeHeader(weights: Path, version: Int = 3, order: ByteOrder = ByteOrder.LITTLE_ENDIAN) {
        Files.write(weights, ByteBuffer.allocate(25).order(order)
            .put(byteArrayOf(71, 71, 85, 70)).putInt(version).putLong(1).putLong(0).array())
    }
}
