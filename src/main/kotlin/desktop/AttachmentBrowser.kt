package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.*

internal class AttachmentBrowser(private val load: (TelegramAttachment, Path?) -> Path) {
    fun show(owner: JComponent, files: List<TelegramAttachment>) {
        val list = JList(files.toTypedArray()).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            visibleRowCount = 8
        }
        val preview = JLabel("", SwingConstants.CENTER).apply { preferredSize = Dimension(510, 355) }
        val feedback = label("", 13f, color = muted)
        val dialog = JDialog(SwingUtilities.getWindowAncestor(owner), "Вложения Telegram", java.awt.Dialog.ModalityType.APPLICATION_MODAL)
        fun run(task: () -> ImageIcon?, done: (ImageIcon?) -> Unit) {
            feedback.text = "Загружаю…"
            object : SwingWorker<ImageIcon?, Unit>() {
                override fun doInBackground() = task()
                override fun done() {
                    if (!dialog.isDisplayable) return
                    runCatching { get() }.onSuccess {
                        feedback.text = ""
                        done(it)
                    }.onFailure { feedback.text = it.cause?.message ?: "Не удалось открыть вложение." }
                }
            }.execute()
        }
        val save = action("Скачать") {
            val file = list.selectedValue ?: return@action
            val chooser = JFileChooser().apply {
                selectedFile = java.io.File(file.name.substringAfterLast('/').substringAfterLast('\\'))
            }
            if (chooser.showSaveDialog(dialog) == JFileChooser.APPROVE_OPTION) run({
                load(file, chooser.selectedFile.toPath())
                null
            }) { feedback.text = "Файл сохранён." }
        }
        val open = action("Открыть на ПК") {
            val file = list.selectedValue ?: return@action
            run({
                val local = load(file, null)
                val ext = local.fileName.toString().substringAfterLast('.').lowercase()
                val visible = setOf("pdf", "png", "jpg", "jpeg", "webp", "bmp", "gif", "tiff", "tif", "psd", "ai", "cdr", "svg")
                Desktop.getDesktop().open(if (ext in visible) local.toFile() else local.parent.toFile())
                null
            }) { feedback.text = "Открыто на компьютере." }
        }
        val view = action("Предпросмотр") {
            val file = list.selectedValue ?: return@action
            run({ thumbnail(load(file, null)) }) { image ->
                if (list.selectedValue == file) {
                    preview.icon = image
                    preview.text = if (image == null) "Для этого формата используйте «Открыть на ПК»." else ""
                }
            }
        }
        fun selection() {
            val file = list.selectedValue
            preview.icon = null
            preview.text = if (file == null) "Вложения пока отсутствуют." else file.name
            save.isEnabled = file != null
            open.isEnabled = file != null
            view.isEnabled = file?.image == true
        }
        list.addListSelectionListener { if (!it.valueIsAdjusting) selection() }
        dialog.contentPane = JPanel(BorderLayout(8, 8)).apply {
            border = BorderFactory.createEmptyBorder(12, 12, 12, 12)
            add(framedScroll(list).apply { preferredSize = Dimension(240, 250) }, BorderLayout.WEST)
            add(framedScroll(preview), BorderLayout.CENTER)
            add(column().apply { add(row(view, save, open)); add(feedback) }, BorderLayout.SOUTH)
        }
        if (files.isNotEmpty()) list.selectedIndex = 0 else selection()
        dialog.defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    private fun thumbnail(file: Path): ImageIcon? = ImageIO.createImageInputStream(file.toFile())?.use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return@use null
        try {
            reader.input = input
            val ratio = maxOf(1, (reader.getWidth(0) + 479) / 480, (reader.getHeight(0) + 319) / 320)
            val parameters = reader.defaultReadParam.apply { setSourceSubsampling(ratio, ratio, 0, 0) }
            ImageIcon(reader.read(0, parameters))
        } finally {
            reader.dispose()
        }
    }
}
