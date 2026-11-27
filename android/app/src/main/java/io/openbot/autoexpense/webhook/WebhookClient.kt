package io.openbot.autoexpense.webhook

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.random.Random

internal enum class WebhookOutcome { SENT, TEMPORARY, TEMPORARY_RATE_LIMIT, FAILED_PAUSED, FAILED_AUTH, FAILED_PERMANENT, BLOCKED, CONFIGURATION }

internal data class WebhookResult(val outcome: WebhookOutcome, val httpCode: Int? = null, val retryAfter: String? = null) {
    val errorKey get() = httpCode?.toString() ?: outcome.name

    companion object {
        fun http(code: Int, retryAfter: String? = null): WebhookResult {
            val outcome = when (code) {
                200, 202 -> WebhookOutcome.SENT
                409 -> WebhookOutcome.FAILED_PAUSED
                429 -> WebhookOutcome.TEMPORARY_RATE_LIMIT
                401 -> WebhookOutcome.FAILED_AUTH
                in 500..599 -> WebhookOutcome.TEMPORARY
                else -> WebhookOutcome.FAILED_PERMANENT
            }
            return WebhookResult(outcome, code, retryAfter)
        }
    }
}

internal object WebhookRetry {
    const val MAX_RETRIES = 15
    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    const val INITIAL_DELAY_SECONDS = 30L

    fun canSend(retries: Int, startedAt: Long, now: Long): Boolean =
        retries <= MAX_RETRIES && now - startedAt < MAX_AGE_MS

    fun canRetry(failedAttempt: Int, startedAt: Long, now: Long): Boolean =
        canSend(failedAttempt + 1, startedAt, now)

    fun retryAfterSeconds(value: String?, now: Long): Long? {
        val header = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (header.all { it in '0'..'9' }) {
            return (header.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE).coerceIn(10, 3600)
        }
        val time = try {
            ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        } catch (_: DateTimeParseException) {
            return null
        }
        val millis = time.toEpochMilli() - Instant.ofEpochMilli(now).toEpochMilli()
        return ((millis + 999) / 1000).coerceIn(10, 3600)
    }

    fun delayMs(result: WebhookResult, attempt: Int, now: Long, jitterSeconds: Int = Random.nextInt(6)): Long {
        val base = minOf(3600L, INITIAL_DELAY_SECONDS shl (attempt - 1).coerceIn(0, 7))
        val seconds = if (result.outcome == WebhookOutcome.TEMPORARY_RATE_LIMIT) {
            retryAfterSeconds(result.retryAfter, now) ?: (base + jitterSeconds)
        } else base
        return seconds * 1000
    }
}

internal class WebhookClient(
    private val allowLocalTest: Boolean,
    private val protocol: WebhookProtocol = WebhookProtocol()
) {
    fun send(
        address: String, secret: String, deliveryId: String, body: ByteArray,
        mode: ProtocolMode = ProtocolMode.OPENBOT_HMAC
    ): WebhookResult {
        if (WebhookPayload.isSensitive(body)) return WebhookResult(WebhookOutcome.BLOCKED)
        if (!WebhookEndpoint.valid(address, allowLocalTest, mode) || !WebhookEndpoint.validSecret(secret, mode)) {
            return WebhookResult(WebhookOutcome.CONFIGURATION)
        }
        val type = WebhookPayload.eventType(body) ?: return WebhookResult(WebhookOutcome.FAILED_PERMANENT)
        val idPattern = if (mode == ProtocolMode.OPENMAUSBOT) WebhookProtocol.IDEMPOTENCY_KEY else WebhookProtocol.DELIVERY_ID
        if (body.size > WebhookProtocol.MAX_BODY_BYTES || !idPattern.matches(deliveryId)) {
            return WebhookResult(WebhookOutcome.FAILED_PERMANENT)
        }
        val headers = protocol.headers(mode, secret, deliveryId, type, body)
        val connection = try {
            val url = URI(address).toURL()
            val connection = if (WebhookEndpoint.isLocalHost(address)) url.openConnection(Proxy.NO_PROXY)
                else url.openConnection()
            connection as HttpURLConnection
        } catch (_: IOException) {
            return WebhookResult(WebhookOutcome.TEMPORARY)
        }
        return try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            WebhookResult.http(code, if (code == 429) connection.getHeaderField("Retry-After") else null)
        } catch (_: IOException) {
            WebhookResult(WebhookOutcome.TEMPORARY)
        } finally {
            connection.disconnect()
        }
    }
}

internal fun webhookFeedback(error: String?, mode: ProtocolMode = ProtocolMode.OPENMAUSBOT): String? = when (error) {
    "200", "202", null -> null
    "401" -> if (mode == ProtocolMode.OPENMAUSBOT) "鉴权失败（401）：请核对 Webhook 地址与 Bearer 密钥"
        else "签名校验失败（401）：请核对密钥或手机时间"
    "404", "410" -> "Webhook 地址无效或自动化已删除（$error）"
    "409" -> "冥冥记账自动化已暂停（409），恢复启用后请点「立即补发」"
    "429" -> "服务端限流或队列繁忙（429），已排程延迟自动补发"
    "503" -> "主机当前离线或忙碌（503），上线后自动补发"
    "400", "413" -> "请求格式异常或内容超长（$error）"
    "TEMPORARY" -> "无法连接服务器，请检查手机网络或 HTTPS 证书"
    "CONFIGURATION" -> "请填写 Webhook 地址与有效的密钥"
    "FAILED_RETRY_EXHAUSTED" -> "已达到自动补发上限，可在记录中手动重发"
    "LEGACY_RETIRED" -> "旧版待发任务已停用"
    else -> error.toIntOrNull()?.let { "Webhook 返回 HTTP $it，请核对配置后重试" }
}
