package io.openbot.autoexpense

import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.Expense
import io.openbot.autoexpense.webhook.WebhookClient
import io.openbot.autoexpense.webhook.WebhookEndpoint
import io.openbot.autoexpense.webhook.WebhookOutcome
import io.openbot.autoexpense.webhook.WebhookPayload
import io.openbot.autoexpense.webhook.WebhookProtocol
import io.openbot.autoexpense.webhook.WebhookResult
import io.openbot.autoexpense.webhook.WebhookRetry
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WebhookProtocolTest {
    private val sampleAt = Instant.parse("2026-11-26T18:30:00.750Z")
    private val testOnlySecret = "test-signing-secret-v12"

    @Test fun UT31_officialHmacTestVectors() {
        val protocol = protocolAt(Instant.ofEpochSecond(1764181800))
        val id = "evt_20261126_001"
        val ascii = """{"type":"expense.test","occurredAt":"2026-11-26T18:30:00Z","data":{"message":"connectivity_check"}}"""
            .toByteArray(Charsets.UTF_8)
        val chinese = """{"type":"expense.detected","occurredAt":"2026-11-26T18:30:00Z","data":{"sourceType":"wechat_pay","amountCents":3550,"rawText":"已支付¥35.50"}}"""
            .toByteArray(Charsets.UTF_8)
        assertEquals(99, ascii.size)
        assertEquals(146, chinese.size)
        assertEquals("sha256=ee1c1a7c4ec1d8091eb10008e56efd60f7c54fae1f3fd1e18ad6f493d89c51ad",
            protocol.sign(testOnlySecret, id, ascii).signature)
        assertEquals("sha256=be01487930a7c7d8a3fe81d8cc4c418687265aeafa50d6386f4d2fbcc42d4cf6",
            protocol.sign(testOnlySecret, id, chinese).signature)
    }

    @Test fun UT32_sameDeliveryAndBytesResignedWithCurrentTime() {
        val initial = protocolAt(sampleAt)
        val twoHoursLater = protocolAt(sampleAt.plusSeconds(7200))
        val id = initial.deliveryId()
        val body = requireNotNull(WebhookPayload.transaction(sample(Channel.WECHAT_PAY)))
        val copy = body.copyOf()
        val first = initial.sign(testOnlySecret, id, body)
        val retry = twoHoursLater.sign(testOnlySecret, id, body)
        assertTrue(id.startsWith("exp_"))
        assertTrue(initial.deliveryId(test = true).startsWith("test_"))
        assertTrue(WebhookProtocol.DELIVERY_ID.matches(id))
        assertTrue(WebhookProtocol.DELIVERY_ID.matches("a-z_.:9"))
        assertFalse(WebhookProtocol.DELIVERY_ID.matches(":abc"))
        assertFalse(WebhookProtocol.DELIVERY_ID.matches("a".repeat(257)))
        assertEquals(first.deliveryId, retry.deliveryId)
        assertTrue(copy.contentEquals(body))
        assertEquals(7200, retry.timestamp.toLong() - first.timestamp.toLong())
        assertNotEquals(first.signature, retry.signature)
        assertEquals(retry, twoHoursLater.sign(testOnlySecret, id, copy))
    }

    @Test fun UT33_legacyFieldsAndSafeUtf8Truncation() {
        val sourceTypes = mapOf(Channel.BANK_SMS to "sms", Channel.BANK_APP to "bank_app",
            Channel.WECHAT_PAY to "wechat_pay", Channel.ALIPAY to "alipay")
        val sourceLabels = mapOf(Channel.BANK_SMS to "银行短信", Channel.BANK_APP to "银行App动账",
            Channel.WECHAT_PAY to "微信支付通知", Channel.ALIPAY to "支付宝消费通知")
        for (channel in Channel.entries) {
            val expense = sample(channel)
            val payload = requireNotNull(WebhookPayload.transaction(expense)).toString(Charsets.UTF_8)
            assertTrue(payload.startsWith("""{"type":"expense.detected","occurredAt":"2026-11-26T18:30:00Z","data":{"itemId":"""))
            assertTrue(payload.contains(""""sourceType":"${sourceTypes[channel]}","sourceLabel":"${sourceLabels[channel]}","sender":"${expense.sourceName}","title":"${expense.title}","receivedAt":"2026-11-27 02:30:00","direction":"OUTFLOW","amountCents":3550"""))
            assertTrue(payload.endsWith(""""rawText":"已支付¥35.50"}}"""))
        }
        assertEquals(
            """{"type":"expense.test","occurredAt":"2026-11-26T18:30:00Z","data":{"message":"connectivity_check","sentAt":"2026-11-27 02:30:00","protocolMode":"openbot_hmac","appVersion":"2.1"}}""",
            WebhookPayload.connectionTest(sampleAt).toString(Charsets.UTF_8)
        )
        val special = sample(Channel.BANK_APP).copy(body = "动账\n\t\"\\\u0001", title = "标题\"")
        val escaped = requireNotNull(WebhookPayload.transaction(special)).toString(Charsets.UTF_8)
        assertTrue(escaped.contains(""""title":"标题\"""""))
        assertTrue(escaped.contains(""""rawText":"动账\n\t\"\\\u0001""""))
        val long = sample(Channel.BANK_SMS).copy(body = "退款35.50元" + "退款🧾".repeat(9000))
        val bounded = requireNotNull(WebhookPayload.transaction(long))
        assertTrue(bounded.size in 4_000..4_600)
        val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bounded)).toString()
        assertTrue(decoded.contains(""""rawText":"退款35.50元退款🧾"""))
        assertTrue(decoded.endsWith("\"}}"))
        assertFalse(decoded.contains('\uFFFD'))
    }

    @Test fun UT34_classifiesHttpAndCapsRetryBudget() {
        val outcomes = mapOf(
            200 to WebhookOutcome.SENT, 202 to WebhookOutcome.SENT, 401 to WebhookOutcome.FAILED_AUTH,
            400 to WebhookOutcome.FAILED_PERMANENT, 404 to WebhookOutcome.FAILED_PERMANENT,
            413 to WebhookOutcome.FAILED_PERMANENT, 500 to WebhookOutcome.TEMPORARY,
            503 to WebhookOutcome.TEMPORARY, 599 to WebhookOutcome.TEMPORARY
        )
        for ((code, outcome) in outcomes) assertEquals(outcome, WebhookResult.http(code).outcome)
        val started = sampleAt.toEpochMilli()
        val limit = started + 86_400_000L
        assertEquals(30L, WebhookRetry.INITIAL_DELAY_SECONDS)
        assertTrue(WebhookRetry.canRetry(14, started, limit - 1))
        assertTrue(WebhookRetry.canSend(15, started, limit - 1))
        assertFalse(WebhookRetry.canRetry(15, started, limit - 1))
        assertFalse(WebhookRetry.canSend(16, started, limit - 1))
        assertFalse(WebhookRetry.canSend(0, started, limit))
    }

    @Test fun UT35_secondGateAndReleaseUrlPolicyPreventConnections() {
        assertTrue(WebhookEndpoint.valid("https://webhook.example.invalid/hook", allowLocalTest = false))
        assertTrue(WebhookEndpoint.valid("http://10.0.2.2:8080/hook", allowLocalTest = true))
        assertFalse(WebhookEndpoint.valid("http://10.0.2.2:8080/hook", allowLocalTest = false))
        assertFalse(WebhookEndpoint.valid("http://10.0.2.2.example.invalid/hook", allowLocalTest = true))
        assertFalse(WebhookEndpoint.valid("http://10.0.2.2@webhook.example.invalid/hook", allowLocalTest = true))
        assertFalse(WebhookEndpoint.valid("https://webhook.example.invalid/hook#fragment", allowLocalTest = false))

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { sink ->
            sink.soTimeout = 250
            val url = "http://127.0.0.1:${sink.localPort}/hook"
            val client = WebhookClient(allowLocalTest = true)
            val release = WebhookClient(allowLocalTest = false)
            val secret = "test-only-local-webhook-secret"
            for (sample in listOf("验\\t证\\u200B码", "veri\\nfication", "验证码")) {
                val unsafe = """{"rawText":"消费35元 $sample 654321"}""".toByteArray(Charsets.UTF_8)
                assertEquals(WebhookOutcome.BLOCKED, client.send(url, secret, "test_1", unsafe).outcome)
            }
            assertEquals(WebhookOutcome.CONFIGURATION,
                release.send(url, secret, "test_2", WebhookPayload.connectionTest(sampleAt)).outcome)
            assertThrows(SocketTimeoutException::class.java) { sink.accept().close() }
        }
    }

    private fun sample(channel: Channel): Expense {
        val name = when (channel) {
            Channel.BANK_SMS -> "95588"
            Channel.BANK_APP -> "招商银行"
            Channel.WECHAT_PAY -> "微信"
            Channel.ALIPAY -> "支付宝"
        }
        return Expense(channel, name, name, if (channel == Channel.BANK_SMS) "" else "交易提醒",
            "已支付¥35.50", sampleAt.toEpochMilli())
    }

    private fun protocolAt(at: Instant) = WebhookProtocol(Clock.fixed(at, ZoneOffset.UTC))
}
