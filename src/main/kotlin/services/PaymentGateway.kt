package com.azarin.typography.services

import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.PaymentProvider
import com.azarin.typography.desktop.PaymentSettings
import com.azarin.typography.desktop.exec
import com.azarin.typography.desktop.select
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.UUID

internal enum class PaymentStatus { PENDING, PAID, CANCELED }

internal data class CreatedPayment(
    val provider: PaymentProvider,
    val externalId: String,
    val payUrl: String,
    val amountKopecks: Long
)

internal data class TrackedPayment(
    val id: Long,
    val scope: String,
    val orderNumber: Long,
    val orderCode: String,
    val clientId: Long,
    val provider: PaymentProvider,
    val externalId: String,
    val amountKopecks: Long,
    val payUrl: String,
    val status: PaymentStatus
)

internal object PaymentGateway {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = Json { ignoreUnknownKeys = true }

    /** Parses a single concrete price (e.g. "12 500 ₽" or "1250,50") to kopecks. Returns null for ranges. */
    fun parseRublesToKopecks(raw: String?): Long? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        if (Regex("\\d\\s*[-–—]\\s*\\d").containsMatchIn(clean) || clean.contains("от ", ignoreCase = true)) return null
        val match = Regex("([0-9][0-9\\s\\u00A0]*)(?:[.,]([0-9]{1,2}))?").find(clean) ?: return null
        val whole = match.groupValues[1].replace(Regex("[\\s\\u00A0]"), "")
        val frac = match.groupValues[2].padEnd(2, '0')
        val value = runCatching { BigDecimal("$whole.$frac") }.getOrNull() ?: return null
        val kopecks = value.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
        return kopecks.takeIf { it >= 100L }
    }

    fun formatRubles(kopecks: Long): String {
        val rub = BigDecimal(kopecks).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
        return if (kopecks % 100L == 0L) "${kopecks / 100L} ₽" else "${rub.toPlainString()} ₽"
    }

    fun createPayment(settings: PaymentSettings, orderCode: String, orderNumber: Long, amountKopecks: Long, description: String): CreatedPayment {
        settings.validate()
        val amountRub = BigDecimal(amountKopecks).divide(BigDecimal(100), 2, RoundingMode.HALF_UP).toPlainString()
        return when (settings.provider) {
            PaymentProvider.OFF -> error("Приём оплаты выключен.")
            PaymentProvider.YOOKASSA -> createYooKassa(settings, orderCode, amountRub, amountKopecks, description)
            PaymentProvider.TBANK -> createTBank(settings, orderCode, orderNumber, amountKopecks, description)
            PaymentProvider.SBER -> createSber(settings, orderCode, amountKopecks, description)
            PaymentProvider.ROBOKASSA -> createRobokassa(settings, orderNumber, amountRub, amountKopecks, description)
            PaymentProvider.STATIC_LINK -> {
                val url = settings.staticPayUrl
                    .replace("{amount}", amountRub)
                    .replace("{order}", urlEnc(orderCode))
                CreatedPayment(PaymentProvider.STATIC_LINK, "static-$orderNumber-${System.currentTimeMillis()}", url, amountKopecks)
            }
        }
    }

    fun checkStatus(settings: PaymentSettings, payment: TrackedPayment): PaymentStatus {
        if (!settings.isEnabled || settings.provider != payment.provider) return payment.status
        return when (payment.provider) {
            PaymentProvider.OFF, PaymentProvider.STATIC_LINK -> PaymentStatus.PENDING
            PaymentProvider.YOOKASSA -> checkYooKassa(settings, payment.externalId)
            PaymentProvider.TBANK -> checkTBank(settings, payment.externalId)
            PaymentProvider.SBER -> checkSber(settings, payment.externalId)
            PaymentProvider.ROBOKASSA -> checkRobokassa(settings, payment.externalId)
        }
    }

    fun testConfiguration(settings: PaymentSettings): String {
        settings.validate()
        return when (settings.provider) {
            PaymentProvider.OFF -> "Приём оплаты выключен."
            PaymentProvider.STATIC_LINK -> "Ссылка оплаты корректна (${settings.staticPayUrl.take(48)})."
            PaymentProvider.YOOKASSA -> {
                val req = HttpRequest.newBuilder(URI.create("https://api.yookassa.ru/v3/me"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", basicAuth(settings.yookassaShopId, settings.yookassaSecretKey))
                    .GET().build()
                val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
                if (resp.statusCode() in 200..299) "ЮKassa подключена успешно (HTTP ${resp.statusCode()})."
                else error("ЮKassa отклонила ключи (HTTP ${resp.statusCode()}).")
            }
            PaymentProvider.TBANK -> "Т-Банк: параметры и SHA-256 подпись готовы (TerminalKey: ${settings.tbankTerminalKey})."
            PaymentProvider.SBER -> "СберБанк: параметры готовы (${if (settings.testMode) "тестовый" else "боевой"} шлюз)."
            PaymentProvider.ROBOKASSA -> "Робокасса: параметры и подпись ${settings.robokassaHashAlg} готовы (Login: ${settings.robokassaLogin})."
        }
    }

    private fun createYooKassa(s: PaymentSettings, orderCode: String, amountRub: String, kopecks: Long, desc: String): CreatedPayment {
        val body = buildJsonObject {
            putJsonObject("amount") { put("value", amountRub); put("currency", "RUB") }
            put("capture", true)
            putJsonObject("confirmation") { put("type", "redirect"); put("return_url", s.returnUrl.ifBlank { "https://t.me" }) }
            put("description", "$orderCode: ${desc.take(100)}")
        }.toString()
        val req = HttpRequest.newBuilder(URI.create("https://api.yookassa.ru/v3/payments"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", basicAuth(s.yookassaShopId, s.yookassaSecretKey))
            .header("Idempotence-Key", UUID.randomUUID().toString())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) error("ЮKassa вернула HTTP ${resp.statusCode()}.")
        val obj = json.parseToJsonElement(resp.body()).jsonObject
        val id = obj["id"]?.jsonPrimitive?.content ?: error("ЮKassa не вернула id платежа.")
        val url = obj["confirmation"]?.jsonObject?.get("confirmation_url")?.jsonPrimitive?.content
            ?: error("ЮKassa не вернула confirmation_url.")
        return CreatedPayment(PaymentProvider.YOOKASSA, id, url, kopecks)
    }

    private fun checkYooKassa(s: PaymentSettings, paymentId: String): PaymentStatus {
        val req = HttpRequest.newBuilder(URI.create("https://api.yookassa.ru/v3/payments/$paymentId"))
            .timeout(Duration.ofSeconds(12))
            .header("Authorization", basicAuth(s.yookassaShopId, s.yookassaSecretKey))
            .GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) return PaymentStatus.PENDING
        return when (json.parseToJsonElement(resp.body()).jsonObject["status"]?.jsonPrimitive?.content) {
            "succeeded" -> PaymentStatus.PAID
            "canceled" -> PaymentStatus.CANCELED
            else -> PaymentStatus.PENDING
        }
    }

    internal fun tbankToken(fields: Map<String, String>, password: String): String {
        val all = fields.toMutableMap().apply { put("Password", password) }
        val concat = all.keys.sorted().joinToString("") { all[it].orEmpty() }
        return sha256Hex(concat)
    }

    private fun createTBank(s: PaymentSettings, orderCode: String, orderNumber: Long, kopecks: Long, desc: String): CreatedPayment {
        val uniqueOrderId = "${orderCode}-${System.currentTimeMillis() % 100000}"
        val params = linkedMapOf(
            "TerminalKey" to s.tbankTerminalKey.trim(),
            "Amount" to kopecks.toString(),
            "OrderId" to uniqueOrderId,
            "Description" to "$orderCode: ${desc.take(120)}"
        )
        val token = tbankToken(params, s.tbankPassword.trim())
        val body = buildJsonObject {
            put("TerminalKey", params["TerminalKey"]!!)
            put("Amount", kopecks)
            put("OrderId", uniqueOrderId)
            put("Description", params["Description"]!!)
            put("Token", token)
        }.toString()
        val req = HttpRequest.newBuilder(URI.create("https://securepay.tinkoff.ru/v2/Init"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        val obj = json.parseToJsonElement(resp.body()).jsonObject
        if (obj["Success"]?.jsonPrimitive?.booleanOrNull != true) {
            error("Т-Банк: ${obj["Message"]?.jsonPrimitive?.contentOrNull ?: obj["Details"]?.jsonPrimitive?.contentOrNull ?: "ошибка Init"}")
        }
        val id = obj["PaymentId"]?.jsonPrimitive?.content ?: error("Т-Банк не вернул PaymentId.")
        val url = obj["PaymentURL"]?.jsonPrimitive?.content ?: error("Т-Банк не вернул PaymentURL.")
        return CreatedPayment(PaymentProvider.TBANK, id, url, kopecks)
    }

    private fun checkTBank(s: PaymentSettings, paymentId: String): PaymentStatus {
        val params = linkedMapOf("TerminalKey" to s.tbankTerminalKey.trim(), "PaymentId" to paymentId)
        val body = buildJsonObject {
            put("TerminalKey", params["TerminalKey"]!!)
            put("PaymentId", paymentId)
            put("Token", tbankToken(params, s.tbankPassword.trim()))
        }.toString()
        val req = HttpRequest.newBuilder(URI.create("https://securepay.tinkoff.ru/v2/GetState"))
            .timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        val obj = json.parseToJsonElement(resp.body()).jsonObject
        return when (obj["Status"]?.jsonPrimitive?.contentOrNull) {
            "CONFIRMED", "AUTHORIZED" -> PaymentStatus.PAID
            "CANCELED", "REJECTED", "DEADLINE_EXPIRED", "REVERSED", "REFUNDED" -> PaymentStatus.CANCELED
            else -> PaymentStatus.PENDING
        }
    }

    private fun sberBaseUrl(s: PaymentSettings): String = s.sberGatewayUrl.trim().trimEnd('/').ifBlank {
        if (s.testMode) "https://3dsec.sberbank.ru/payment/rest" else "https://securepayments.sberbank.ru/payment/rest"
    }

    private fun createSber(s: PaymentSettings, orderCode: String, kopecks: Long, desc: String): CreatedPayment {
        val uniqueOrder = "${orderCode}-${System.currentTimeMillis() % 100000}"
        val form = formBody(mapOf(
            "userName" to s.sberUserName.trim(),
            "password" to s.sberPassword.trim(),
            "orderNumber" to uniqueOrder,
            "amount" to kopecks.toString(),
            "returnUrl" to s.returnUrl.ifBlank { "https://t.me" },
            "description" to "$orderCode: ${desc.take(120)}"
        ))
        val req = HttpRequest.newBuilder(URI.create("${sberBaseUrl(s)}/register.do"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        val obj = json.parseToJsonElement(resp.body()).jsonObject
        val id = obj["orderId"]?.jsonPrimitive?.contentOrNull
            ?: error("СберБанк: ${obj["errorMessage"]?.jsonPrimitive?.contentOrNull ?: "не вернул orderId"}")
        val url = obj["formUrl"]?.jsonPrimitive?.contentOrNull ?: error("СберБанк не вернул formUrl.")
        return CreatedPayment(PaymentProvider.SBER, id, url, kopecks)
    }

    private fun checkSber(s: PaymentSettings, orderId: String): PaymentStatus {
        val form = formBody(mapOf("userName" to s.sberUserName.trim(), "password" to s.sberPassword.trim(), "orderId" to orderId))
        val req = HttpRequest.newBuilder(URI.create("${sberBaseUrl(s)}/getOrderStatusExtended.do"))
            .timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        val status = json.parseToJsonElement(resp.body()).jsonObject["orderStatus"]?.jsonPrimitive?.intOrNull
        return when (status) {
            2 -> PaymentStatus.PAID
            3, 4, 6 -> PaymentStatus.CANCELED
            else -> PaymentStatus.PENDING
        }
    }

    internal fun robokassaSign(base: String, alg: String): String {
        val md = MessageDigest.getInstance(if (alg.equals("MD5", ignoreCase = true)) "MD5" else "SHA-256")
        return md.digest(base.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun createRobokassa(s: PaymentSettings, orderNumber: Long, amountRub: String, kopecks: Long, desc: String): CreatedPayment {
        val invId = ((orderNumber * 1000L) + (System.currentTimeMillis() % 1000L)).coerceAtMost(Int.MAX_VALUE.toLong()).toString()
        val login = s.robokassaLogin.trim()
        val sig = robokassaSign("$login:$amountRub:$invId:${s.robokassaPassword1.trim()}", s.robokassaHashAlg)
        val testFlag = if (s.testMode) "&IsTest=1" else ""
        val url = "https://auth.robokassa.ru/Merchant/Index.aspx?MerchantLogin=${urlEnc(login)}" +
            "&OutSum=${urlEnc(amountRub)}&InvId=$invId&Description=${urlEnc(desc.take(100))}" +
            "&SignatureValue=$sig$testFlag"
        return CreatedPayment(PaymentProvider.ROBOKASSA, invId, url, kopecks)
    }

    private fun checkRobokassa(s: PaymentSettings, invId: String): PaymentStatus {
        if (s.robokassaPassword2.isBlank()) return PaymentStatus.PENDING
        val login = s.robokassaLogin.trim()
        val sig = robokassaSign("$login:$invId:${s.robokassaPassword2.trim()}", s.robokassaHashAlg)
        val url = "https://auth.robokassa.ru/Merchant/WebService/Service.asmx/OpStateExt" +
            "?MerchantLogin=${urlEnc(login)}&InvoiceID=${urlEnc(invId)}&Signature=$sig"
        val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12)).GET().build()
        val body = http.send(req, HttpResponse.BodyHandlers.ofString()).body()
        val code = Regex("<State>.*?<Code>(\\d+)</Code>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)?.toIntOrNull()
        return when (code) {
            100 -> PaymentStatus.PAID
            10, 60 -> PaymentStatus.CANCELED
            else -> PaymentStatus.PENDING
        }
    }

    private fun basicAuth(user: String, pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("${user.trim()}:${pass.trim()}".toByteArray(Charsets.UTF_8))

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun urlEnc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    private fun formBody(fields: Map<String, String>): String =
        fields.entries.joinToString("&") { "${urlEnc(it.key)}=${urlEnc(it.value)}" }
}

internal class PaymentLedger(private val db: LocalDatabase, private val scope: String) {
    fun record(orderNumber: Long, orderCode: String, clientId: Long, payment: CreatedPayment) {
        db.transaction {
            exec("""INSERT INTO order_payments(scope,order_number,order_code,client_id,provider,external_id,amount_kopecks,pay_url,status,created_at,paid_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,0)""",
                scope, orderNumber, orderCode, clientId, payment.provider.name, payment.externalId,
                payment.amountKopecks, payment.payUrl, PaymentStatus.PENDING.name, System.currentTimeMillis())
        }
    }

    fun pending(): List<TrackedPayment> = db.read {
        select("""SELECT id,scope,order_number,order_code,client_id,provider,external_id,amount_kopecks,pay_url,status
            FROM order_payments WHERE scope=? AND status='PENDING' ORDER BY id DESC LIMIT 30""", scope) {
            TrackedPayment(
                getLong(1), getString(2), getLong(3), getString(4), getLong(5),
                PaymentProvider.valueOf(getString(6)), getString(7), getLong(8), getString(9),
                PaymentStatus.valueOf(getString(10))
            )
        }
    }

    fun markStatus(id: Long, status: PaymentStatus) {
        val paidAt = if (status == PaymentStatus.PAID) System.currentTimeMillis() else 0L
        db.transaction {
            exec("UPDATE order_payments SET status=?, paid_at=CASE WHEN ?>0 THEN ? ELSE paid_at END WHERE id=?",
                status.name, paidAt, paidAt, id)
        }
    }
}
