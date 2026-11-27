package io.openbot.autoexpense.domain

import java.text.Normalizer

internal enum class TransactionDirection { OUTFLOW, INFLOW, UNKNOWN }

internal data class TransactionAmount(val cents: Long, val direction: TransactionDirection) {
    companion object {
        private const val NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]{1,2})?"
        private const val NUMBER_END = "(?![0-9]|[.,][0-9])"
        private val balance = Regex(
            "(?:(?:可用|活期|当前|账户|剩余|账面|信用|授信|总|可取)\\s*)*(?:余额|额度)" +
                "(?:(?:约|为|是|人民币|RMB|CNY)|[\\s:：¥￥])*[-−+]?$NUMBER$NUMBER_END\\s*元?",
            RegexOption.IGNORE_CASE
        )
        private val movement = Regex(
            "消费|支出|扣款|扣费|转出|转入|入账|收入|预授权|退款|退回|付款|支付|代扣|收款(?![方人账商单])"
        )
        private val incoming = Regex("退款|退回|入账|收入|转入|收款(?![方人账商单])")
        private val adjacent = Regex("([^\\d¥￥\\n。；;]{0,12}?)(?:[¥￥]\\s*)?($NUMBER)$NUMBER_END")
        private val explicit = Regex(
            "[¥￥]\\s*($NUMBER)$NUMBER_END|(?<![\\d.,])($NUMBER)$NUMBER_END\\s*元"
        )
        private val nonAmountPrefix = Regex("卡号|尾号|账号|账户号|订单|单号|编号|序号|日期|时间|凭证|流水")
        private val nonAmountSuffix = Regex("^\\s*(?:[年月日时分秒号张笔次]|[-/:：]\\s*\\d)")
        private val signedCurrencyPrefix = Regex("[-−]\\s*[¥￥]?\\s*$")

        fun extract(body: String): TransactionAmount? {
            val normalized = Normalizer.normalize(body, Normalizer.Form.NFKC)
            val text = balance.replace(normalized, ";")
            val cents = adjacentCents(text) ?: explicitCents(text) ?: return null
            val direction = directionOf(text)
            return TransactionAmount(cents, if (direction == TransactionDirection.UNKNOWN) TransactionDirection.OUTFLOW else direction)
        }

        fun direction(body: String): TransactionDirection =
            directionOf(balance.replace(Normalizer.normalize(body, Normalizer.Form.NFKC), ";"))

        private fun directionOf(text: String): TransactionDirection = when {
            incoming.containsMatchIn(text) -> TransactionDirection.INFLOW
            movement.containsMatchIn(text) -> TransactionDirection.OUTFLOW
            else -> TransactionDirection.UNKNOWN
        }

        private fun adjacentCents(text: String): Long? {
            for (verb in movement.findAll(text)) {
                val match = adjacent.matchAt(text, verb.range.last + 1) ?: continue
                val amount = match.groups[2] ?: continue
                if (nonAmountPrefix.containsMatchIn(match.groupValues[1])) continue
                if (nonAmountSuffix.containsMatchIn(text.substring(amount.range.last + 1))) continue
                if (signedCurrencyPrefix.containsMatchIn(text.substring(0, amount.range.first))) continue
                toCents(amount.value)?.let { return it }
            }
            return null
        }

        private fun explicitCents(text: String): Long? {
            for (match in explicit.findAll(text)) {
                if (signedCurrencyPrefix.containsMatchIn(text.substring(0, match.range.first))) continue
                val value = match.groupValues[1].ifEmpty { match.groupValues[2] }
                toCents(value)?.let { return it }
            }
            return null
        }

        private fun toCents(value: String): Long? = try {
            value.replace(",", "").toBigDecimal().movePointRight(2).longValueExact().takeIf { it > 0 }
        } catch (_: ArithmeticException) {
            null
        }
    }
}
