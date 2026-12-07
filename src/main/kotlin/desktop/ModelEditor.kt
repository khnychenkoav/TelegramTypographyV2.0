package com.azarin.typography.desktop

import javax.swing.*

internal class ModelEditor(
    title: String, initial: ModelSettings, providers: Array<Provider> = Provider.entries.toTypedArray(),
    testLabel: String = "Проверить модель", test: (ModelSettings) -> Unit
) {
    private val provider = JComboBox(providers).apply { selectedItem = initial.provider }
    private val url = field(initial.url)
    private val model = field(initial.model)
    private val timeout = field(initial.timeoutSeconds.takeIf { it > 0 }?.toString().orEmpty()).apply {
        putClientProperty("JTextField.placeholderText", "По умолчанию")
    }
    private val key = JPasswordField(initial.key, 24)
    private val scope = JComboBox(arrayOf("GIGACHAT_API_PERS", "GIGACHAT_API_B2B", "GIGACHAT_API_CORP")).apply {
        selectedItem = initial.scope
    }
    private val certificate = field(initial.certificate)
    private val details = fields("Адрес API" to url, "Имя модели" to model, "Ключ API" to key,
        "Тайм-аут одной попытки, секунд" to timeout)
    private val profile = JComboBox(LocalAiProfile.entries.toTypedArray()).apply {
        selectedItem = LocalAiProfile.entries.firstOrNull { it.name == initial.model } ?: LocalAiProfile.CPU
    }
    private val local = fields("Профиль локальной модели" to profile)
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
        panel.components.firstOrNull { it.name == "certificateButton" }?.isVisible = giga.isVisible
        panel.components.firstOrNull { it.name == "testButton" }?.isVisible = selected != Provider.OFF
    }

    fun value(): ModelSettings {
        if (provider.selectedItem == Provider.BUNDLED) return (profile.selectedItem as LocalAiProfile).settings()
        return ModelSettings(provider.selectedItem as Provider, url.text.trim().trimEnd('/'), model.text.trim(),
        String(key.password).trim(), scope.selectedItem.toString(), certificate.text.trim(),
        timeout.text.trim().let { if (it.isEmpty()) 0 else it.toIntOrNull() ?: -1 })
    }
}
