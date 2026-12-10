package com.azarin.typography.desktop

import java.awt.Color
import javax.swing.*

internal class BrandingPanel(initial: BrandingSettings, initialCity: String) {
    private val windowTitle = field(initial.windowTitle)
    private val subtitle = field(initial.subtitle)
    private val accentHex = field(initial.accentHex)
    private val logoPath = field(initial.logoPath)
    private val citySlug = field(initialCity).apply {
        putClientProperty("JTextField.placeholderText", "Например, novosibirsk, moscow, spb (пусто — общий поиск 2ГИС)")
    }
    private val colorSwatch = JLabel("   ").apply {
        isOpaque = true
        background = runCatching { Color.decode(initial.accentHex) }.getOrElse { accent }
        border = BorderFactory.createLineBorder(line)
    }

    val panel: JComponent = scroll(pageBody(card(
        label("Внешний вид панели и региональные ссылки", 18f, true),
        Box.createVerticalStrut(8),
        fields(
            "Заголовок окна" to windowTitle,
            "Подзаголовок в меню" to subtitle,
            "Цвет акцента (HEX)" to row(accentHex, colorSwatch, action("Выбрать цвет") { pickColor() }),
            "Логотип (PNG/JPG)" to row(logoPath, action("Выбрать файл") { pickLogo() }, action("Сбросить") { logoPath.text = "" }),
            "Город для 2ГИС (латиница)" to citySlug
        ),
        Box.createVerticalStrut(6),
        note("Изменения цвета акцента, логотипа и заголовка применяются после сохранения и перезапуска окна панели.")
    )))

    private fun pickColor() {
        val current = runCatching { Color.decode(accentHex.text.trim()) }.getOrElse { accent }
        val chosen = JColorChooser.showDialog(panel, "Цвет акцента панели", current) ?: return
        val hex = String.format("#%02x%02x%02x", chosen.red, chosen.green, chosen.blue)
        accentHex.text = hex
        colorSwatch.background = chosen
    }

    private fun pickLogo() {
        val chooser = JFileChooser().apply {
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("Изображения (PNG, JPG)", "png", "jpg", "jpeg")
        }
        if (chooser.showOpenDialog(panel) == JFileChooser.APPROVE_OPTION) {
            logoPath.text = chooser.selectedFile.absolutePath
        }
    }

    fun branding(): BrandingSettings = BrandingSettings(
        accentHex = accentHex.text.trim().ifBlank { "#943c12" },
        logoPath = logoPath.text.trim(),
        windowTitle = windowTitle.text.trim().ifBlank { "Панель типографии" },
        subtitle = subtitle.text.trim()
    )

    fun citySlug(): String = citySlug.text.trim().lowercase()
}

internal class TemplatesPanel(
    initialTone: TonePreset,
    initialReviewMin: Int,
    initialAbandonedMin: Int,
    initialTemplates: MessageTemplates,
    initialSlaMin: Int = 30,
    initialQuickReplies: List<String> = defaultQuickReplies()
) {
    private val toneBox = JComboBox(TonePreset.entries.toTypedArray()).apply { selectedItem = initialTone }
    private val reviewDelay = JSpinner(SpinnerNumberModel(initialReviewMin.coerceIn(1, 43200), 1, 43200, 15))
    private val abandonedDelay = JSpinner(SpinnerNumberModel(initialAbandonedMin.coerceIn(0, 10080), 0, 10080, 30))
    private val slaDelay = JSpinner(SpinnerNumberModel(initialSlaMin.coerceIn(0, 1440), 0, 1440, 5))
    private val afterQuote = area(initialTemplates.afterQuote, 3)
    private val reviewRequest = area(initialTemplates.reviewRequest, 2)
    private val abandonedQuote = area(initialTemplates.abandonedQuote, 3)
    private val quickRepliesArea = area(initialQuickReplies.joinToString("\n"), 5)

    val panel: JComponent = scroll(pageBody(card(
        label("Тон общения ИИ, напоминания и шаблоны", 18f, true),
        Box.createVerticalStrut(8),
        fields(
            "Стиль ответов ИИ" to toneBox,
            "Запрос отзыва после выдачи (мин.)" to reviewDelay,
            "Напоминание о брошенном расчёте (мин., 0 — выкл.)" to abandonedDelay,
            "SLA-алерт по забытым заявкам (мин., 0 — выкл.)" to slaDelay,
            "Подпись после предварительного расчёта" to scroll(afterQuote),
            "Текст запроса оценки (1–5)" to scroll(reviewRequest),
            "Текст напоминания о брошенном расчёте" to scroll(abandonedQuote),
            "Быстрые ответы менеджера (по 1 на строку)" to scroll(quickRepliesArea)
        ),
        Box.createVerticalStrut(6),
        note("SLA-алерт уведомляет чат менеджеров, если клиент ждёт ответа дольше заданного времени. Быстрые ответы доступны кнопкой «⚡ Шаблон» в чате менеджеров и выпадающим списком в «Диалогах».")
    )))

    fun tone(): TonePreset = toneBox.selectedItem as TonePreset
    fun reviewMinutes(): Int = reviewDelay.value as Int
    fun abandonedMinutes(): Int = abandonedDelay.value as Int
    fun slaMinutes(): Int = slaDelay.value as Int
    fun quickReplies(): List<String> = quickRepliesArea.text.lines().map(String::trim).filter(String::isNotBlank).take(20)
    fun templates(): MessageTemplates = MessageTemplates(
        afterQuote = afterQuote.text.trim(),
        reviewRequest = reviewRequest.text.trim(),
        abandonedQuote = abandonedQuote.text.trim()
    )
}
