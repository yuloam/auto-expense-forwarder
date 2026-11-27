package io.openbot.autoexpense.webhook

import io.openbot.autoexpense.data.StagedExpense
import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.Expense
import io.openbot.autoexpense.domain.SafetyGate
import io.openbot.autoexpense.domain.TransactionAmount
import java.net.URI
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class ProtocolMode(val wireName: String, val label: String) {
    OPENBOT_HMAC("openbot_hmac", "OpenBot"),
    OPENMAUSBOT("openmausbot", "OpenMausBot");

    companion object {
        fun infer(saved: String?, address: String): ProtocolMode =
            entries.firstOrNull { it.name == saved }
                ?: if (WebhookEndpoint.hasMausPath(address)) OPENMAUSBOT else OPENBOT_HMAC
    }
}

internal class SplitEndpoint(val address: String, val secret: String)

internal object WebhookEndpoint {
    private val localHosts = setOf("10.0.2.2", "127.0.0.1", "localhost")
    private val mausPath = Regex("""(?:/[A-Za-z0-9_~.-]+)*/hooks/wh_[A-Za-z0-9_-]+/?""")
    private val capability = Regex("""((?:/[A-Za-z0-9_~.-]+)*/hooks/wh_[A-Za-z0-9_-]+)/([^/]+)/?""")
    private val mausPrefix = Regex("""/hooks/wh_[A-Za-z0-9_-]+(?:/|$)""")

    fun hasMausPath(address: String): Boolean = parse(address)?.rawPath?.let(mausPrefix::containsMatchIn) == true

    fun isLocalHost(address: String): Boolean = parse(address)?.host?.lowercase(Locale.ROOT) in localHosts

    fun isLocalTest(address: String): Boolean = parse(address)?.scheme == "http" && isLocalHost(address)

    fun valid(address: String, allowLocalTest: Boolean, mode: ProtocolMode = ProtocolMode.OPENBOT_HMAC): Boolean {
        val endpoint = parse(address) ?: return false
        if (endpoint.scheme != "https" && !(allowLocalTest && isLocalTest(address))) return false
        if (mode == ProtocolMode.OPENMAUSBOT) {
            return endpoint.rawQuery == null && endpoint.rawPath.split('/').none { it == "." || it == ".." } &&
                mausPath.matches(endpoint.rawPath) &&
                mausPrefix.findAll(endpoint.rawPath).count() == 1
        }
        return !hasMausPath(address) && !mausPrefix.containsMatchIn(endpoint.path)
    }

    fun split(address: String, allowLocalTest: Boolean): SplitEndpoint? {
        val endpoint = parse(address) ?: return null
        if (endpoint.rawQuery != null) return null
        val match = capability.matchEntire(endpoint.rawPath) ?: return null
        val clean = "${endpoint.scheme}://${endpoint.rawAuthority}${match.groupValues[1]}"
        if (!valid(clean, allowLocalTest, ProtocolMode.OPENMAUSBOT)) return null
        val secret = try {
            URLDecoder.decode(match.groupValues[2], Charsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            return null
        }
        return if (validSecret(secret, ProtocolMode.OPENMAUSBOT)) SplitEndpoint(clean, secret) else null
    }

    fun validSecret(secret: String, mode: ProtocolMode): Boolean =
        secret.isNotBlank() && (mode == ProtocolMode.OPENBOT_HMAC || secret.all { it in '!'..'~' })

    private fun parse(address: String): URI? {
        val endpoint = try {
            URI(address)
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (endpoint.host.isNullOrBlank() || endpoint.rawUserInfo != null || endpoint.rawFragment != null ||
            endpoint.port !in -1..65_535 || endpoint.port == 0
        ) return null
        return endpoint
    }
}

internal class WebhookProtocol(private val clock: Clock = Clock.systemUTC()) {
    fun deliveryId(test: Boolean = false): String = identifier(if (test) "test" else "exp", clock.millis())

    fun batchId(at: Long): String = identifier("batch", at)

    fun itemId(at: Long): String = identifier("exp", at)

    private fun identifier(kind: String, at: Long): String =
        "${kind}_${at}_${UUID.randomUUID().toString().replace("-", "").take(16)}"

    fun sign(secret: String, deliveryId: String, body: ByteArray): SignedWebhook {
        require(deliveryId.matches(DELIVERY_ID))
        require(body.size <= MAX_BODY_BYTES)
        val timestamp = clock.instant().epochSecond.toString()
        val keyBytes = secret.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        val digest = try {
            mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
            mac.update("$timestamp.$deliveryId.".toByteArray(Charsets.UTF_8))
            mac.doFinal(body)
        } finally {
            keyBytes.fill(0)
        }
        val hex = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return SignedWebhook(timestamp, deliveryId, "sha256=$hex")
    }

    fun headers(mode: ProtocolMode, secret: String, deliveryId: String, type: String, body: ByteArray): Map<String, String> {
        if (mode == ProtocolMode.OPENMAUSBOT) {
            require(IDEMPOTENCY_KEY.matches(deliveryId))
            return mapOf("Authorization" to "Bearer $secret", "Idempotency-Key" to deliveryId, "X-Event-Type" to type)
        }
        val signed = sign(secret, deliveryId, body)
        return mapOf("x-openbot-timestamp" to signed.timestamp, "x-openbot-delivery-id" to signed.deliveryId,
            "x-openbot-signature" to signed.signature)
    }

    companion object {
        val IDEMPOTENCY_KEY = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,199}$")
        const val MAX_BODY_BYTES = 65_536
        val DELIVERY_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$")
    }
}

internal data class SignedWebhook(val timestamp: String, val deliveryId: String, val signature: String)

internal object WebhookPayload {
    private val beijing = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
        .withZone(ZoneId.of("Asia/Shanghai"))
    const val MAX_ITEMS = 20
    const val MAX_BATCH_BYTES = 44_000
    const val MAX_RAW_BYTES = 4_000

    private val merchantPatterns = listOf(
        Regex("""收款方[：:]\s*([^\s，,。；;]{1,60})"""),
        Regex("""向\s*([^\s，,。；;]{1,40}?)\s*(?:付款|支付)"""),
        Regex("""商户[：:]\s*([^\s，,。；;]{1,60})"""),
        Regex("""在\s*([^\s，,。；;]{1,30}?)\s*(?:消费|支出|刷卡)""")
    )
    private val cardPattern = Regex("""(?:尾号|末位|卡号|账户)\s*[*＊]?\s*([0-9]{4})(?![0-9])""")

    fun item(expense: Expense, itemId: String, localTestOnly: Boolean = false): StagedExpense {
        val channel = expense.channel
        val body = expense.body
        val amount = TransactionAmount.extract(body)
        val sourceType = when (channel) {
            Channel.BANK_SMS -> "sms"
            Channel.BANK_APP -> "bank_app"
            Channel.WECHAT_PAY -> "wechat_pay"
            Channel.ALIPAY -> "alipay"
        }
        val method = when (channel) {
            Channel.WECHAT_PAY -> "微信支付"
            Channel.ALIPAY -> when {
                "花呗" in body -> "支付宝-花呗"
                "余额宝" in body -> "支付宝-余额宝"
                else -> "支付宝"
            }
            else -> when (expense.sourceId) {
                "95588", "com.icbc" -> "工商银行"
                "95555", "cmb.pb" -> "招商银行"
                else -> null
            }
        }
        val merchant = merchantPatterns.firstNotNullOfOrNull { pattern ->
            pattern.find(body)?.groupValues?.get(1)?.trim { !it.isLetterOrDigit() }?.takeIf { it.isNotEmpty() }
        }
        return StagedExpense(
            itemId = itemId, receivedAt = expense.receivedAt, sourceType = sourceType, sourceLabel = channel.label,
            sender = capUtf8(expense.sourceName, 1024), title = capUtf8(expense.title, 1024),
            direction = (amount?.direction ?: TransactionAmount.direction(body)).name,
            amountCents = amount?.cents, merchant = merchant, paymentMethod = method,
            cardLast4 = cardPattern.find(body)?.groupValues?.get(1), rawText = capUtf8(body, MAX_RAW_BYTES),
            originalLength = body.length, localTestOnly = localTestOnly
        )
    }

    fun transaction(expense: Expense): ByteArray =
        transaction(item(expense, WebhookProtocol().itemId(expense.receivedAt)))

    fun transaction(item: StagedExpense): ByteArray {
        val at = Instant.ofEpochMilli(item.receivedAt)
        return """{"type":"expense.detected","occurredAt":${quote(utc(at))},"data":${itemJson(item, includeOccurredAt = false)}}"""
            .toByteArray(Charsets.UTF_8)
    }

    fun batch(items: List<StagedExpense>, batchId: String, at: Long): ByteArray {
        val time = Instant.ofEpochMilli(at)
        val first = Instant.ofEpochMilli(items.first().receivedAt)
        val last = Instant.ofEpochMilli(items.last().receivedAt)
        val details = items.joinToString(",") { itemJson(it, includeOccurredAt = true) }
        val batch = """{"schemaVersion":"2.1","batchId":${quote(batchId)},"sentAt":${quote(beijing.format(time))},"itemCount":${items.size},"windowStartAt":${quote(beijing.format(first))},"windowEndAt":${quote(beijing.format(last))},"items":[$details]}"""
        return """{"type":"expense.batch","occurredAt":${quote(utc(time))},"data":$batch}"""
            .toByteArray(Charsets.UTF_8)
    }

    fun fitsBatch(items: List<StagedExpense>, batchId: String, at: Long): Boolean =
        items.size <= MAX_ITEMS && batch(items, batchId, at).size <= MAX_BATCH_BYTES

    private fun itemJson(item: StagedExpense, includeOccurredAt: Boolean): String {
        val time = Instant.ofEpochMilli(item.receivedAt)
        val cents = item.amountCents
        val yuan = cents?.let { "${it / 100}.${(it % 100).toString().padStart(2, '0')}" }
        val occurrence = if (includeOccurredAt) ""","occurredAt":${quote(utc(time))}""" else ""
        return """{"itemId":${quote(item.itemId)}$occurrence,"sourceType":${quote(item.sourceType)},"sourceLabel":${quote(item.sourceLabel)},"sender":${quote(item.sender)},"title":${quote(item.title)},"receivedAt":${quote(beijing.format(time))},"direction":${quote(item.direction)},"amountCents":${cents ?: "null"},"amountYuan":${nullable(yuan)},"merchant":${nullable(item.merchant)},"paymentMethod":${nullable(item.paymentMethod)},"cardLast4":${nullable(item.cardLast4)},"rawText":${quote(item.rawText)}}"""
    }

    fun connectionTest(at: Instant, mode: ProtocolMode = ProtocolMode.OPENBOT_HMAC): ByteArray =
        """{"type":"expense.test","occurredAt":${quote(utc(at))},"data":{"message":"connectivity_check","sentAt":${quote(beijing.format(at))},"protocolMode":${quote(mode.wireName)},"appVersion":"2.1"}}"""
            .toByteArray(Charsets.UTF_8)

    fun eventType(body: ByteArray): String? {
        val text = body.toString(Charsets.UTF_8)
        return listOf("expense.batch", "expense.detected", "expense.test").firstOrNull {
            text.startsWith("""{"type":"$it",""")
        }
    }

    fun isSensitive(body: ByteArray): Boolean = SafetyGate.blocks(body.toString(Charsets.UTF_8))

    private fun nullable(value: String?) = value?.let(::quote) ?: "null"

    private fun utc(time: Instant) = time.truncatedTo(ChronoUnit.SECONDS).toString()

    private fun capUtf8(text: String, max: Int): String {
        var index = 0
        var total = 0
        val output = StringBuilder()
        while (index < text.length) {
            val point = text.codePointAt(index)
            val safe = if (point in 0xD800..0xDFFF) 0xFFFD else point
            val size = when {
                safe < 0x80 -> 1
                safe < 0x800 -> 2
                safe < 0x10000 -> 3
                else -> 4
            }
            if (total + size > max) break
            output.appendCodePoint(safe)
            total += size
            index += Character.charCount(point)
        }
        return output.toString()
    }

    private fun quote(text: String): String = buildString {
        append('"')
        var index = 0
        while (index < text.length) {
            val point = text.codePointAt(index)
            append(escape(point).first)
            index += Character.charCount(point)
        }
        append('"')
    }

    private fun escape(point: Int): Pair<String, Int> = when (point) {
        0x22 -> "\\\"" to 2
        0x5C -> "\\\\" to 2
        0x08 -> "\\b" to 2
        0x0C -> "\\f" to 2
        0x0A -> "\\n" to 2
        0x0D -> "\\r" to 2
        0x09 -> "\\t" to 2
        in 0..0x1F -> "\\u" + point.toString(16).padStart(4, '0') to 6
        in 0xD800..0xDFFF -> "\uFFFD" to 3
        else -> String(Character.toChars(point)) to when {
            point < 0x80 -> 1
            point < 0x800 -> 2
            point < 0x10000 -> 3
            else -> 4
        }
    }
}
