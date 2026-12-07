package com.azarin.typography

import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.DesktopWindow
import com.azarin.typography.desktop.LocalWorker
import com.azarin.typography.desktop.BotRuntime
import com.azarin.typography.desktop.BundledAi
import com.azarin.typography.desktop.LocalAiProfile
import com.azarin.typography.services.HttpModelService
import com.azarin.typography.desktop.AppSettings
import com.azarin.typography.desktop.PriceCatalog
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.bot.AiPricing
import com.azarin.typography.bot.consultationSystemPrompt
import com.azarin.typography.utils.TextProvider
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    if ("--local-ai-smoke" in args || "--local-ai-smoke-compact" in args) {
        val compact = "--local-ai-smoke-compact" in args
        val profile = if (compact) LocalAiProfile.COMPACT else LocalAiProfile.CPU
        val ok = runCatching {
            BundledAi.open(profile.settings()).use { ai ->
                if (compact) return@use runBlocking {
                    HttpModelService(ai.settings).generateWithHistory(
                        "Ответь на русском одной короткой фразой.", emptyList(), "Подтверди, что готов к работе.").isNotBlank()
                }
                val app = AppSettings()
                val catalog = PriceCatalog.defaults()
                val prices = PriceListProvider(catalog.documents)
                val calculator = CalculatorService(prices, TextProvider("messages_ru.properties"))
                val guide = AiPricing(catalog, prices, calculator, app.flows).guide
                runBlocking {
                    HttpModelService(ai.settings).generateWithHistory(consultationSystemPrompt(app, guide),
                        emptyList(), "Рассчитайте 250 двусторонних листовок A6 на мелованной бумаге 150 г/м².").isNotBlank()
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
