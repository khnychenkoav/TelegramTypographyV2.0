package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Image
import javax.swing.*
import javax.swing.filechooser.FileNameExtensionFilter

internal class ArtworkEditor(
    private val artwork: TelegramArtwork,
    initial: Map<ArtworkSlot, String>
) : JPanel(BorderLayout(12, 8)) {
    private val choices = initial.toMutableMap()
    private val slots = JList(ArtworkSlot.entries.toTypedArray()).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 8
        accessibleContext.accessibleName = "Экраны Telegram с картинками"
    }
    private val preview = JLabel("", SwingConstants.CENTER).apply { preferredSize = Dimension(440, 235) }
    private val caption = label("", 13f, color = muted)
    private val selectFile = action("Заменить картинку", true, ::choose)
    private val default = action("Вернуть стандартную") {
        selected()?.let { choices.remove(it) }
        showPicture()
    }
    private val hide = action("Без картинки") {
        selected()?.let { choices[it] = "" }
        showPicture()
    }
    private var busy = false

    init {
        isOpaque = false
        add(framedScroll(slots).apply { preferredSize = Dimension(275, 290) }, BorderLayout.WEST)
        add(JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            add(caption, BorderLayout.NORTH)
            add(framedScroll(preview))
            add(row(selectFile, default, hide), BorderLayout.SOUTH)
        }, BorderLayout.CENTER)
        add(note("Изменения вступят в силу после «Применить и перезапустить». Генератор прототипов настраивается во вкладке «Изображения»."), BorderLayout.SOUTH)
        slots.addListSelectionListener { if (!it.valueIsAdjusting) showPicture() }
        slots.selectedIndex = 0
    }

    fun value(): Map<ArtworkSlot, String> = choices.toMap()

    private fun selected(): ArtworkSlot? = slots.selectedValue

    private fun showPicture() {
        val slot = selected() ?: return
        val choice = choices[slot]
        caption.text = "${slot.label} · " + when {
            choice == "" -> "фото выключено"
            choice != null -> "своя картинка"
            slot.bundled != null -> "стандартная картинка"
            else -> "без картинки"
        }
        val icon = artwork.picture(slot, choice)?.let { ImageIcon(it.bytes) }?.takeIf { it.iconWidth > 0 }
        preview.icon = icon?.let {
            val scale = minOf(440.0 / it.iconWidth, 230.0 / it.iconHeight, 1.0)
            ImageIcon(it.image.getScaledInstance((it.iconWidth * scale).toInt().coerceAtLeast(1),
                (it.iconHeight * scale).toInt().coerceAtLeast(1), Image.SCALE_SMOOTH))
        }
        preview.text = if (icon == null) "Текст и кнопки будут отправлены обычным сообщением" else ""
        selectFile.isEnabled = !busy
        hide.isEnabled = !busy && (slot.bundled != null && choice != "" || !choice.isNullOrEmpty())
        default.isEnabled = !busy && choice != null
    }

    private fun choose() {
        val slot = selected() ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = "Картинка для Telegram"
            fileFilter = FileNameExtensionFilter("Изображения PNG и JPEG", "png", "jpg", "jpeg")
            isAcceptAllFileFilterUsed = false
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val path = chooser.selectedFile.toPath()
        busy = true
        showPicture()
        object : SwingWorker<String, Unit>() {
            override fun doInBackground() = artwork.importImage(path)
            override fun done() {
                busy = false
                val result = runCatching { get() }
                result.onSuccess { choices[slot] = it }.onFailure {
                    val message = it.cause?.takeIf { cause -> cause is IllegalArgumentException }?.message
                    warn(this@ArtworkEditor, message ?: "Не удалось подготовить картинку. Выберите другой PNG или JPEG.")
                }
                showPicture()
            }
        }.execute()
    }
}
