package com.azarin.typography.desktop

import com.azarin.typography.bot.MaxBotClient
import javax.swing.*

internal class MaxSettingsPanel(
    initial: MaxBotSettings,
    private val feedback: (String) -> Unit
) {
    private val enabledBox = JCheckBox("Включить приём клиентов из мессенджера MAX (max.ru)", initial.enabled)
    private val tokenField = JPasswordField(initial.token, 32)
    private val apiUrlField = field(initial.apiUrl.ifBlank { "https://platform-api2.max.ru" })
    private val testBtn = action("Проверить токен MAX") { testToken() }
    private val statusLbl = note(if (initial.enabled && initial.token.isNotBlank()) "MAX включён. При запуске бота клиенты MAX будут обслуживаться автоматически." else "MAX выключен. Укажите токен бота MAX и включите галочку.")

    val panel: JComponent = scroll(pageBody(card(
        label("Интеграция с мессенджером MAX (клиенты)", 18f, true),
        Box.createVerticalStrut(6),
        note("Клиенты пишут вашему боту в MAX — получают ту же ИИ-консультацию, расчёт, корзину, согласия, оплату и распознавание голоса. Заявки и диалоги приходят менеджерам в привычный Telegram и в эту панель с пометкой [MAX]."),
        Box.createVerticalStrut(10),
        enabledBox,
        Box.createVerticalStrut(8),
        fields(
            "Токен бота MAX" to tokenField,
            "Адрес MAX Bot API" to apiUrlField
        ),
        Box.createVerticalStrut(8),
        row(testBtn),
        Box.createVerticalStrut(6),
        statusLbl
    )))

    private fun testToken() {
        val tok = String(tokenField.password).trim()
        val url = apiUrlField.text.trim().ifBlank { "https://platform-api2.max.ru" }
        if (tok.isBlank()) {
            warn(panel, "Вставьте токен бота MAX.")
            return
        }
        testBtn.isEnabled = false
        statusLbl.text = "Проверяю подключение к MAX API…"
        feedback("Проверяю токен MAX…")
        object : SwingWorker<String, Unit>() {
            override fun doInBackground(): String {
                val me = MaxBotClient(tok, url).getMe()
                val handle = me.username?.let { " (@$it)" }.orEmpty()
                return "Подключено: ${me.name}$handle (ID ${me.userId})"
            }
            override fun done() {
                testBtn.isEnabled = true
                runCatching { get() }
                    .onSuccess {
                        statusLbl.text = it
                        feedback(it)
                        JOptionPane.showMessageDialog(panel, it, "MAX Bot", JOptionPane.INFORMATION_MESSAGE)
                    }
                    .onFailure {
                        val msg = it.cause?.message ?: "Не удалось подключиться к MAX API."
                        statusLbl.text = "Ошибка: $msg"
                        feedback(msg)
                        warn(panel, msg)
                    }
            }
        }.execute()
    }

    fun settings(): MaxBotSettings = MaxBotSettings(
        enabled = enabledBox.isSelected,
        token = String(tokenField.password).trim(),
        apiUrl = apiUrlField.text.trim().ifBlank { "https://platform-api2.max.ru" }
    )
}
