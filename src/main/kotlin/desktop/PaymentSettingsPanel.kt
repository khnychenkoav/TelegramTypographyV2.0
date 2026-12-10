package com.azarin.typography.desktop

import com.azarin.typography.services.PaymentGateway
import java.awt.CardLayout
import javax.swing.*

internal class PaymentSettingsPanel(
    initial: PaymentSettings,
    private val feedback: (String) -> Unit
) {
    private val providerBox = JComboBox(PaymentProvider.entries.toTypedArray()).apply {
        selectedItem = initial.provider
    }
    private val testMode = JCheckBox("Тестовый режим (песочница шлюза)", initial.testMode)
    private val autoSend = JCheckBox("Автоматически отправлять кнопку оплаты, когда менеджер указал точную цену", initial.autoSendOnEstimate)
    private val returnUrl = field(initial.returnUrl)

    private val yooShop = field(initial.yookassaShopId)
    private val yooKey = JPasswordField(initial.yookassaSecretKey, 28)
    private val tbKey = field(initial.tbankTerminalKey)
    private val tbPass = JPasswordField(initial.tbankPassword, 28)
    private val sberUser = field(initial.sberUserName)
    private val sberPass = JPasswordField(initial.sberPassword, 28)
    private val sberUrl = field(initial.sberGatewayUrl).apply {
        putClientProperty("JTextField.placeholderText", "Пусто — стандартный шлюз Сбера")
    }
    private val roboLogin = field(initial.robokassaLogin)
    private val roboPass1 = JPasswordField(initial.robokassaPassword1, 28)
    private val roboPass2 = JPasswordField(initial.robokassaPassword2, 28)
    private val roboHash = JComboBox(arrayOf("SHA-256", "MD5")).apply {
        selectedItem = if (initial.robokassaHashAlg.equals("MD5", true)) "MD5" else "SHA-256"
    }
    private val staticUrl = field(initial.staticPayUrl).apply {
        putClientProperty("JTextField.placeholderText", "https://qr.nspk.ru/... или https://pay.example.ru/?sum={amount}&order={order}")
    }

    private val cardLayout = CardLayout()
    private val providerCards = JPanel(cardLayout).apply { isOpaque = false }
    private val testBtn = action("Проверить настройки") { runTest() }

    val panel: JComponent

    init {
        providerCards.add(note("Приём оплаты выключен — бот работает в стандартном режиме без выставления счетов."), PaymentProvider.OFF.name)
        providerCards.add(fields("Shop ID (идентификатор магазина)" to yooShop, "Секретный ключ API v3" to yooKey), PaymentProvider.YOOKASSA.name)
        providerCards.add(fields("TerminalKey" to tbKey, "Пароль терминала (Password)" to tbPass), PaymentProvider.TBANK.name)
        providerCards.add(fields("Логин API (userName)" to sberUser, "Пароль API (password)" to sberPass, "Адрес шлюза (необязательно)" to sberUrl), PaymentProvider.SBER.name)
        providerCards.add(fields("MerchantLogin" to roboLogin, "Пароль #1 (для ссылок)" to roboPass1, "Пароль #2 (для проверки статуса)" to roboPass2, "Алгоритм подписи" to roboHash), PaymentProvider.ROBOKASSA.name)
        providerCards.add(fields("Ссылка оплаты / СБП (HTTPS)" to staticUrl), PaymentProvider.STATIC_LINK.name)

        providerBox.addActionListener { syncProviderView() }
        syncProviderView()

        panel = scroll(pageBody(card(
            label("Приём онлайн-оплаты (СБП и банковские карты)", 18f, true),
            Box.createVerticalStrut(6),
            note("Можно полностью выключить или выбрать нужный платёжный сервис. Бот сам выставит счёт клиенту и автоматически проверит статус оплаты в фоне (вебхуки и белый IP не требуются)."),
            Box.createVerticalStrut(10),
            fields(
                "Платёжный сервис" to providerBox,
                "Страница возврата после оплаты" to returnUrl
            ),
            Box.createVerticalStrut(6),
            providerCards,
            Box.createVerticalStrut(8),
            autoSend,
            testMode,
            Box.createVerticalStrut(10),
            row(testBtn)
        )))
    }

    private fun syncProviderView() {
        val p = providerBox.selectedItem as PaymentProvider
        cardLayout.show(providerCards, p.name)
        testBtn.isEnabled = p != PaymentProvider.OFF
        autoSend.isEnabled = p != PaymentProvider.OFF
        testMode.isEnabled = p in setOf(PaymentProvider.SBER, PaymentProvider.ROBOKASSA)
    }

    private fun runTest() {
        val cfg = settings()
        testBtn.isEnabled = false
        feedback("Проверяю настройки оплаты…")
        object : SwingWorker<String, Unit>() {
            override fun doInBackground() = PaymentGateway.testConfiguration(cfg)
            override fun done() {
                testBtn.isEnabled = true
                runCatching { get() }
                    .onSuccess { feedback(it); JOptionPane.showMessageDialog(panel, it, "Оплата", JOptionPane.INFORMATION_MESSAGE) }
                    .onFailure {
                        val msg = it.cause?.message ?: "Ошибка проверки оплаты."
                        feedback(msg)
                        warn(panel, msg)
                    }
            }
        }.execute()
    }

    fun settings(): PaymentSettings = PaymentSettings(
        provider = providerBox.selectedItem as PaymentProvider,
        testMode = testMode.isSelected,
        autoSendOnEstimate = autoSend.isSelected,
        returnUrl = returnUrl.text.trim().ifBlank { "https://t.me" },
        yookassaShopId = yooShop.text.trim(),
        yookassaSecretKey = String(yooKey.password).trim(),
        tbankTerminalKey = tbKey.text.trim(),
        tbankPassword = String(tbPass.password).trim(),
        sberUserName = sberUser.text.trim(),
        sberPassword = String(sberPass.password).trim(),
        sberGatewayUrl = sberUrl.text.trim(),
        robokassaLogin = roboLogin.text.trim(),
        robokassaPassword1 = String(roboPass1.password).trim(),
        robokassaPassword2 = String(roboPass2.password).trim(),
        robokassaHashAlg = roboHash.selectedItem as String,
        staticPayUrl = staticUrl.text.trim()
    )
}
