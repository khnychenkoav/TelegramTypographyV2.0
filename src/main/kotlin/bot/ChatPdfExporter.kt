package com.azarin.typography.bot

import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatMessage
import java.awt.Color
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO

internal object ChatPdfExporter {
    private const val PAGE_W = 1240
    private const val PAGE_H = 1754
    private const val MARGIN_X = 72
    private const val MARGIN_TOP = 72
    private const val MARGIN_BOTTOM = 76
    private const val CONTENT_W = PAGE_W - MARGIN_X * 2
    private val timeFmt = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())

    fun render(title: String, subtitle: String, messages: List<ChatMessage>): ByteArray {
        val pages = mutableListOf<BufferedImage>()
        var img = newPage()
        var g = beginGraphics(img)
        var y = MARGIN_TOP

        fun nextPage() {
            g.dispose()
            pages += img
            img = newPage()
            g = beginGraphics(img)
            y = MARGIN_TOP
        }

        val titleFont = Font(Font.SANS_SERIF, Font.BOLD, 30)
        val subFont = Font(Font.SANS_SERIF, Font.PLAIN, 18)
        val metaFont = Font(Font.SANS_SERIF, Font.BOLD, 17)
        val bodyFont = Font(Font.SANS_SERIF, Font.PLAIN, 19)

        g.font = titleFont
        g.color = Color(0x1f2937)
        y += g.fontMetrics.ascent
        g.drawString(title.take(70), MARGIN_X, y)
        y += 14
        g.font = subFont
        g.color = Color(0x6b7280)
        y += g.fontMetrics.ascent
        g.drawString(subtitle.take(100), MARGIN_X, y)
        y += 18
        g.color = Color(0xe5e7eb)
        g.fillRect(MARGIN_X, y, CONTENT_W, 2)
        y += 26

        if (messages.isEmpty()) {
            g.font = bodyFont
            g.color = Color(0x6b7280)
            g.drawString("История переписки пока пуста.", MARGIN_X, y + 24)
        }

        for (msg in messages) {
            val authorLabel = when (msg.author) {
                ChatAuthor.CLIENT -> "Клиент"
                ChatAuthor.BOT -> "Бот"
                ChatAuthor.OPERATOR -> msg.managerName?.takeIf(String::isNotBlank)?.let { "Менеджер ($it)" } ?: "Менеджер"
            }
            val stripe = when (msg.author) {
                ChatAuthor.CLIENT -> Color(0x2563eb)
                ChatAuthor.BOT -> Color(0x6b7280)
                ChatAuthor.OPERATOR -> Color(0x059669)
            }
            val bg = when (msg.author) {
                ChatAuthor.CLIENT -> Color(0xf0f6ff)
                ChatAuthor.BOT -> Color(0xf9fafb)
                ChatAuthor.OPERATOR -> Color(0xecfdf5)
            }
            val stamp = timeFmt.format(Instant.ofEpochMilli(msg.utc))
            val header = "[$stamp] $authorLabel"
            g.font = bodyFont
            val wrapped = wrapLines(msg.text.ifBlank { "(пустое сообщение)" }, g.fontMetrics, CONTENT_W - 36)
            val lineH = g.fontMetrics.height + 3
            val blockH = 28 + wrapped.size * lineH + 20

            if (y + blockH > PAGE_H - MARGIN_BOTTOM && y > MARGIN_TOP + 60) nextPage()
            // Split very long messages across pages cleanly
            var idx = 0
            while (idx < wrapped.size) {
                val avail = PAGE_H - MARGIN_BOTTOM - y - 48
                val maxLines = (avail / lineH).coerceAtLeast(1)
                val chunk = wrapped.subList(idx, minOf(wrapped.size, idx + maxLines))
                val h = 30 + chunk.size * lineH + 16
                g.color = bg
                g.fillRoundRect(MARGIN_X, y, CONTENT_W, h, 14, 14)
                g.color = stripe
                g.fillRoundRect(MARGIN_X, y, 7, h, 6, 6)
                g.font = metaFont
                g.color = stripe
                g.drawString(if (idx == 0) header else "$header (продолж.)", MARGIN_X + 20, y + 24)
                g.font = bodyFont
                g.color = Color(0x111827)
                var ly = y + 24 + lineH
                for (ln in chunk) {
                    g.drawString(ln, MARGIN_X + 20, ly)
                    ly += lineH
                }
                y += h + 14
                idx += chunk.size
                if (idx < wrapped.size) nextPage()
            }
        }
        g.dispose()
        pages += img

        // Add page numbers footer
        val footerFont = Font(Font.SANS_SERIF, Font.PLAIN, 15)
        pages.forEachIndexed { index, page ->
            val fg = beginGraphics(page)
            fg.font = footerFont
            fg.color = Color(0x9ca3af)
            val label = "Страница ${index + 1} из ${pages.size}"
            fg.drawString(label, PAGE_W - MARGIN_X - fg.fontMetrics.stringWidth(label), PAGE_H - 32)
            fg.dispose()
        }
        return encodePdf(pages)
    }

    private fun newPage() = BufferedImage(PAGE_W, PAGE_H, BufferedImage.TYPE_INT_RGB).also {
        val g = it.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, PAGE_W, PAGE_H)
        g.dispose()
    }

    private fun beginGraphics(img: BufferedImage): Graphics2D = img.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    }

    private fun wrapLines(text: String, fm: FontMetrics, maxWidth: Int): List<String> {
        val out = mutableListOf<String>()
        for (para in text.replace("\r\n", "\n").split('\n')) {
            if (para.isEmpty()) { out += ""; continue }
            var current = StringBuilder()
            for (word in para.split(Regex("\\s+"))) {
                val cand = if (current.isEmpty()) word else "$current $word"
                if (fm.stringWidth(cand) <= maxWidth) {
                    current = StringBuilder(cand)
                } else {
                    if (current.isNotEmpty()) out += current.toString()
                    if (fm.stringWidth(word) <= maxWidth) {
                        current = StringBuilder(word)
                    } else {
                        var part = StringBuilder()
                        for (ch in word) {
                            if (fm.stringWidth(part.toString() + ch) > maxWidth && part.isNotEmpty()) {
                                out += part.toString(); part = StringBuilder()
                            }
                            part.append(ch)
                        }
                        current = part
                    }
                }
            }
            if (current.isNotEmpty()) out += current.toString()
        }
        return out
    }

    private fun encodePdf(pages: List<BufferedImage>): ByteArray {
        val out = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun startObj(id: Int) { offsets += out.size(); writeAscii("$id 0 obj\n") }

        writeAscii("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")
        val jpegs = pages.map { p ->
            ByteArrayOutputStream().also { ImageIO.write(p, "jpg", it) }.toByteArray()
        }
        val pageIds = (0 until pages.size).map { 3 + it * 3 }
        // 1: Catalog, 2: Pages
        startObj(1); writeAscii("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        startObj(2); writeAscii("<< /Type /Pages /Kids [${pageIds.joinToString(" ") { "$it 0 R" }}] /Count ${pages.size} >>\nendobj\n")

        pages.indices.forEach { i ->
            val pageId = 3 + i * 3
            val imgId = pageId + 1
            val contentId = pageId + 2
            val jpeg = jpegs[i]
            val stream = "q\n595 0 0 842 0 0 cm\n/Im0 Do\nQ\n".toByteArray(Charsets.ISO_8859_1)

            startObj(pageId)
            writeAscii("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /XObject << /Im0 $imgId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n")
            startObj(imgId)
            writeAscii("<< /Type /XObject /Subtype /Image /Width $PAGE_W /Height $PAGE_H /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.size} >>\nstream\n")
            out.write(jpeg)
            writeAscii("\nendstream\nendobj\n")
            startObj(contentId)
            writeAscii("<< /Length ${stream.size} >>\nstream\n")
            out.write(stream)
            writeAscii("endstream\nendobj\n")
        }

        val xrefPos = out.size()
        writeAscii("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { off -> writeAscii("%010d 00000 n \n".format(off)) }
        writeAscii("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xrefPos\n%%EOF\n")
        return out.toByteArray()
    }
}
