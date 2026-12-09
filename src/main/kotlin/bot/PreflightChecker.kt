package com.azarin.typography.bot

import com.azarin.typography.desktop.PrintDimensions
import kotlinx.coroutines.launch
import java.awt.color.ColorSpace
import java.io.ByteArrayInputStream
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.min
import kotlin.math.roundToInt

internal data class PreflightReport(
    val ok: Boolean,
    val summary: String,
    val warnings: List<String> = emptyList()
) {
    fun formatForClient(): String = buildString {
        append(if (ok) "Проверка файла: $summary" else "Проверка файла (есть замечания): $summary")
        if (warnings.isNotEmpty()) {
            append("\n")
            warnings.forEach { append("\n• ").append(it) }
        }
    }
}

internal object PreflightChecker {
    private val mediaBoxPattern = Regex("""/MediaBox\s*\[\s*(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)\s*]""")
    private val pagePattern = Regex("""/Type\s*/Page(?![a-zA-Z])""")

    fun inspect(filename: String, bytes: ByteArray, target: PrintDimensions? = null): PreflightReport? {
        if (bytes.isEmpty() || bytes.size > 25_000_000) return null
        val lower = filename.lowercase(Locale.ROOT)
        if (lower.endsWith(".pdf") || bytes.size >= 5 && String(bytes, 0, 5, Charsets.ISO_8859_1) == "%PDF-") {
            return inspectPdf(bytes, target)
        }
        return inspectImage(filename, bytes, target)
    }

    private fun inspectPdf(bytes: ByteArray, target: PrintDimensions?): PreflightReport {
        val text = String(bytes, Charsets.ISO_8859_1)
        val pages = pagePattern.findAll(text).count().coerceAtLeast(1)
        val box = mediaBoxPattern.find(text)?.let { match ->
            val x1 = match.groupValues[1].toDoubleOrNull() ?: 0.0
            val y1 = match.groupValues[2].toDoubleOrNull() ?: 0.0
            val x2 = match.groupValues[3].toDoubleOrNull() ?: 0.0
            val y2 = match.groupValues[4].toDoubleOrNull() ?: 0.0
            val wMm = ((x2 - x1) * 25.4 / 72.0).roundToInt()
            val hMm = ((y2 - y1) * 25.4 / 72.0).roundToInt()
            if (wMm > 0 && hMm > 0) wMm to hMm else null
        }
        val hasCmyk = "/DeviceCMYK" in text
        val hasRgb = "/DeviceRGB" in text
        val warnings = mutableListOf<String>()
        if (hasRgb && !hasCmyk) warnings += "В PDF обнаружен цвет RGB — для точной цветопередачи при офсетной/цифровой печати обычно нужен CMYK."
        if (box != null && target?.widthMm != null && target.heightMm != null) {
            val (tw, th) = target.widthMm.roundToInt() to target.heightMm.roundToInt()
            val fitsNormal = kotlin.math.abs(box.first - tw) <= 10 && kotlin.math.abs(box.second - th) <= 10
            val fitsRotated = kotlin.math.abs(box.first - th) <= 10 && kotlin.math.abs(box.second - tw) <= 10
            if (!fitsNormal && !fitsRotated) {
                warnings += "Размер страницы PDF (${box.first}×${box.second} мм) отличается от целевого (${tw}×${th} мм)."
            }
        }
        val sizePart = box?.let { "${it.first}×${it.second} мм" } ?: "размер не распознан"
        val colorPart = when {
            hasCmyk -> "CMYK"
            hasRgb -> "RGB"
            else -> "цвет не указан"
        }
        return PreflightReport(warnings.isEmpty(), "PDF, $pages стр., $sizePart, $colorPart.", warnings)
    }

    private fun inspectImage(filename: String, bytes: ByteArray, target: PrintDimensions?): PreflightReport? {
        val image = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val warnings = mutableListOf<String>()
        val colorType = image.colorModel?.colorSpace?.type
        if (colorType == ColorSpace.TYPE_RGB) {
            warnings += "Цветовое пространство RGB — при печати возможен небольшой сдвиг оттенков (стандарт печати — CMYK)."
        }
        val targetW = target?.widthMm ?: target?.diameterMm
        val targetH = target?.heightMm ?: target?.diameterMm
        val dpiNote = if (targetW != null && targetH != null && targetW > 0 && targetH > 0) {
            val dpi1 = min(w / (targetW / 25.4), h / (targetH / 25.4))
            val dpi2 = min(w / (targetH / 25.4), h / (targetW / 25.4))
            val bestDpi = maxOf(dpi1, dpi2).roundToInt()
            if (bestDpi < 180) {
                warnings += "Для размера ${targetW.roundToInt()}×${targetH.roundToInt()} мм выйдет ~$bestDpi dpi (рекомендуется от 250–300 dpi — печать может быть размытой)."
            }
            " (~$bestDpi dpi для ${targetW.roundToInt()}×${targetH.roundToInt()} мм)"
        } else {
            val maxA4Dpi = maxOf(min(w / (210.0 / 25.4), h / (297.0 / 25.4)), min(w / (297.0 / 25.4), h / (210.0 / 25.4))).roundToInt()
            if (w < 800 && h < 800) {
                warnings += "Низкое разрешение ($w×$h px): подойдёт только для небольших изделий (значки, наклейки), для А4 выйдет ~$maxA4Dpi dpi."
            }
            ""
        }
        val ext = filename.substringAfterLast('.', "изображение").uppercase(Locale.ROOT)
        return PreflightReport(warnings.isEmpty(), "$ext, $w×$h px$dpiNote.", warnings)
    }
}

internal fun ResponseHandler.runPreflightAsync(
    bot: com.github.kotlintelegrambot.Bot,
    chatId: Long,
    file: com.azarin.typography.desktop.TelegramAttachment
) {
    val token = com.azarin.typography.desktop.telegramToken(settings.token) ?: return
    val recent = recentClientText(chatId).takeLast(6)
    val target = ProjectFacts.read(file.caption, recent).format()?.second
    scope.launch {
        val temp = kotlin.runCatching { java.nio.file.Files.createTempFile("preflight-", "-" + file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")) }.getOrNull() ?: return@launch
        try {
            val downloader = com.azarin.typography.desktop.TelegramFileDownload(apiAddress, temp.parent)
            val downloaded = kotlin.runCatching {
                downloader.download(token, file, temp)
                java.nio.file.Files.readAllBytes(temp)
            }.getOrNull() ?: return@launch
            val report = PreflightChecker.inspect(file.name, downloaded, target) ?: return@launch
            val body = report.formatForClient()
            val session = sessionManager.getSession(chatId)
            rememberTurn(chatId, session.conversationHistory, "Предпечатная проверка файла ${file.name}", body)
            val draft = aiDrafts[chatId]
            sendOrEditMessage(
                bot, chatId, body,
                keyboardFactory.aiChat(draft?.id, revision = draft?.revision != null, cartCount = orderCarts[chatId]?.items?.size ?: 0),
                editPrevious = false, markdown = false
            )
        } finally {
            kotlin.runCatching { java.nio.file.Files.deleteIfExists(temp) }
        }
    }
}
