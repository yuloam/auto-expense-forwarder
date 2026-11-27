package io.openbot.autoexpense

import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.Expense
import io.openbot.autoexpense.domain.ExpenseFilterEngine
import io.openbot.autoexpense.domain.SmsEvent
import io.openbot.autoexpense.domain.Verdict
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.webhook.WebhookEndpoint
import io.openbot.autoexpense.webhook.WebhookOutcome
import io.openbot.autoexpense.webhook.WebhookPayload
import io.openbot.autoexpense.webhook.WebhookProtocol
import io.openbot.autoexpense.webhook.WebhookResult
import io.openbot.autoexpense.webhook.WebhookRetry
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class BatchDeliveryTest {
    private val now = Instant.parse("2026-11-27T02:20:00Z").toEpochMilli()
    private val batchId = "batch_${now}_0123456789abcdef"
    private val protocol = WebhookProtocol()
    private val maus = ProtocolMode.OPENMAUSBOT
    private val legacy = ProtocolMode.OPENBOT_HMAC
    private val sample = Expense(Channel.BANK_SMS, "95588", "95588", "", "工行尾号5983消费35.50元", now)

    @Test fun UT36_standardUsesFixedWindowFromFirstReceipt() {
        val standard = BatchProfile.STANDARD
        for (offset in listOf(0L, 50_000L, 100_000L, 119_999L)) {
            assertEquals(now + 120_000, standard.dueAt(now, now + offset))
        }
    }

    @Test fun UT36_longAndImmediateDeadlines() {
        assertEquals(now + 90_000, BatchProfile.LONG.dueAt(now, now))
        assertEquals(now + 150_000, BatchProfile.LONG.dueAt(now, now + 60_000))
        assertEquals(now + 300_000, BatchProfile.LONG.dueAt(now, now + 240_000))
        assertEquals(now, BatchProfile.IMMEDIATE.dueAt(now, now))
    }

    @Test fun UT37_limitTwentyItems() {
        val items = (1..21).map { WebhookPayload.item(sample, "exp_$it") }
        assertTrue(WebhookPayload.fitsBatch(items.take(20), batchId, now))
        assertFalse(WebhookPayload.fitsBatch(items, batchId, now))
    }

    @Test fun UT37_byteLimitAndValidUtf8() {
        val item = WebhookPayload.item(sample.copy(body = sample.body + "中文🧾".repeat(3000)), "exp_1")
        assertTrue(item.rawText.toByteArray().size in 3_997..4_000)
        assertFalse(item.rawText.contains('\uFFFD'))
        val items = (1..12).map { item.copy(itemId = "exp_$it") }
        assertTrue(WebhookPayload.fitsBatch(items.take(9), batchId, now))
        assertFalse(WebhookPayload.fitsBatch(items, batchId, now))
    }

    @Test fun UT38_batchContractAndTimes() {
        val item = WebhookPayload.item(sample.copy(receivedAt = now - 105_000), "exp_1")
        val body = WebhookPayload.batch(listOf(item), batchId, now).decodeToString()
        val expected = """
            {"type":"expense.batch","occurredAt":"2026-11-27T02:20:00Z","data":{
            "schemaVersion":"2.1","batchId":"$batchId","sentAt":"2026-11-27 10:20:00",
            "itemCount":1,"windowStartAt":"2026-11-27 10:18:15","windowEndAt":"2026-11-27 10:18:15",
            "items":[{"itemId":"exp_1","occurredAt":"2026-11-27T02:18:15Z","sourceType":"sms","sourceLabel":"银行短信",
            "sender":"95588","title":"","receivedAt":"2026-11-27 10:18:15","direction":"OUTFLOW",
            "amountCents":3550,"amountYuan":"35.50","merchant":null,"paymentMethod":"工商银行","cardLast4":"5983",
            "rawText":"工行尾号5983消费35.50元"}]}}
        """.trimIndent().lines().joinToString("")
        assertEquals(expected, body)
        assertEquals("expense.detected", WebhookPayload.eventType(WebhookPayload.transaction(item)))
    }

    @Test fun UT39_extractKnownAuxiliaryFields() {
        val bank = WebhookPayload.item(sample, "exp_1")
        assertEquals("5983", bank.cardLast4)
        assertEquals("工商银行", bank.paymentMethod)
        val wechat = WebhookPayload.item(sample.copy(channel = Channel.WECHAT_PAY, body = "已支付18.50元，收款方：便利蜂"), "exp_2")
        assertEquals("便利蜂", wechat.merchant)
        assertEquals("微信支付", wechat.paymentMethod)
        for (method in listOf("花呗", "余额宝")) {
            val alipay = WebhookPayload.item(sample.copy(channel = Channel.ALIPAY, body = "支付宝$method 支出18.50元"), "exp_3")
            assertEquals("支付宝-$method", alipay.paymentMethod)
        }
    }

    @Test fun UT39_unknownAuxiliaryFieldsStayNull() {
        val unknown = WebhookPayload.item(sample.copy(sourceId = "96888", body = "卡号123456消费12元"), "exp_1")
        assertNull(unknown.merchant)
        assertNull(unknown.paymentMethod)
        assertNull(unknown.cardLast4)
    }

    @Test fun UT40_bearerHeadersAndStableKey() {
        val bytes = WebhookPayload.batch(listOf(WebhookPayload.item(sample, "exp_1")), batchId, now)
        val expected = mapOf("Authorization" to "Bearer mock_token", "Idempotency-Key" to batchId,
            "X-Event-Type" to "expense.batch")
        repeat(2) { assertEquals(expected, protocol.headers(maus, "mock_token", batchId, "expense.batch", bytes)) }
        assertTrue(WebhookProtocol.IDEMPOTENCY_KEY.matches(batchId))
        assertFalse(WebhookProtocol.IDEMPOTENCY_KEY.matches("a".repeat(201)))
    }

    @Test fun UT41_inferUpgradeModeAndRespectSavedChoice() {
        assertEquals(legacy, ProtocolMode.infer(null, ""))
        assertEquals(legacy, ProtocolMode.infer(null, "https://example.invalid/hook"))
        assertEquals(maus, ProtocolMode.infer(null, "https://example.invalid/omb/hooks/wh_demo"))
        assertEquals(legacy, ProtocolMode.infer(legacy.name, ""))
        assertEquals(maus, ProtocolMode.infer(maus.name, ""))
        assertEquals(listOf(legacy, maus), ProtocolMode.entries)
    }

    @Test fun UT42_splitCapabilityAndRejectUnsplitStorageUrl() {
        for (prefix in listOf("", "/omb")) {
            val clean = "https://example.invalid$prefix/hooks/wh_demo"
            val complete = "$clean/whsec_demo%2B1"
            val split = requireNotNull(WebhookEndpoint.split(complete, false))
            assertEquals(clean, split.address)
            assertEquals("whsec_demo+1", split.secret)
            assertTrue(WebhookEndpoint.valid(clean, false, maus))
            assertFalse(WebhookEndpoint.valid(complete, false, maus))
            assertFalse(WebhookEndpoint.valid(complete, false, legacy))
        }
    }

    @Test fun UT43_secureUrlValidation() {
        for (host in listOf("127.0.0.1", "localhost", "10.0.2.2")) {
            val url = "http://$host/hooks/wh_demo"
            assertTrue(WebhookEndpoint.valid(url, true, maus))
            assertFalse(WebhookEndpoint.valid(url, false, maus))
        }
        assertFalse(WebhookEndpoint.valid("http://example.invalid/hooks/wh_demo", true, maus))
        assertFalse(WebhookEndpoint.valid("https://fixture:fixture@example.invalid/hooks/wh_demo", false, maus))
        assertFalse(WebhookEndpoint.valid("https://example.invalid/hooks/wh_demo?q=fixture", false, maus))
        assertFalse(WebhookEndpoint.valid("https://example.invalid/../hooks/wh_demo", false, maus))
        assertFalse(WebhookEndpoint.isLocalHost("https://example.invalid/hooks/wh_demo"))
    }

    @Test fun UT44_retryAfterSecondsDateClampsAndFallback() {
        assertEquals(45L, WebhookRetry.retryAfterSeconds("45", now))
        assertEquals(10L, WebhookRetry.retryAfterSeconds("1", now))
        assertEquals(3600L, WebhookRetry.retryAfterSeconds("99999", now))
        assertEquals(21L, WebhookRetry.retryAfterSeconds("Fri, 27 Nov 2026 02:20:21 GMT", now))
        assertNull(WebhookRetry.retryAfterSeconds("invalid", now))
        assertEquals(65_000L, WebhookRetry.delayMs(WebhookResult.http(429), 2, now, jitterSeconds = 5))
        assertEquals(12_000L, WebhookRetry.delayMs(WebhookResult.http(429, "12"), 5, now))
        assertEquals(60_000L, WebhookRetry.delayMs(WebhookResult.http(503), 2, now))
    }

    @Test fun UT45_classifyServiceStatuses() {
        for (status in listOf(200, 202)) assertEquals(WebhookOutcome.SENT, WebhookResult.http(status).outcome)
        for (status in listOf(400, 404, 405, 410, 413)) assertEquals(WebhookOutcome.FAILED_PERMANENT, WebhookResult.http(status).outcome)
        assertEquals(WebhookOutcome.FAILED_PAUSED, WebhookResult.http(409).outcome)
        assertEquals(WebhookOutcome.TEMPORARY_RATE_LIMIT, WebhookResult.http(429).outcome)
        assertEquals(WebhookOutcome.FAILED_AUTH, WebhookResult.http(401).outcome)
    }

    @Test fun UT46_sensitiveInputsAndConstructedStagePayloads() {
        val engine = ExpenseFilterEngine()
        val variants = listOf("验证码", "校验码", "动态密码", "动态码", "确认码", "授权码", "安全码",
            "登录", "口令", "密码", "o T p", "veri\u200bfication", """\u9a8c\u8bc1\u7801""")
        for (word in variants) {
            val body = "消费35.50元 $word 112233"
            assertEquals(Verdict.BlockedSensitive, engine.classify(SmsEvent("95588", body, now)))
            val item = WebhookPayload.item(sample.copy(body = body), "exp_1")
            assertTrue(WebhookPayload.isSensitive(WebhookPayload.batch(listOf(item), batchId, now)))
        }
    }

    @Test fun UT50_testPayloadKeepsDistinctEventAndMode() {
        val body = WebhookPayload.connectionTest(Instant.ofEpochMilli(now), legacy)
        assertEquals("expense.test", WebhookPayload.eventType(body))
        assertTrue(body.decodeToString().contains(""""protocolMode":"openbot_hmac","appVersion":"2.1""""))
    }
}
