package com.azarin.typography.bot

import com.azarin.typography.desktop.ChatAuthor
import com.azarin.typography.desktop.ChatMessage
import com.lowagie.text.*
import com.lowagie.text.pdf.BaseFont
import com.lowagie.text.pdf.PdfWriter
import com.lowagie.text.pdf.draw.LineSeparator
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Exports client dialogs into real searchable, selectable UTF-8 vector PDF documents (OpenPDF).
 */
internal object ChatPdfExporter {
    private val timeFmt = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault())

    private fun loadUnicodeBaseFont(bold: Boolean): BaseFont {
        val candidates = if (bold) listOf(
            "C:/Windows/Fonts/segoeuib.ttf",
            "C:/Windows/Fonts/arialbd.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
        ) else listOf(
            "C:/Windows/Fonts/segoeui.ttf",
            "C:/Windows/Fonts/arial.ttf",
            "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
        )
        for (path in candidates) {
            if (Files.isRegularFile(Path.of(path))) {
                val loaded = runCatching { BaseFont.createFont(path, BaseFont.IDENTITY_H, BaseFont.EMBEDDED) }.getOrNull()
                if (loaded != null) return loaded
            }
        }
        return BaseFont.createFont(if (bold) BaseFont.HELVETICA_BOLD else BaseFont.HELVETICA, BaseFont.CP1252, BaseFont.NOT_EMBEDDED)
    }

    fun render(title: String, subtitle: String, messages: List<ChatMessage>): ByteArray {
        val out = ByteArrayOutputStream()
        val doc = Document(PageSize.A4, 42f, 42f, 44f, 44f)
        val writer = PdfWriter.getInstance(doc, out)
        writer.setPdfVersion(PdfWriter.PDF_VERSION_1_4)
        doc.open()

        val bfReg = loadUnicodeBaseFont(bold = false)
        val bfBold = loadUnicodeBaseFont(bold = true)

        val fTitle = Font(bfBold, 16f, Font.NORMAL, Color(0x0F172A))
        val fSub = Font(bfReg, 9.5f, Font.NORMAL, Color(0x64748B))
        val fBody = Font(bfReg, 10.5f, Font.NORMAL, Color(0x1E293B))
        val fClient = Font(bfBold, 9.5f, Font.NORMAL, Color(0x1D4ED8))
        val fOperator = Font(bfBold, 9.5f, Font.NORMAL, Color(0xB45309))
        val fBot = Font(bfBold, 9.5f, Font.NORMAL, Color(0x475569))

        doc.add(Paragraph(title, fTitle).apply { spacingAfter = 3f })
        doc.add(Paragraph(subtitle, fSub).apply { spacingAfter = 8f })
        doc.add(Chunk(LineSeparator(1f, 100f, Color(0xCBD5E1), Element.ALIGN_CENTER, -2f)))
        doc.add(Paragraph(" ").apply { spacingAfter = 4f })

        if (messages.isEmpty()) {
            doc.add(Paragraph("История сообщений пуста.", fBody))
        } else {
            for (msg in messages) {
                val authorFont = when (msg.author) {
                    ChatAuthor.CLIENT -> fClient
                    ChatAuthor.OPERATOR -> fOperator
                    ChatAuthor.BOT -> fBot
                }
                val who = msg.managerName?.takeIf(String::isNotBlank) ?: msg.author.label
                val meta = "${timeFmt.format(Instant.ofEpochMilli(msg.utc))} · $who"
                doc.add(Paragraph(meta, authorFont).apply {
                    spacingBefore = 6f
                    spacingAfter = 2f
                    keepTogether = true
                })
                val body = msg.text.replace("\r\n", "\n").trim().ifBlank { "(без текста)" }
                doc.add(Paragraph(body, fBody).apply {
                    spacingAfter = 4f
                    setLeading(0f, 1.32f)
                })
            }
        }

        doc.close()
        return out.toByteArray()
    }
}
