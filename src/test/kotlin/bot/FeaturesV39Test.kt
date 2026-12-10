package com.azarin.typography.bot

import com.azarin.typography.desktop.*
import com.azarin.typography.services.*
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class FeaturesV39Test {

    @Test
    fun `payment price parsing handles exact sums and rejects ranges`() {
        assertEquals(4_000_000L, PaymentGateway.parseRublesToKopecks("40000"))
        assertEquals(1_250_000L, PaymentGateway.parseRublesToKopecks("12 500 ₽"))
        assertEquals(125_050L, PaymentGateway.parseRublesToKopecks("1250,50"))
        assertNull(PaymentGateway.parseRublesToKopecks("15000–50000"))
        assertNull(PaymentGateway.parseRublesToKopecks("от 15000"))
        assertEquals("40000 ₽", PaymentGateway.formatRubles(4_000_000L))
    }

    @Test
    fun `tbank sha256 token sorts root keys including password`() {
        val tok = PaymentGateway.tbankToken(
            mapOf("TerminalKey" to "TBankTest", "Amount" to "10000", "OrderId" to "AZ-1"),
            "secret"
        )
        assertEquals(64, tok.length)
        val same = PaymentGateway.tbankToken(
            mapOf("OrderId" to "AZ-1", "TerminalKey" to "TBankTest", "Amount" to "10000"),
            "secret"
        )
        assertEquals(tok, same)
    }

    @Test
    fun `robokassa and static payment link generation`() {
        val robo = PaymentGateway.createPayment(
            PaymentSettings(provider = PaymentProvider.ROBOKASSA, robokassaLogin = "shop1", robokassaPassword1 = "pass1", testMode = true),
            "AZ-000042", 42L, 250_000L, "Визитки 500 шт"
        )
        assertTrue(robo.payUrl.contains("MerchantLogin=shop1"))
        assertTrue(robo.payUrl.contains("OutSum=2500.00"))
        assertTrue(robo.payUrl.contains("IsTest=1"))
        assertTrue(robo.payUrl.contains("SignatureValue="))

        val stat = PaymentGateway.createPayment(
            PaymentSettings(provider = PaymentProvider.STATIC_LINK, staticPayUrl = "https://pay.example.ru/?sum={amount}&id={order}"),
            "AZ-000042", 42L, 100_000L, "Буклеты"
        )
        assertEquals("https://pay.example.ru/?sum=1000.00&id=AZ-000042", stat.payUrl)
    }

    @Test
    fun `payment ledger persists pending and paid transitions`(@TempDir dir: Path) {
        LocalDatabase(dir.resolve("test.db")).use { db ->
            val ledger = PaymentLedger(db, "bot1")
            ledger.record(10L, "AZ-000010", 555L, CreatedPayment(PaymentProvider.YOOKASSA, "yk-1", "https://pay/1", 50_000L))
            val pending = ledger.pending()
            assertEquals(1, pending.size)
            assertEquals("yk-1", pending.first().externalId)
            ledger.markStatus(pending.first().id, PaymentStatus.PAID)
            assertTrue(ledger.pending().isEmpty())
        }
    }

    @Test
    fun `max bot client parses updates and builds inline keyboard json`() {
        val client = MaxBotClient("test-token")
        val chatId = chatIdFromMaxUser(123456L)
        assertTrue(isMaxChat(chatId))
        assertEquals(123456L, maxUserIdFromChat(chatId))
        assertFalse(isMaxChat(123456789L))

        val sample = """
            {
              "marker": 999888,
              "updates": [
                {"update_type": "bot_started", "chat_id": 50, "user": {"user_id": 10, "name": "Иван"}},
                {"update_type": "message_created", "message": {
                  "sender": {"user_id": 10, "name": "Иван"},
                  "recipient": {"chat_id": 50},
                  "body": {"text": "Нужны визитки", "attachments": [{"type": "audio", "payload": {"url": "https://cdn/a.ogg"}}]}
                }},
                {"update_type": "message_callback", "callback": {
                  "callback_id": "cb1", "payload": "max:cart",
                  "user": {"user_id": 10, "name": "Иван"},
                  "message": {"recipient": {"chat_id": 50}}
                }}
              ]
            }
        """.trimIndent()
        val batch = client.parseUpdatesBatch(sample)
        assertEquals(999888L, batch.marker)
        assertEquals(3, batch.updates.size)
        assertTrue(batch.updates[0] is MaxUpdate.BotStarted)
        val msg = batch.updates[1] as MaxUpdate.MessageCreated
        assertEquals("Нужны визитки", msg.text)
        assertEquals("audio", msg.attachments.first().type)
        val cb = batch.updates[2] as MaxUpdate.MessageCallback
        assertEquals("max:cart", cb.payload)

        val outJson = client.buildMessageJson("Меню", listOf(
            listOf(MaxButton("Корзина", "max:cart"), MaxButton("Оплатить", url = "https://pay.ru"))
        ))
        assertTrue(outJson.contains("\"inline_keyboard\""))
        assertTrue(outJson.contains("\"type\":\"callback\""))
        assertTrue(outJson.contains("\"type\":\"link\""))
    }

    @Test
    fun `voice wav header and backward compatible settings`() {
        val wav = LocalVoiceService.wrapPcmAsWav(ByteArray(320), 16000, 1)
        assertEquals(364, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))

        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(AppSettings.serializer(), """{"shop":"Тест"}""")
        assertEquals(PaymentProvider.OFF, decoded.payment.provider)
        assertFalse(decoded.voice.enabled)
        assertFalse(decoded.maxBot.enabled)
        assertEquals(30, decoded.slaAlertMinutes)
        assertTrue(decoded.quickReplies.isNotEmpty())
        decoded.validate()
    }

    @Test
    fun `audit fixes for quote acceptance, design texture revision, and searchable vector pdf`() {
        assertTrue(acceptsQuote("Да, подходит, 100% берём, ничего не меняем"))
        assertFalse(acceptsQuote("Нет, слишком дорого, давайте 500 штук"))
        assertTrue(looksLikeImageRevision("Сделай фон как крафт-бумага"))
        assertFalse(looksLikeImageRevision("Сколько стоит печать на мелованной бумаге?"))

        val pdf = ChatPdfExporter.render(
            "Диалог · AZ-000042",
            "Клиент: Иван",
            listOf(
                ChatMessage(System.currentTimeMillis(), ChatAuthor.CLIENT, "Нужно 500 визиток"),
                ChatMessage(System.currentTimeMillis(), ChatAuthor.OPERATOR, "Итого 2500 ₽", managerName = "Менеджер")
            )
        )
        val header = String(pdf, 0, 5, Charsets.ISO_8859_1)
        assertEquals("%PDF-", header)
        val rawText = String(pdf, Charsets.ISO_8859_1)
        assertFalse(rawText.contains("/DCTDecode"), "PDF should be real vector text, not raster JPEG")
    }
}
