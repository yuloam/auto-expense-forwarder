package io.openbot.autoexpense

import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.DedupWindow
import io.openbot.autoexpense.domain.ExpenseFilterEngine
import io.openbot.autoexpense.domain.FilterSettings
import io.openbot.autoexpense.domain.NotificationEvent
import io.openbot.autoexpense.domain.SmsEvent
import io.openbot.autoexpense.domain.SmsPart
import io.openbot.autoexpense.domain.Verdict
import io.openbot.autoexpense.domain.mergeSmsParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ExpenseFilterTest {
    private val instant = Instant.parse("2026-11-26T12:30:05Z")
    private val now = instant.toEpochMilli()
    private val engine = ExpenseFilterEngine()
    private val wechat = ExpenseFilterEngine.WECHAT_PACKAGE
    private val alipay = ExpenseFilterEngine.ALIPAY_PACKAGE
    private val unmatched = Verdict.IgnoredNotMatched
    private val blocked = Verdict.BlockedSensitive

    private fun sms(sender: String, body: String, settings: FilterSettings = FilterSettings()) =
        engine.classify(SmsEvent(sender, body, now), settings)

    private fun notice(pkg: String, title: String, body: String) =
        NotificationEvent(packageName = pkg, title = title, text = body, receivedAt = now)

    private fun accepted(expected: Channel, verdict: Verdict) {
        assertTrue(verdict is Verdict.Accepted)
        assertEquals(expected, (verdict as Verdict.Accepted).expense.channel)
    }

    @Test fun UT01_icbcSms() =
        accepted(Channel.BANK_SMS, sms("95588", "您尾号5983卡11月26日12:30工商银行支出(消费)35.50元，余额1000.00元。"))

    @Test fun UT02_cmbSms() =
        accepted(Channel.BANK_SMS, sms("95555", "您尾号2205账户11月26日消费人民币128.00元，活期余额2000.00元。"))

    @Test fun UT03_icbcGateway() =
        accepted(Channel.BANK_SMS, sms("+8610698009558801", "您尾号5983卡代扣电费88.50元"))

    @Test fun UT04_cmbGateway() =
        accepted(Channel.BANK_SMS, sms("1065795555", "您账户入账退款20.00元"))

    @Test fun UT05_personalIcBcLookalike() =
        assertEquals(unmatched, sms("13895588000", "今天消费了50元"))

    @Test fun UT06_personalCmbLookalike() =
        assertEquals(unmatched, sms("+8618695555123", "支出100元"))

    @Test fun UT07_bankSmsMarketing() =
        assertEquals(unmatched, sms("95588", "【工商银行】双十一积分兑换好礼，点击查看活动详情"))

    @Test fun UT08_paymentWithCode() =
        assertEquals(blocked, sms("95588", "您正在向XX商户支付100.00元，验证码654321，切勿泄露"))

    @Test fun UT09_multipartCheckedTogether() {
        val first = SmsPart("95555", "您尾号2205正在支付300元给某商户，")
        val last = SmsPart("95555", "动态密码882910，请勿告知他人")
        val other = SmsPart("13800000000", "其它发件人")
        val merged = mergeSmsParts(listOf(first, other, last), now)
        assertEquals(2, merged.size)
        assertEquals(first.body + last.body, merged.first().body)
        assertEquals(blocked, engine.classify(merged.first()))
    }

    @Test fun UT10_whitespaceSplitCode() =
        assertEquals(blocked, sms("95588", "您正在支付50元，验 证 码 445566"))

    @Test fun UT11_englishCaseInsensitive() {
        assertEquals(blocked, sms("95555", "Payment 50 CNY, your oTp is 112233"))
        assertEquals(blocked, sms("95555", "Verification code 998877 for payment"))
    }

    @Test fun UT12_allTwelveHardBlocks() {
        listOf("验证码", "校验码", "动态密码", "动态码", "确认码", "授权码",
            "安全码", "登录", "口令", "密码", "OTP", "verification").forEach {
            assertEquals(it, blocked, sms("95555", "消费50元，$it"))
        }
    }

    @Test fun UT13_cmbApp() =
        accepted(Channel.BANK_APP, engine.classify(notice("cmb.pb", "账户变动通知", "您账户2205于11月26日18:10消费人民币28.00元。")))

    @Test fun UT14_icbcApp() =
        accepted(Channel.BANK_APP, engine.classify(notice("com.icbc", "动账提醒", "尾号5983支出19.90元")))

    @Test fun UT15_bankAppSensitiveBody() =
        assertEquals(blocked, engine.classify(notice("com.icbc", "安全提醒", "您正在支付100元，动态码882910")))

    @Test fun UT16_bankAppSensitiveTitle() =
        assertEquals(blocked, engine.classify(notice("cmb.pb", "登录验证码提醒", "您正在确认支付50元")))

    @Test fun UT17_wechatDirect() =
        accepted(Channel.WECHAT_PAY, engine.classify(notice(wechat, "微信支付", "微信支付凭证：已支付¥18.50，收款方：便利蜂")))

    @Test fun UT18_wechatFolded() =
        accepted(Channel.WECHAT_PAY, engine.classify(notice(wechat, "微信", "[2条]微信支付: 微信支付已支付12.00元")))

    @Test fun UT19_wechatPrivateChat() =
        assertEquals(unmatched, engine.classify(notice(wechat, "张三", "今天中午吃饭我帮你微信支付了35元")))

    @Test fun UT20_wechatPrivateReceiptText() =
        assertEquals(unmatched, engine.classify(notice(wechat, "张三", "微信支付凭证：已支付¥35.00，我刚付了饭钱")))

    @Test fun UT21_wechatGroupTitleAndMetadata() {
        val payment = "微信支付凭证：已支付¥20.00"
        assertEquals(unmatched, engine.classify(notice(wechat, "微信支付交流群", payment)))
        val direct = notice(wechat, "微信支付", payment)
        assertEquals(unmatched, engine.classify(direct.copy(groupConversation = true)))
        assertEquals(unmatched, engine.classify(direct.copy(conversationTitle = "私聊好友")))
    }

    @Test fun UT21B_sameNameFreeText() =
        assertEquals(unmatched, engine.classify(notice(wechat, "微信支付", "我已支付35元")))

    @Test fun UT22_wechatMarketing() =
        assertEquals(unmatched, engine.classify(notice(wechat, "微信支付", "微信支付有优惠，摇一摇领立减金")))

    @Test fun UT23_alipayPayment() =
        accepted(Channel.ALIPAY, engine.classify(notice(alipay, "支付宝通知", "你向星巴克付款成功32.00元")))

    @Test fun UT24_alipaySensitive() =
        assertEquals(blocked, engine.classify(notice(alipay, "安全中心", "您正在登录支付宝并支付，校验码882910")))

    @Test fun UT25_alipayMarketing() =
        assertEquals(unmatched, engine.classify(notice(alipay, "支付宝", "蚂蚁森林能量快成熟啦，快来收取")))

    @Test fun UT26_preciseFingerprintWindow() {
        val dedup = DedupWindow(Clock.fixed(instant, ZoneOffset.UTC))
        assertTrue(dedup.contains(now, dedup.now() + 19_000))
        assertFalse(dedup.contains(now, dedup.now() + 20_000))
        assertFalse(dedup.contains(now, dedup.now() + 21_000))
        val sample = sms("95588", "支出35.50元") as Verdict.Accepted
        val equivalent = sms(" 955-88 ", "  支出35.50元 ") as Verdict.Accepted
        assertEquals(sample.expense.fingerprint(), equivalent.expense.fingerprint())

    }

    @Test fun allNotificationFieldsScannedBeforeChannelOff() {
        val event = notice("cmb.pb", "账户变动", "消费50元")
            .copy(subText = "验\u200B证\uFEFF码778811", bigText = "您已支付50元")
        assertEquals(blocked, engine.classify(event, FilterSettings(enabled = emptySet())))
        assertEquals(blocked, engine.classify(event.copy(subText = "", text = "动态码778811")))
        assertEquals(unmatched, engine.classify(event.copy(groupSummary = true)))
        assertEquals(unmatched, engine.classify(event.copy(ongoing = true)))
    }

    @Test fun extensionsCannotApprovePersonalPhoneOrBypassWechatRules() {
        val filters = FilterSettings(extraBankNumbers = setOf("95533", "13895588000"),
            extraBankPackages = setOf(wechat), extraKeywords = setOf("账单已出"))
        accepted(Channel.BANK_SMS, sms("+86 95533", "账单已出", filters))
        assertEquals(unmatched, sms("13895588000", "账单已出", filters))
        assertEquals(unmatched, engine.classify(notice(wechat, "张三", "账单已出"), filters))
    }

    @Test fun explicitMoneyAndOfficialTitleRequiredForWechat() {
        assertEquals(unmatched, engine.classify(notice(wechat, "", "微信支付凭证：已支付¥20.00")))
        assertEquals(unmatched, engine.classify(notice(wechat, "微信支付", "微信支付凭证：已支付")))
    }
}
