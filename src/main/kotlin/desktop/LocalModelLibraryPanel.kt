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
import javax.swing.SwingWorker
import javax.swing.filechooser.FileNameExtensionFilter

internal class LocalModelLibraryPanel(
    private val library: LocalModelLibrary,
    private val cuda: CudaAddon,
    private val onChanged: () -> Unit = {}
) : JPanel(BorderLayout(8, 8)) {
    private data class Row(val entry: LocalModelEntry) {
        override fun toString(): String = "${entry.title} · ${entry.path}"
    }

    private val entries = DefaultListModel<Row>()
    private val list = JList(entries)
    private val remove = JButton("Убрать из списка")
    private val cudaStatus = JLabel()
    private val installCuda = JButton("Установить CUDA из ZIP…")

    init {
        add(JLabel("Свои модели llama.cpp (.gguf)"), BorderLayout.NORTH)
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.visibleRowCount = 3
        add(JScrollPane(list).apply { preferredSize = Dimension(420, 72) }, BorderLayout.CENTER)
        val addModel = JButton("Добавить GGUF…")
        val download = JButton("Скачать модель…")
        val buttons = JPanel().apply { add(download); add(addModel); add(remove) }
        add(JPanel(BorderLayout(6, 6)).apply {
            add(buttons, BorderLayout.NORTH)
            add(JPanel(BorderLayout(6, 0)).apply {
                add(cudaStatus, BorderLayout.CENTER)
                add(installCuda, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        remove.isEnabled = false
        list.addListSelectionListener { remove.isEnabled = list.selectedValue != null }
        download.addActionListener {
            val profiles = LocalModelLibrary.downloadable()
            val profile = JOptionPane.showInputDialog(this,
                "Модель сохранится на этом ПК. Размер: 429 МБ для 0.6B или 1,28 ГБ для 1.7B.",
                "Скачать локальную модель", JOptionPane.PLAIN_MESSAGE, null, profiles, profiles.first()
            ) as? LocalAiProfile ?: return@addActionListener
            download.isEnabled = false
            download.text = "Скачивается…"
            object : SwingWorker<LocalModelEntry, Unit>() {
                override fun doInBackground() = library.download(profile)
                override fun done() {
                    download.isEnabled = true
                    download.text = "Скачать модель…"
                    withLibrary { select(get()) }
                }
            }.execute()
        }
        addModel.addActionListener {
            val cudaBox = JCheckBox("CUDA (нужен комплект NVIDIA)")
            val moeBox = JCheckBox("MoE: эксперты в ОЗУ")
            moeBox.isEnabled = false
            cudaBox.addActionListener { moeBox.isEnabled = cudaBox.isSelected }
            val chooser = JFileChooser().apply {
                accessory = JPanel().apply { add(cudaBox); add(moeBox) }
                dialogTitle = "Добавить локальную модель"
                fileFilter = FileNameExtensionFilter("Модели llama.cpp (*.gguf)", "gguf")
                isAcceptAllFileFilterUsed = false
            }
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) withLibrary {
                select(library.register(chooser.selectedFile.toPath(), cudaBox.isSelected, moeBox.isSelected))
            }
        }
        installCuda.addActionListener {
            val chooser = JFileChooser().apply {
                dialogTitle = "Дополнение CUDA"
                fileFilter = FileNameExtensionFilter("Дополнение CUDA ZIP", "zip")
            }
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return@addActionListener
            installCuda.isEnabled = false
            installCuda.text = "Устанавливаю…"
            object : SwingWorker<Unit, Unit>() {
                override fun doInBackground() {
                    runCatching { cuda.importZip(chooser.selectedFile.toPath()) }
                        .onFailure { error ->
                            javax.swing.SwingUtilities.invokeLater {
                                JOptionPane.showMessageDialog(this@LocalModelLibraryPanel,
                                    error.message ?: "Не удалось установить CUDA-дополнение.",
                                    "Дополнение CUDA", JOptionPane.ERROR_MESSAGE)
                            }
                        }
                }
                override fun done() {
                    installCuda.isEnabled = true
                    installCuda.text = "Установить CUDA из ZIP…"
                    refreshCuda()
                    if (cuda.installed()) onChanged()
                }
            }.execute()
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
        refreshCuda()
        withLibrary { reload() }
    }

    private fun refreshCuda() {
        cudaStatus.text = if (cuda.installed()) "CUDA-движок установлен"
            else "CUDA-движок не установлен — профили NVIDIA недоступны"
    }

    private fun select(entry: LocalModelEntry) {
        reload()
        val index = (0 until entries.size()).firstOrNull { entries.getElementAt(it).entry.id == entry.id }
        if (index != null) list.selectedIndex = index
        onChanged()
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
            JOptionPane.showMessageDialog(this, "Не удалось скачать или открыть модель. Проверьте подключение и свободное место.",
                "Локальные модели", JOptionPane.ERROR_MESSAGE)
        }
    }
}
