package com.azarin.typography.desktop

import com.azarin.typography.services.LocalVoiceService
import javax.swing.*

internal class VoiceSettingsPanel(
    initial: VoiceSettings,
    private val service: LocalVoiceService,
    private val feedback: (String) -> Unit
) {
    private val enabledBox = JCheckBox("Включить локальное распознавание голосовых сообщений (Whisper)", initial.enabled)
    private val modelBox = JComboBox(VoiceModelPreset.entries.toTypedArray()).apply {
        selectedItem = initial.model
    }
    private val statusLbl = note(service.statusSummary(initial))
    private val installBtn = action("Установить движок и модель", true) { installModel() }

    val panel: JComponent

    init {
        enabledBox.addActionListener { refreshStatus() }
        modelBox.addActionListener { refreshStatus() }
        panel = scroll(pageBody(card(
            label("Голосовые сообщения (локальный Whisper, как в Hex)", 18f, true),
            Box.createVerticalStrut(6),
            note("Голосовые сообщения клиентов из Telegram и MAX расшифровываются полностью локально на этом компьютере через whisper.cpp — аудио не отправляется в облако."),
            Box.createVerticalStrut(10),
            enabledBox,
            Box.createVerticalStrut(8),
            fields("Локальная модель Whisper" to modelBox),
            Box.createVerticalStrut(8),
            row(installBtn),
            Box.createVerticalStrut(8),
            statusLbl
        )))
    }

    private fun refreshStatus() {
        statusLbl.text = service.statusSummary(settings())
    }

    private fun installModel() {
        val preset = modelBox.selectedItem as VoiceModelPreset
        installBtn.isEnabled = false
        statusLbl.text = "Начинаю установку ${preset.title}…"
        feedback("Скачиваю Whisper (${preset.fileName})…")
        object : SwingWorker<Unit, String>() {
            override fun doInBackground() {
                service.install(preset) { publish(it) }
            }
            override fun process(chunks: List<String>) {
                chunks.lastOrNull()?.let {
                    statusLbl.text = it
                    feedback(it)
                }
            }
            override fun done() {
                installBtn.isEnabled = true
                runCatching { get() }
                    .onSuccess {
                        enabledBox.isSelected = true
                        refreshStatus()
                        feedback("Локальное распознавание речи готово.")
                    }
                    .onFailure {
                        val msg = it.cause?.message ?: "Не удалось скачать Whisper."
                        statusLbl.text = "Ошибка: $msg"
                        feedback(msg)
                        warn(panel, msg)
                    }
            }
        }.execute()
    }

    fun settings(): VoiceSettings = VoiceSettings(
        enabled = enabledBox.isSelected,
        model = modelBox.selectedItem as VoiceModelPreset,
        language = "ru"
    )
}
