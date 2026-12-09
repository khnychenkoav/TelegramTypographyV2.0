package com.azarin.typography.desktop

import javax.swing.*

private data class LocalModelOption(val id: String, val label: String) {
    override fun toString() = label
}

internal class BundledModelSelector(initial: String, private val library: LocalModelLibrary?) {
    private val choices = JComboBox<LocalModelOption>()
    val field: JComponent get() = choices
    init { refresh(initial) }

    fun value(): String = (choices.selectedItem as? LocalModelOption)?.id ?: LocalAiProfile.CPU.name

    fun refresh(prefer: String = value()) {
        val installed = LocalAiProfile.entries.map { LocalModelOption(it.name, it.title) } +
            runCatching { library?.models().orEmpty() }.getOrDefault(emptyList()).map { LocalModelOption(it.id, it.title) }
        val candidates = if (installed.none { it.id == prefer } && LocalModelLibrary.isRegisteredId(prefer))
            installed + LocalModelOption(prefer, "Файл GGUF недоступен") else installed
        choices.model = DefaultComboBoxModel(candidates.toTypedArray())
        choices.selectedItem = candidates.firstOrNull { it.id == prefer } ?: candidates.first { it.id == LocalAiProfile.CPU.name }
    }

    fun setEnabled(enabled: Boolean) { choices.isEnabled = enabled }
}

internal class ModelEditor(
    title: String, initial: ModelSettings, providers: Array<Provider> = Provider.entries.toTypedArray(),
    testLabel: String = "Проверить модель", private val library: LocalModelLibrary? = null,
    test: (ModelSettings) -> Unit
) {
    private val provider = JComboBox(providers).apply { selectedItem = initial.provider }
    private val url = field(initial.url)
    private val model = field(initial.model)
    private val timeout = field(initial.timeoutSeconds.takeIf { it > 0 }?.toString().orEmpty()).apply {
        putClientProperty("JTextField.placeholderText", "По умолчанию")
    }
    private val temperature = field(initial.temperature?.toString().orEmpty()).apply {
        putClientProperty("JTextField.placeholderText", "По умолчанию (0.3)")
    }
    private val maxTokens = field(initial.maxTokens.takeIf { it > 0 }?.toString().orEmpty()).apply {
        putClientProperty("JTextField.placeholderText", "По умолчанию (1400)")
    }
    private val key = JPasswordField(initial.key, 24)
    private val scope = JComboBox(arrayOf("GIGACHAT_API_PERS", "GIGACHAT_API_B2B", "GIGACHAT_API_CORP")).apply {
        selectedItem = initial.scope
    }
    private val certificate = field(initial.certificate)
    private val fetchModelsButton = action("Список") { fetchModels() }.apply {
        toolTipText = "Загрузить доступные модели с сервера API (/models)"
    }
    private val modelRow = JPanel(java.awt.BorderLayout(6, 0)).apply {
        isOpaque = false
        add(model, java.awt.BorderLayout.CENTER)
        add(fetchModelsButton, java.awt.BorderLayout.EAST)
    }
    private val details = fields("Адрес API" to url, "Имя модели" to modelRow, "Ключ API" to key,
        "Тайм-аут одной попытки, секунд" to timeout, "Температура (0–2)" to temperature, "Максимум токенов" to maxTokens)
    private val profile = BundledModelSelector(initial.model, library)
    private val local = fields("Профиль локальной модели" to profile.field)
    private val giga = fields("Тип доступа GigaChat" to scope, "Файл сертификата (при необходимости)" to certificate)
    val panel = card(label(title, 19f, true), Box.createVerticalStrut(12), fields("Провайдер" to provider), details,
        local, giga, row(action("Выбрать сертификат") {
            val chooser = JFileChooser()
            if (chooser.showOpenDialog(provider) == JFileChooser.APPROVE_OPTION) certificate.text = chooser.selectedFile.path
        }).apply { name = "certificateButton" }, row(action(testLabel) { test(value()) }).apply {
            name = "testButton"
        })

    init {
        var previous = initial.provider
        provider.addActionListener {
            val selected = provider.selectedItem as Provider
            if (selected != previous) {
                url.text = selected.defaultUrl()
                key.text = ""
                model.text = ""
                previous = selected
            }
            update()
        }
        update()
    }

    private fun update() {
        val selected = provider.selectedItem as Provider
        details.isVisible = selected != Provider.OFF && selected != Provider.BUNDLED
        local.isVisible = selected == Provider.BUNDLED
        giga.isVisible = selected == Provider.GIGA
        fetchModelsButton.isVisible = selected !in setOf(Provider.OFF, Provider.BUNDLED, Provider.GIGA)
        panel.components.firstOrNull { it.name == "certificateButton" }?.isVisible = giga.isVisible
        panel.components.firstOrNull { it.name == "testButton" }?.isVisible = selected != Provider.OFF
    }

    private fun fetchModels() {
        val draft = value().copy(model = model.text.trim().ifBlank { "probe" })
        try {
            draft.validate()
        } catch (error: IllegalArgumentException) {
            warn(panel, error.message.orEmpty())
            return
        }
        fetchModelsButton.isEnabled = false
        fetchModelsButton.text = "…"
        object : SwingWorker<List<String>, Unit>() {
            override fun doInBackground(): List<String> =
                com.azarin.typography.services.HttpModelService(draft).listModels()
            override fun done() {
                fetchModelsButton.isEnabled = true
                fetchModelsButton.text = "Список"
                val list = runCatching { get() }.getOrElse { failure ->
                    warn(panel, failure.cause?.message ?: "Не удалось загрузить список моделей с сервера.")
                    return
                }
                if (list.isEmpty()) {
                    warn(panel, "Сервер не вернул список моделей.")
                    return
                }
                val current = list.firstOrNull { it == model.text.trim() } ?: list.first()
                val chosen = JOptionPane.showInputDialog(
                    panel, "Доступные модели (${list.size}):", "Выбор модели",
                    JOptionPane.PLAIN_MESSAGE, null, list.toTypedArray(), current
                ) as? String
                if (chosen != null) model.text = chosen
            }
        }.execute()
    }

    fun refreshLocalModels() = profile.refresh()

    fun value(): ModelSettings {
        if (provider.selectedItem == Provider.BUNDLED) return ModelSettings(Provider.BUNDLED, model = profile.value())
        val temp = temperature.text.trim().replace(',', '.').let {
            if (it.isEmpty()) null else it.toDoubleOrNull() ?: Double.NaN
        }
        val tokens = maxTokens.text.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull() ?: -1 }
        return ModelSettings(provider.selectedItem as Provider, url.text.trim().trimEnd('/'), model.text.trim(),
            String(key.password).trim(), scope.selectedItem.toString(), certificate.text.trim(),
            timeout.text.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull() ?: -1 },
            temperature = temp, maxTokens = tokens)
    }
}
