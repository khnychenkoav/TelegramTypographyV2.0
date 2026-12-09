package com.azarin.typography.desktop

import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

internal class PriceEditor(initial: PriceCatalog) : JPanel(BorderLayout(0, 12)) {
    private var source = initial
    private var built = initial.rows().toMutableList()
    private val own = initial.customItems.toMutableList()
    private val units = (initial.customUnits + own.mapNotNull(CustomPriceItem::customUnit))
        .distinctBy { it.name.lowercase() }.toMutableList()

    private val model = Rows()
    private val table = JTable(model).apply { styleTable("Прайс типографии") }
    private val sorter = TableRowSorter(model)
    private val group = JComboBox(arrayOf("Все разделы", "Свои позиции", "Значки", "Цифровая печать", "Материалы", "Работы и наценки"))
    private val search = field().apply {
        columns = 16
        putClientProperty("JTextField.placeholderText", "Поиск по прайсу")
    }
    private val info = label("", 13f, color = muted)
    private val edit = action("Изменить") { editSelected() }
    private val delete = action("Удалить") { removeSelected() }

    init {
        isOpaque = false
        table.rowSorter = sorter
        table.columnModel.getColumn(1).preferredWidth = 350
        table.columnModel.getColumn(4).preferredWidth = 85
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2 && table.rowAtPoint(event.point) >= 0) editSelected()
            }
        })
        table.selectionModel.addListSelectionListener { updateActions() }
        add(column().apply {
            add(row(action("Добавить позицию", true) { editOwn(-1) }, edit, delete,
                action("Единицы измерения") { editUnits() }, action("Сбросить встроенные ставки") { resetRates() }))
            space(6)
            add(row(
                action("Шаблон CSV") { downloadCsvTemplate() },
                action("Экспорт CSV") { exportCsv() },
                action("Импорт CSV") { importCsv() }
            ))
            space(8)
            add(row(group, search, info))
        }, BorderLayout.NORTH)
        add(framedScroll(table), BorderLayout.CENTER)
        add(note("Двойной щелчок открывает редактирование. Примените изменения, чтобы обновить цены в Telegram."), BorderLayout.SOUTH)
        group.addActionListener { filter() }
        search.document.addDocumentListener(onChange(::filter))
        filter()
    }

    private fun updateActions() {
        val index = selected()
        edit.isEnabled = index >= 0
        delete.isEnabled = index >= built.size
    }

    private fun selected() = table.selectedRow.takeIf { it >= 0 }?.let(table::convertRowIndexToModel) ?: -1

    private fun filter() {
        val category = group.selectedItem.toString()
        val query = search.text.trim()
        sorter.rowFilter = object : RowFilter<Rows, Int>() {
            override fun include(entry: Entry<out Rows, out Int>): Boolean =
                (group.selectedIndex == 0 || entry.getStringValue(0) == category) &&
                    (1..3).any { entry.getStringValue(it).contains(query, true) }
        }
        info.text = "Показано ${table.rowCount} из ${model.rowCount}"
        updateActions()
    }

    fun value(): PriceCatalog = source.edit(built).withCustomItems(own).withCustomUnits(units)

    private fun editSelected() {
        val index = selected()
        if (index < 0) return
        if (index >= built.size) {
            editOwn(index - built.size)
            return
        }
        val rate = built[index]
        val price = field(rate.value.replace('.', ','))
        val estimate = JCheckBox("Показывать как ориентир", rate.provisional)
        val label = listOf(rate.name, rate.range).filter(String::isNotBlank).joinToString(" · ")
        val form = column().apply {
            add(note(label))
            if ("prices_by_material" in rate.path) add(note("0 означает, что тариф резки недоступен."))
            space(9)
            add(fields("Значение (${rate.unit})" to price))
            if (rate.document == "materials" || "prices_by_material" in rate.path) add(estimate)
        }
        while (confirm(this, form, "Изменить встроенную ставку")) {
            val changed = rate.copy(value = price.text.trim(), provisional = estimate.isSelected)
            try {
                built[index] = source.edit(listOf(changed)).rows().first { it.document == changed.document && it.path == changed.path }
                model.fireTableRowsUpdated(index, index)
                return
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
    }

    private data class UnitOption(val base: PriceUnit = PriceUnit.PIECE, val custom: CustomPriceUnit? = null) {
        override fun toString() = custom?.name ?: base.label
    }

    private fun editOwn(index: Int) {
        if (index < 0 && own.size >= 100) {
            warn(this, "В прайс можно добавить до 100 своих позиций.")
            return
        }
        val original = own.getOrNull(index) ?: CustomPriceItem("", PriceUnit.PIECE, "")
        val name = field(original.name)
        val price = field(original.price)
        val description = area(original.description)
        val unit = JComboBox<UnitOption>()
        fun fill(selection: UnitOption) {
            val options = PriceUnit.entries.map { UnitOption(it) } + units.map { UnitOption(custom = it) }
            unit.model = DefaultComboBoxModel(options.toTypedArray())
            unit.selectedItem = options.firstOrNull { it.toString() == selection.toString() } ?: options.first()
        }
        fill(UnitOption(original.unit, original.customUnit))
        val choose = row(unit, action("Новая единица") {
            addUnit()?.let { fill(UnitOption(custom = it)) }
        })
        val form = fields("Название для клиентов" to name, "Единица расчёта" to choose,
            "Цена за единицу, ₽" to price, "Описание и условия" to scroll(description))
        while (confirm(this, form, if (index < 0) "Добавить позицию" else "Изменить позицию")) {
            val selected = unit.selectedItem as UnitOption
            val changed = original.copy(name = name.text.trim(), price = price.text.trim(), description = description.text.trim(),
                unit = selected.base, customUnit = selected.custom)
            try {
                changed.validate()
                if (index < 0) {
                    own.add(changed)
                    group.selectedItem = "Свои позиции"
                    search.text = ""
                    model.fireTableDataChanged()
                    val chosen = table.convertRowIndexToView(model.rowCount - 1)
                    if (chosen >= 0) table.setRowSelectionInterval(chosen, chosen)
                } else {
                    own[index] = changed
                    model.fireTableRowsUpdated(built.size + index, built.size + index)
                }
                filter()
                return
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
    }

    private fun addUnit(): CustomPriceUnit? {
        if (units.size >= 50) {
            warn(this, "Можно сохранить до 50 своих единиц.")
            return null
        }
        val name = field().apply { putClientProperty("JTextField.placeholderText", "Например, рулон или упаковка") }
        val whole = JCheckBox("Только целое количество")
        while (confirm(this, fields("Название единицы" to name, "Ввод количества" to whole), "Новая единица измерения")) {
            val unit = CustomPriceUnit(name.text.trim(), whole.isSelected)
            try {
                unit.validate()
                require(units.none { it.name.equals(unit.name, true) }) { "Такая единица уже добавлена." }
                units.add(unit)
                return unit
            } catch (error: IllegalArgumentException) {
                warn(this, error.message.orEmpty())
            }
        }
        return null
    }

    private fun editUnits() {
        val list = JList<String>()
        val body = JPanel(BorderLayout(0, 8)).apply {
            add(note("Свои единицы доступны при создании любой позиции."), BorderLayout.NORTH)
            add(scroll(list).apply { preferredSize = java.awt.Dimension(380, 185) }, BorderLayout.CENTER)
            add(row(action("Добавить единицу", true) {
                addUnit()?.let { list.setListData(units.map(CustomPriceUnit::name).toTypedArray()) }
            }), BorderLayout.SOUTH)
        }
        list.setListData(units.map(CustomPriceUnit::name).toTypedArray())
        JOptionPane.showMessageDialog(this, body, "Единицы измерения", JOptionPane.PLAIN_MESSAGE)
    }

    private fun removeSelected() {
        val index = selected() - built.size
        val item = own.getOrNull(index) ?: return
        if (JOptionPane.showConfirmDialog(this, "Удалить «${item.name}» из прайса?", "Удаление позиции",
                JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            own.removeAt(index)
            model.fireTableDataChanged()
            filter()
        }
    }

    private fun downloadCsvTemplate() {
        val chooser = JFileChooser().apply {
            selectedFile = java.io.File("price-template.csv")
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("CSV таблица", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile.let { if (it.name.endsWith(".csv", true)) it else java.io.File(it.parentFile, "${it.name}.csv") }
        runCatching { PriceCsvCodec.writeUtf8(file.toPath(), PriceCsvCodec.templateCsv()) }
            .onSuccess { JOptionPane.showMessageDialog(this, "Шаблон сохранён: ${file.name}", "Шаблон CSV", JOptionPane.INFORMATION_MESSAGE) }
            .onFailure { warn(this, "Не удалось сохранить шаблон: ${it.message.orEmpty()}") }
    }

    private fun exportCsv() {
        val chooser = JFileChooser().apply {
            selectedFile = java.io.File("pricelist.csv")
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("CSV таблица", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile.let { if (it.name.endsWith(".csv", true)) it else java.io.File(it.parentFile, "${it.name}.csv") }
        runCatching { PriceCsvCodec.writeUtf8(file.toPath(), PriceCsvCodec.exportCsv(value())) }
            .onSuccess { JOptionPane.showMessageDialog(this, "Прайс экспортирован: ${file.name}", "Экспорт CSV", JOptionPane.INFORMATION_MESSAGE) }
            .onFailure { warn(this, "Не удалось экспортировать CSV: ${it.message.orEmpty()}") }
    }

    private fun importCsv() {
        val chooser = JFileChooser().apply {
            fileFilter = javax.swing.filechooser.FileNameExtensionFilter("CSV таблица", "csv")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val text = runCatching { chooser.selectedFile.readText(Charsets.UTF_8) }.getOrElse {
            warn(this, "Не удалось прочитать файл: ${it.message.orEmpty()}"); return
        }
        val (updated, stats) = PriceCsvCodec.importCustomItems(text, own, units)
        own.clear()
        own.addAll(updated)
        model.fireTableDataChanged()
        filter()
        JOptionPane.showMessageDialog(
            this,
            "Импорт завершён.\nДобавлено: ${stats.added}\nОбновлено: ${stats.updated}\nПропущено: ${stats.skipped}",
            "Импорт прайса CSV",
            JOptionPane.INFORMATION_MESSAGE
        )
    }

    private fun resetRates() {
        if (JOptionPane.showConfirmDialog(this, "Подставить ставки из комплекта? Свои позиции и единицы сохранятся.",
                "Сброс встроенных ставок", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            source = PriceCatalog.defaults()
            built = source.rows().toMutableList()
            model.fireTableDataChanged()
            filter()
        }
    }

    private inner class Rows : AbstractTableModel() {
        private val headers = listOf("Раздел", "Позиция", "Диапазон / условия", "Единица", "Цена")
        override fun getRowCount() = built.size + own.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int): String {
            val rate = built.getOrNull(row)
            if (rate != null) return when (column) {
                0 -> rate.group
                1 -> rate.name
                2 -> listOf(rate.range, "Ориентир".takeIf { rate.provisional }.orEmpty()).filter(String::isNotBlank).joinToString(" · ")
                3 -> rate.unit
                else -> if ("prices_by_material" in rate.path && rate.value.toDoubleOrNull() == 0.0) "Не задана" else rate.value.replace('.', ',')
            }
            val item = own[row - built.size]
            return when (column) {
                0 -> "Свои позиции"
                1 -> item.name
                2 -> item.description
                3 -> "${item.unitLabel}"
                else -> item.price.replace('.', ',')
            }
        }
    }
}
