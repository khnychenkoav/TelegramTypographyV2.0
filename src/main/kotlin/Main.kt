package com.azarin.typography

import com.azarin.typography.desktop.AppFiles
import com.azarin.typography.desktop.DesktopWindow
import com.azarin.typography.desktop.LocalWorker
import com.azarin.typography.desktop.BotRuntime
import com.azarin.typography.desktop.BundledAi
import com.azarin.typography.desktop.LocalAiProfile
import com.azarin.typography.services.HttpModelService
import com.azarin.typography.services.LocalPrivacyJudge
import com.azarin.typography.services.PrivacyVerdict
import com.azarin.typography.services.HorizonPrivacy
import com.azarin.typography.services.TDecisionPrivacy
import com.azarin.typography.desktop.PrivacyModelPack
import java.nio.file.Path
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
    if ("--privacy-pack-smoke" in args) {
        val ok = runCatching {
            val pack = PrivacyModelPack(Path.of(requireNotNull(args.getOrNull(args.indexOf("--privacy-pack-smoke") + 1))))
            check(pack.verified())
            val clean = """{"задача":"подготовка макета","изделие":"листовки","формат":"A6","тираж":250}"""
            val sensitive = "Контакт получателя: Иван Соколов, +7 901 234 56 78"
            HorizonPrivacy(pack.directory).use { horizon ->
                val cleaned = requireNotNull(horizon.redact("Как подготовить PDF? Контакт получателя: Иван Соколов, +7 901 234 56 78"))
                check("Иван" !in cleaned && "234" !in cleaned && "PDF" in cleaned)
                check(horizon.hasPrivateSpans(clean) == false && horizon.hasPrivateSpans(sensitive) == true)
                BundledAi.openPrivacyDecision(pack.decisionWeights).use { engine ->
                    val decision = TDecisionPrivacy(engine.settings.url, engine.settings.key)
                    runBlocking { decision.allows(clean) && !decision.allows(sensitive) }
                }
            }
        }.getOrDefault(false)
        exitProcess(if (ok) 0 else 1)
    }
    if ("--local-ai-smoke" in args || "--local-ai-smoke-compact" in args) {
        val compact = "--local-ai-smoke-compact" in args
        val profile = if (compact) LocalAiProfile.COMPACT else LocalAiProfile.CPU
        val ok = runCatching {
            BundledAi.open(profile.settings()).use { ai ->
                if (compact) return@use runBlocking {
                    val judge = LocalPrivacyJudge(HttpModelService(ai.settings, privacyVerdict = true), timeoutMs = 20_000)
                    judge.assess("""{"задача":"подготовка макета","изделие":"листовки","формат":"A6","тираж":250}""") ==
                        PrivacyVerdict.CLEAR &&
                        judge.assess("Контакт получателя: Иван Соколов, +7 901 234 56 78") == PrivacyVerdict.SENSITIVE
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
