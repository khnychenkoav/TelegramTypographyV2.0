package com.azarin.typography.desktop

import com.azarin.typography.bot.*
import com.azarin.typography.services.HttpModelService
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*

class Release350FeaturesTest {
    @Test
    fun preflightChecksImageDpiAndPdfDimensionsAndColorSpace() {
        val smallPng = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(300, 400, BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val lowDpi = assertNotNull(PreflightChecker.inspect("poster.png", smallPng, PrintDimensions(297.0, 420.0, null)))
        assertFalse(lowDpi.ok)
        assertTrue(lowDpi.warnings.any { "dpi" in it.lowercase() })

        val pdfBytes = "%PDF-1.4\n1 0 obj << /Type /Page /MediaBox [0 0 255.12 141.73] /ColorSpace /DeviceCMYK >> endobj\n".toByteArray(Charsets.ISO_8859_1)
        val pdfReport = assertNotNull(PreflightChecker.inspect("card.pdf", pdfBytes, PrintDimensions(90.0, 50.0, null)))
        assertTrue(pdfReport.ok, pdfReport.formatForClient())
        assertContains(pdfReport.summary, "90×50 мм")
        assertContains(pdfReport.summary, "CMYK")

        val rgbPdf = "%PDF-1.4\n1 0 obj << /Type /Page /MediaBox [0 0 595 842] /ColorSpace /DeviceRGB >> endobj\n".toByteArray(Charsets.ISO_8859_1)
        val rgbReport = assertNotNull(PreflightChecker.inspect("flyer.pdf", rgbPdf, PrintDimensions(210.0, 297.0, null)))
        assertFalse(rgbReport.ok)
        assertTrue(rgbReport.warnings.any { "RGB" in it })
    }

    @Test
    fun orderCartTracksMultipleItemsAndBuildsUnifiedOrder() {
        var cart = OrderCart()
        cart = cart.add(CartItem("Флаеры А6", "300 шт.", "105×148 мм, 1 стор.", estimateRub = "2356"))
        cart = cart.add(CartItem("Визитки", "500 шт.", "90×50 мм, 2 стор.", estimateRub = "2625"))
        assertEquals(2, cart.items.size)
        assertEquals("4981", cart.totalEstimateRub())
        assertContains(cart.summary(), "4981 ₽")

        val pending = cart.toPendingOrder(emptyList())
        assertContains(pending.text, "Флаеры А6")
        assertContains(pending.text, "Визитки")
        assertEquals("4981", pending.estimateRub)

        val trimmed = cart.remove(cart.items.first().id)
        assertEquals(1, trimmed.items.size)
        assertEquals("2625", trimmed.totalEstimateRub())

        val replaced = cart.replaceAt(1, CartItem("Флаеры А6", "150 шт.", "105×148 мм, 1 стор.", estimateRub = "1200"))
        assertEquals("3825", replaced.totalEstimateRub())
        val parsedAction = AiReply.read("""{"reply":"Снизил тираж для экономии.","cart":{"action":"replace","index":1,"product":"Флаеры А6","quantity":"150 шт.","details":"105×148 мм"}}""")
        assertEquals("replace", parsedAction.cart?.action)
        assertEquals(1, parsedAction.cart?.index)
    }

    @Test
    fun abandonedQuoteTrackerSchedulesQueriesAndCancels() {
        val db = LocalDatabase(Files.createTempDirectory("typography-abandoned"))
        val tracker = AbandonedQuoteTracker(db, "scope-1")
        tracker.schedule(77L, "300 флаеров А6", "2356", dueAt = 1000L)
        assertTrue(tracker.due(999L).isEmpty())
        val due = tracker.due(1000L)
        assertEquals(1, due.size)
        assertEquals("2356", due.single().amount)
        tracker.markSent(77L)
        assertTrue(tracker.due(2000L).isEmpty())
        tracker.schedule(77L, "Новый расчёт", "3000", dueAt = 1500L)
        tracker.cancel(77L)
        assertTrue(tracker.due(2000L).isEmpty())
    }

    @Test
    fun priceCsvCodecExportsTemplateAndImportsCustomItems() {
        val template = PriceCsvCodec.templateCsv()
        assertContains(template, "Ламинация матовая А4")
        val units = mutableListOf<CustomPriceUnit>()
        val (imported, stats) = PriceCsvCodec.importCustomItems(template, emptyList(), units)
        assertEquals(3, stats.added)
        assertEquals(0, stats.skipped)
        assertEquals(3, imported.size)
        assertEquals(PriceUnit.SQUARE_METER, imported[1].unit)

        val (reimported, stats2) = PriceCsvCodec.importCustomItems(template, imported, units)
        assertEquals(0, stats2.added)
        assertEquals(3, stats2.updated)
        assertEquals(3, reimported.size)

        val exported = PriceCsvCodec.exportCsv(PriceCatalog.defaults().withCustomItems(imported))
        assertContains(exported, "Ламинация матовая А4")
    }

    @Test
    fun configBackupStripsSecretsOnExportAndPreservesTargetSecretsOnImport() {
        val dir = Files.createTempDirectory("typography-backup")
        val zip = dir.resolve("backup.zip")
        val source = AppSettings(
            token = "111:SECRET_SOURCE_TOKEN",
            shop = "Новая Типография",
            fast = ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "m1", "sk-source-secret"),
            citySlug = "moscow",
            tone = TonePreset.BUSINESS,
            branding = BrandingSettings(accentHex = "#1e5aa8", windowTitle = "Типография Москва")
        )
        ConfigBackup.exportZip(zip, source, PriceCatalog.defaults(), dir)

        val targetCurrent = AppSettings(
            token = "222:KEEP_TARGET_TOKEN",
            fast = ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "old", "sk-target-key")
        )
        val restored = ConfigBackup.importZip(zip, targetCurrent, dir)
        assertEquals("Новая Типография", restored.settings.shop)
        assertEquals("moscow", restored.settings.citySlug)
        assertEquals(TonePreset.BUSINESS, restored.settings.tone)
        assertEquals("#1e5aa8", restored.settings.branding.accentHex)
        assertEquals("222:KEEP_TARGET_TOKEN", restored.settings.token)
        assertEquals("sk-target-key", restored.settings.fast.key)
    }

    @Test
    fun updateCheckerComparesVersionsAndParsesLatestRelease() {
        assertTrue(UpdateChecker.isNewer("3.5.0", "3.4.1"))
        assertTrue(UpdateChecker.isNewer("4.0.0", "3.9.9"))
        assertFalse(UpdateChecker.isNewer("3.5.0", "3.5.0"))
        assertFalse(UpdateChecker.isNewer("3.4.1", "3.5.0"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/latest") { ex ->
            val body = """{"tag_name":"v3.6.0","html_url":"https://github.com/example/releases/v3.6.0","body":"Новые функции"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val info = UpdateChecker.check("3.5.0", "http://127.0.0.1:${server.address.port}/latest")
            assertTrue(info.hasUpdate)
            assertEquals("3.6.0", info.latestVersion)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun httpModelServiceStreamsSseChunksCleanlyAndCityLinksUseCitySlug() {
        val links = branchMapLinks("Типография Центр", "moscow")
        assertTrue(links.any { it.second.contains("2gis.ru/moscow/search/") })

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Привет, \"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"мир!\"}}]}\n\n" +
                "data: [DONE]\n\n"
            val bytes = sse.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val svc = HttpModelService(ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "m"))
            val chunks = mutableListOf<String>()
            val full = runBlocking { svc.generateStreaming("sys", emptyList(), "hi", onDelta = chunks::add) }
            assertEquals("Привет, мир!", full)
            assertEquals(listOf("Привет, ", "мир!"), chunks)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun detectsFalsePricePromiseWithoutConfirmedFigures() {
        assertTrue(looksLikeFalsePricePromise("Сейчас посчитаю точную стоимость по прайсу."))
        assertTrue(looksLikeFalsePricePromise("Сейчас посчитаю точную стоимость комплекта по прайсу."))
        assertTrue(looksLikeFalsePricePromise("Минуту, проверю стоимость по прайсу для вашего тиража."))
        assertFalse(looksLikeFalsePricePromise("Итого по прайсу: 47 250 ₽."))
        assertFalse(looksLikeFalsePricePromise("Подскажите, пожалуйста, какой тираж вам нужен?"))
    }
}
