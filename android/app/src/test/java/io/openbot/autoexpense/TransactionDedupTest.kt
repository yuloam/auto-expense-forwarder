package io.openbot.autoexpense

import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.DedupWindow
import io.openbot.autoexpense.domain.Expense
import io.openbot.autoexpense.domain.TransactionAmount
import io.openbot.autoexpense.domain.TransactionDirection
import io.openbot.autoexpense.webhook.WebhookPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TransactionDedupTest {
    @Test
    fun UT27_amountParsingAndDirection() {
        val outflow = TransactionDirection.OUTFLOW
        val inflow = TransactionDirection.INFLOW
        val positive = mapOf(
            "您尾号5983卡11月26日12:30支出(消费)35.50元，余额1000.00元" to TransactionAmount(3550L, outflow),
            "已支付¥35.5" to TransactionAmount(3550L, outflow),
            "消费人民币1,234.50元" to TransactionAmount(123450L, outflow),
            "入账退款35.50元" to TransactionAmount(3550L, inflow),
            "微信支付凭证：已支付¥35.50，收款方：便利蜂" to TransactionAmount(3550L, outflow),
            "微信支付收款¥35.50" to TransactionAmount(3550L, inflow),
            "微信支付凭证：已支付¥35.50，收款人：甲、收款账户：乙、收款商户：丙、收款单位：丁" to TransactionAmount(3550L, outflow),
            "尾号5983支出，金额明细见 ¥35.50" to TransactionAmount(3550L, outflow),
            "可用额度人民币 ¥9,999.00；消费 ¥35.50" to TransactionAmount(3550L, outflow),
            "消费于11月26日12:30，实付35.50元" to TransactionAmount(3550L, outflow),
            "付款成功，余额宝转出32.00元，账户余额 ¥88.50" to TransactionAmount(3200L, outflow),
            "已支付￥３５．５０" to TransactionAmount(3550L, outflow)
        )
        for ((body, expected) in positive) assertEquals(body, expected, TransactionAmount.extract(body))

        for (body in listOf(
            "您尾号5983卡动账提醒，账户可用余额1000.00元",
            "已消费，当前可用额度为人民币¥2,000.00",
            "消费卡尾号5983，请查看交易详情",
            "您消费于2026-11-26 12:30，请查看详情",
            "入账退款，稍后查看详情",
            "消费0.00元",
            "消费-¥35.50",
            "支出35.567元",
            "扣款9,999,999,999,999,999,999.00元"
        )) assertNull(body, TransactionAmount.extract(body))
    }

    @Test
    fun UT28_sameAmountAcrossChannelsKeepsDistinctFingerprints() {
        val state = SeenExpenses()
        val wechat = expense(Channel.WECHAT_PAY, "微信支付凭证：已支付¥35.50，收款方：便利蜂")
        val sms = expense(Channel.BANK_SMS, "支出(消费)35.50元，余额1000.00元")
        val bank = expense(Channel.BANK_APP, "支出35.5元")
        assertTrue(state.accept(wechat, 0))
        assertTrue(state.accept(sms, 3))
        assertTrue(state.accept(bank, 6))
        assertTrue(state.accept(sms.copy(channel = Channel.BANK_APP), 7))
        assertTrue(state.accept(sms.copy(body = sms.body + "，商户：便利蜂"), 8))
        assertTrue(state.accept(sms.copy(body = sms.body.replace("余额1000", "余额980")), 9))
        assertTrue(state.accept(sms.copy(body = "尾号5983" + sms.body), 10))
    }

    @Test
    fun UT29_sameAmountRefundDoesNotMatchPayment() {
        val state = SeenExpenses()
        assertTrue(state.accept(expense(Channel.WECHAT_PAY, "已支付¥35.50"), 0))
        val refund = expense(Channel.BANK_SMS, "入账退款35.50元")
        assertTrue(state.accept(refund, 20))
        assertTrue(state.accept(expense(Channel.BANK_APP, "退款35.50元"), 21))
    }

    @Test
    fun UT30_differentAmountsDoNotMatch() {
        val state = SeenExpenses()
        assertTrue(state.accept(expense(Channel.WECHAT_PAY, "已支付¥18.50"), 0))
        assertTrue(state.accept(expense(Channel.BANK_SMS, "消费35.50元"), 10))
    }

    @Test
    fun UT47_fourComplementaryItemsSurviveOneBatchAndExactReplayIsDebounced() {
        val state = SeenExpenses()
        val fixtures = listOf(
            expense(Channel.WECHAT_PAY, "微信支付凭证：已支付¥35.50，收款方：便利蜂"),
            expense(Channel.BANK_SMS, "工行尾号5983卡消费35.50元，余额1000.00元").copy(sourceId = "95588"),
            expense(Channel.BANK_APP, "动账提醒：消费35.50元").copy(sourceId = "com.icbc"),
            expense(Channel.BANK_SMS, "工行入账退款35.50元").copy(sourceId = "95588"),
        )
        val accepted = fixtures.filterIndexed { index, item -> state.accept(item, index * 2L) }
        assertEquals(fixtures, accepted)
        assertFalse(state.accept(fixtures.first(), 19))
        assertTrue(state.accept(fixtures.first(), 21))

        val items = accepted.mapIndexed { index, item -> WebhookPayload.item(item, "exp_$index") }
        assertEquals(items.map { it.amountCents }, List(4) { 3550L })
        assertEquals(listOf("OUTFLOW", "OUTFLOW", "OUTFLOW", "INFLOW"), items.map { it.direction })
        assertEquals("便利蜂", items[0].merchant)
        assertEquals("5983", items[1].cardLast4)
        val body = WebhookPayload.batch(items, "batch_fixture", 0).decodeToString()
        assertTrue(body.contains(""""itemCount":4,"""))
        for (item in fixtures) assertTrue(body.contains(item.body))
    }

    private fun expense(channel: Channel, body: String) =
        Expense(channel, channel.name, channel.label, "", body, 0)

    private class SeenExpenses {
        private val anchor = Instant.parse("2026-11-26T12:30:05Z")
        private val firstSeen = mutableMapOf<String, Long>()

        fun accept(expense: Expense, seconds: Long): Boolean {
            val window = DedupWindow(Clock.fixed(anchor.plusSeconds(seconds), ZoneOffset.UTC))
            val now = window.now()
            val fingerprint = expense.fingerprint()
            val seenAt = firstSeen[fingerprint]
            if (seenAt != null && window.contains(seenAt, now)) return false
            firstSeen[fingerprint] = now
            return true
        }
    }
}
