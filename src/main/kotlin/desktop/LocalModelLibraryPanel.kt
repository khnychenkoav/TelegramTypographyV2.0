package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.filechooser.FileNameExtensionFilter

internal class LocalModelLibraryPanel(
    private val library: LocalModelLibrary,
    private val onChanged: () -> Unit = {}
) : JPanel(BorderLayout(8, 8)) {
    private data class Row(val entry: LocalModelEntry) {
        override fun toString(): String = "${entry.title} · ${entry.path}"
    }

    private val entries = DefaultListModel<Row>()
    private val list = JList(entries)
    private val remove = JButton("Убрать из списка")

    init {
        add(JLabel("Свои модели llama.cpp (.gguf)"), BorderLayout.NORTH)
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.visibleRowCount = 3
        add(JScrollPane(list).apply { preferredSize = Dimension(420, 72) }, BorderLayout.CENTER)
        val addModel = JButton("Добавить GGUF…")
        val buttons = JPanel().apply { add(addModel); add(remove) }
        add(buttons, BorderLayout.SOUTH)
        remove.isEnabled = false
        list.addListSelectionListener { remove.isEnabled = list.selectedValue != null }
        addModel.addActionListener {
            val cuda = JCheckBox("CUDA (нужен комплект NVIDIA)")
            val chooser = JFileChooser().apply {
                accessory = JPanel().apply { add(cuda) }
                dialogTitle = "Добавить локальную модель"
                fileFilter = FileNameExtensionFilter("Модели llama.cpp (*.gguf)", "gguf")
                isAcceptAllFileFilterUsed = false
            }
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) withLibrary {
                val entry = library.register(chooser.selectedFile.toPath(), cuda.isSelected)
                reload()
                for (i in 0 until entries.size()) {
                    if (entries.getElementAt(i).entry.id == entry.id) list.selectedIndex = i
                }
                onChanged()
            }
        }
        remove.addActionListener {
            val entry = list.selectedValue?.entry ?: return@addActionListener
            val choice = JOptionPane.showConfirmDialog(this,
                "Убрать «${entry.title}» из списка? Файл останется на диске. Если модель выбрана для одной из ролей, выберите замену.",
                "Убрать модель", JOptionPane.OK_CANCEL_OPTION)
            if (choice == JOptionPane.OK_OPTION) withLibrary {
                if (library.remove(entry.id)) {
                    reload()
                    onChanged()
                }
            }
        }
        withLibrary { reload() }
    }

    private fun reload() {
        val models = library.models()
        entries.clear()
        models.forEach { entries.addElement(Row(it)) }
    }

    private fun withLibrary(action: () -> Unit) {
        try {
            action()
        } catch (error: OperationMessage) {
            JOptionPane.showMessageDialog(this, error.message, "Локальные модели", JOptionPane.ERROR_MESSAGE)
        } catch (_: Exception) {
            JOptionPane.showMessageDialog(this, "Не удалось открыть файл модели или обновить список.",
                "Локальные модели", JOptionPane.ERROR_MESSAGE)
        }
    }
}
