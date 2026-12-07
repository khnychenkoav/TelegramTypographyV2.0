package com.azarin.typography

import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.DesktopWindow
import com.azarin.typography.desktop.LocalWorker
import com.azarin.typography.desktop.BotRuntime
import com.azarin.typography.desktop.BundledAi
import com.azarin.typography.desktop.LocalAiProfile
import com.azarin.typography.services.HttpModelService
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    if ("--local-ai-smoke" in args) {
        val ok = runCatching {
            BundledAi.open(LocalAiProfile.CPU.settings()).use { ai ->
                runBlocking {
                    HttpModelService(ai.settings).generateWithHistory(
                        "Ответь одним словом.", emptyList(), "Ответь: проверка. /no_think").isNotBlank()
                }
            }
        }.getOrDefault(false)
        exitProcess(if (ok) 0 else 1)
    }
    if ("--headless" in args) {
        val files = AppFiles(AppFiles.defaultDirectory())
        val runtime = BotRuntime(files.directory, headless = true)
        runtime.database.use { LocalWorker(files.directory, it).serve(files, runtime) }
        return
    }
    SwingUtilities.invokeLater {
        try {
            val files = AppFiles(AppFiles.defaultDirectory())
            Files.createDirectories(files.directory)
            val channel = FileChannel.open(files.directory.resolve("app.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = channel.tryLock()
            if (lock == null) {
                channel.close()
                JOptionPane.showMessageDialog(null, "Панель типографии уже открыта.")
                return@invokeLater
            }
            Runtime.getRuntime().addShutdownHook(Thread {
                lock.release()
                channel.close()
            })
            DesktopWindow(files).show()
        } catch (_: Exception) {
            JOptionPane.showMessageDialog(null,
                "Не удалось открыть панель. Проверьте файлы в папке ${AppFiles.defaultDirectory()}.",
                "Панель типографии", JOptionPane.ERROR_MESSAGE)
        }
    }
}
