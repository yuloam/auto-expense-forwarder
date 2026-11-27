package io.openbot.autoexpense.domain

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Clock

enum class Channel(val label: String, val settingsLabel: String) {
    BANK_SMS("银行短信", "银行动账短信"),
    BANK_APP("银行App动账", "银行 App 动账推送"),
    WECHAT_PAY("微信支付通知", "微信支付通知"),
    ALIPAY("支付宝消费通知", "支付宝消费通知")
}

data class SmsEvent(val sender: String, val body: String, val receivedAt: Long)
data class SmsPart(val sender: String, val body: String)

fun mergeSmsParts(parts: List<SmsPart>, receivedAt: Long): List<SmsEvent> =
    parts.groupBy { it.sender }.map { (sender, fragments) ->
        SmsEvent(sender, fragments.joinToString("") { it.body }, receivedAt)
    }

data class NotificationEvent(
    val packageName: String,
    val title: String,
    val subText: String = "",
    val text: String = "",
    val bigText: String = "",
    val receivedAt: Long,
    val groupSummary: Boolean = false,
    val ongoing: Boolean = false,
    val appName: String = packageName,
    val groupConversation: Boolean = false,
    val conversationTitle: String = ""
) {
    val body get() = bigText.ifBlank { text }
}

data class FilterSettings(
    val enabled: Set<Channel> = Channel.entries.toSet(),
    val extraBankNumbers: Set<String> = emptySet(),
    val extraBankPackages: Set<String> = emptySet(),
    val extraKeywords: Set<String> = emptySet()
)

object SafetyGate {
    private val keywords = listOf(
        "验证码", "校验码", "动态密码", "动态码", "确认码", "授权码", "安全码",
        "登录", "口令", "密码", "OTP", "verification"
    )

    private val jsonEscape = Regex("""\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4})""")

    fun blocks(text: String): Boolean {
        if (matches(text)) return true
        val decoded = unescape(text)
        return matches(decoded) || (decoded != text && matches(unescape(decoded)))
    }

    private fun unescape(text: String): String = jsonEscape.replace(text) { match ->
        when (val escape = match.value[1]) {
            'u' -> match.value.substring(2).toInt(16).toChar().toString()
            'b' -> "\b"
            'f' -> "\u000C"
            'n' -> "\n"
            'r' -> "\r"
            't' -> "\t"
            else -> escape.toString()
        }
    }

    private fun matches(text: String): Boolean {
        val compact = text.filterNot { it.isWhitespace() || Character.isSpaceChar(it) || Character.getType(it) == Character.FORMAT.toInt() }
        return keywords.any { text.contains(it, ignoreCase = true) || compact.contains(it, ignoreCase = true) }
    }
}

data class Expense(
    val channel: Channel,
    val sourceId: String,
    val sourceName: String,
    val title: String,
    val body: String,
    val receivedAt: Long
) {
    fun fingerprint(): String {
        fun normalize(text: String) = text.trim().replace(Regex("\\s+"), " ")
        val input = listOf(channel.name, sourceId, normalize(title), normalize(body)).joinToString("|")
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

sealed interface Verdict {
    data object BlockedSensitive : Verdict
    data object IgnoredNotMatched : Verdict
    data object IgnoredChannelDisabled : Verdict
    data class Accepted(val expense: Expense) : Verdict
}

class ExpenseFilterEngine(private val ownPackage: String = "io.openbot.autoexpense") {
    fun classify(event: SmsEvent, settings: FilterSettings = FilterSettings()): Verdict {
        if (event.sender.isBlank() || event.body.isBlank()) return Verdict.IgnoredNotMatched
        if (SafetyGate.blocks(event.sender + "\n" + event.body)) return Verdict.BlockedSensitive
        if (Channel.BANK_SMS !in settings.enabled) return Verdict.IgnoredChannelDisabled

        val sender = normalizeSender(event.sender)
        val numbers = defaultBankNumbers + settings.extraBankNumbers.filter(::validExtraBankNumber)
        val approved = Regex("^(\\+?86)?(106\\d*)?(" + numbers.joinToString("|") + ")\\d*$")
        if (personalPhone.matches(sender) || !approved.matches(sender)) return Verdict.IgnoredNotMatched
        if (!containsAny(event.body, bankWords, settings.extraKeywords)) return Verdict.IgnoredNotMatched
        return Verdict.Accepted(Expense(Channel.BANK_SMS, sender, sender, "", event.body, event.receivedAt))
    }

    fun classify(event: NotificationEvent, settings: FilterSettings = FilterSettings()): Verdict {
        if (event.packageName == ownPackage || event.groupSummary || event.ongoing) return Verdict.IgnoredNotMatched
        val fields = listOf(event.title, event.subText, event.text, event.bigText, event.conversationTitle, event.appName, event.packageName)
        if (SafetyGate.blocks(fields.joinToString("\n"))) return Verdict.BlockedSensitive

        val channel = when (event.packageName) {
            WECHAT_PACKAGE -> Channel.WECHAT_PAY
            ALIPAY_PACKAGE -> Channel.ALIPAY
            in defaultBankPackages, in settings.extraBankPackages -> Channel.BANK_APP
            else -> return Verdict.IgnoredNotMatched
        }
        if (channel !in settings.enabled) return Verdict.IgnoredChannelDisabled
        val matches = when (channel) {
            Channel.BANK_APP -> containsAny(event.body, bankWords + "动账", settings.extraKeywords)
            Channel.WECHAT_PAY -> isWechatPayment(event)
            Channel.ALIPAY -> alipayTransaction.containsMatchIn(event.body)
            Channel.BANK_SMS -> false
        }
        if (!matches) return Verdict.IgnoredNotMatched
        val source = appNames[event.packageName] ?: event.appName.ifBlank { event.packageName }
        return Verdict.Accepted(Expense(channel, event.packageName, source, event.title, event.body, event.receivedAt))
    }

    private fun isWechatPayment(event: NotificationEvent): Boolean {
        val conversation = event.conversationTitle.trim()
        if (event.groupConversation || (conversation.isNotEmpty() && conversation != "微信支付")) return false
        val body = event.body.trim()
        val pattern = when (event.title.trim()) {
            "微信支付" -> wechatDirect
            "微信", "WeChat" -> wechatGrouped
            else -> return false
        }
        return pattern.containsMatchIn(body) && wechatTransaction.containsMatchIn(body) &&
            wechatAmount.containsMatchIn(body)
    }

    companion object {
        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
        val defaultBankPackages = setOf("com.icbc", "cmb.pb")
        private val defaultBankNumbers = setOf("95588", "95555")
        private val personalPhone = Regex("^(\\+?86)?1[3-9]\\d{9}$")
        private val bankWords = listOf("消费", "支出", "扣款", "转出", "入账", "收入", "转入", "预授权", "退款", "支付", "代扣")
        private val wechatDirect = Regex(
            "^(\\[\\d+条\\])?\\s*(微信支付[:：]\\s*)?(微信支付凭证|微信支付已支付|扣费凭证|微信支付收款|付款成功|支付成功通知|已支付|你已成功向.+支付)"
        )
        private val wechatGrouped = Regex("^(\\[\\d+条\\])?\\s*(微信支付[:：]|微信支付凭证|扣费凭证|微信支付已支付)")
        private val wechatTransaction = Regex("支付|付款|扣款|扣费|消费|退款|收款")
        private val wechatAmount = Regex("[¥￥]\\s*\\d+(\\.\\d{1,2})?|\\d+(\\.\\d{1,2})?\\s*元")
        private val alipayTransaction = Regex(
            "付款成功|支付成功|已付款|已支付|已支出|支出|消费|扣款|代扣|自动扣款|退款|向.+付款|余额宝.*转出|花呗.*消费"
        )
        private val appNames = mapOf(
            "com.icbc" to "中国工商银行", "cmb.pb" to "招商银行",
            WECHAT_PACKAGE to "微信", ALIPAY_PACKAGE to "支付宝"
        )

        fun normalizeSender(number: String): String = number.filterNot { it.isWhitespace() || it == '-' }

        fun validExtraBankNumber(number: String): Boolean =
            number.matches(Regex("[0-9]{5,}")) && !personalPhone.matches(number)

        private fun containsAny(text: String, fixed: List<String>, extra: Set<String>): Boolean =
            fixed.any { it in text } || extra.any { it.isNotBlank() && it in text }
    }
}

class DedupWindow(private val clock: Clock = Clock.systemUTC()) {
    fun now(): Long = clock.millis()

    fun contains(firstSeen: Long, now: Long): Boolean = now - firstSeen < DEDUP_WINDOW_MS

    companion object {
        const val DEDUP_WINDOW_MS = 20_000L
        const val RETENTION_MS = 24 * 60 * 60 * 1000L
    }
}
