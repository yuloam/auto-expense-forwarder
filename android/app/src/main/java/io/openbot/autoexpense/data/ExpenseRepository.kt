package io.openbot.autoexpense.data

import androidx.room.withTransaction
import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.domain.DedupWindow
import io.openbot.autoexpense.domain.Expense
import io.openbot.autoexpense.domain.SafetyGate
import io.openbot.autoexpense.domain.Verdict
import io.openbot.autoexpense.webhook.WebhookOutcome
import io.openbot.autoexpense.webhook.WebhookPayload
import io.openbot.autoexpense.webhook.WebhookProtocol
import io.openbot.autoexpense.webhook.WebhookResult
import io.openbot.autoexpense.webhook.WebhookRetry

internal class ExpenseRepository(
    private val database: ExpenseDatabase,
    private val time: DedupWindow = DedupWindow(),
    private val protocol: WebhookProtocol = WebhookProtocol()
) {
    private val dao = database.expenseDao()
    val counters = dao.counters()
    val history = dao.history()
    val pending = dao.pendingCount()
    val staging = dao.stagingStatus()

    suspend fun accept(verdict: Verdict, profile: BatchProfile, localTestOnly: Boolean = false): Boolean = when (verdict) {
        Verdict.BlockedSensitive -> {
            countBlocked()
            false
        }
        is Verdict.Accepted -> enqueue(verdict.expense, profile, localTestOnly)
        else -> false
    }

    private suspend fun enqueue(expense: Expense, profile: BatchProfile, localTestOnly: Boolean): Boolean {
        val fields = listOf(expense.sourceId, expense.sourceName, expense.title, expense.body)
        if (SafetyGate.blocks(fields.joinToString("\n"))) {
            countBlocked()
            return false
        }
        val fingerprint = expense.fingerprint()
        return database.withTransaction {
            val now = time.now()
            dao.purgeFingerprints(now - DedupWindow.RETENTION_MS)
            val firstSeen = dao.firstSeen(fingerprint)
            if (firstSeen != null && time.contains(firstSeen, now)) return@withTransaction false
            val item = WebhookPayload.item(expense, protocol.itemId(expense.receivedAt), localTestOnly)
            val single = WebhookPayload.transaction(item)
            if (WebhookPayload.isSensitive(single)) {
                incrementBlocked()
                return@withTransaction false
            }
            if (profile == BatchProfile.IMMEDIATE) {
                queue(item, item.itemId, single, now, 1, item.originalLength)
            } else {
                val existing = dao.staged()
                val batchId = protocol.batchId(now)
                val sealFirst = existing.isNotEmpty() && (
                    now >= dueAt(existing, profile) || existing.first().localTestOnly != localTestOnly ||
                    !WebhookPayload.fitsBatch(existing + item, batchId, now)
                )
                if (sealFirst) seal(existing, batchId, now)
                val id = dao.stage(item)
                if (!sealFirst && existing.size + 1 == WebhookPayload.MAX_ITEMS) {
                    val ordered = (existing + item.copy(id = id)).sortedWith(compareBy(StagedExpense::receivedAt, StagedExpense::id))
                    seal(ordered, batchId, now)
                }
            }
            dao.saveFingerprint(DedupEntry(fingerprint, now))
            true
        }
    }

    suspend fun flush(profile: BatchProfile, force: Boolean = false): Long? = database.withTransaction {
        val staged = dao.staged()
        if (staged.isEmpty()) return@withTransaction null
        val now = time.now()
        val due = dueAt(staged, profile)
        if (!force && now < due) return@withTransaction due
        seal(staged, protocol.batchId(now), now)
        null
    }

    private fun dueAt(items: List<StagedExpense>, profile: BatchProfile) =
        profile.dueAt(items.first().receivedAt, items.last().receivedAt)

    private suspend fun seal(items: List<StagedExpense>, batchId: String, now: Long) {
        val safe = items.filter { item ->
            val blocked = WebhookPayload.isSensitive(WebhookPayload.transaction(item))
            if (blocked) incrementBlocked()
            !blocked
        }
        if (safe.isNotEmpty()) {
            val body = WebhookPayload.batch(safe, batchId, now)
            if (WebhookPayload.isSensitive(body)) {
                for (item in safe) incrementBlocked()
            } else {
                check(safe.size <= WebhookPayload.MAX_ITEMS && body.size <= WebhookPayload.MAX_BATCH_BYTES)
                queue(safe.first(), batchId, body, now, safe.size, safe.sumOf { it.originalLength }, batch = true)
            }
        }
        dao.deleteStaged(items.map { it.id })
    }

    private suspend fun queue(
        item: StagedExpense, deliveryId: String, body: ByteArray, now: Long,
        itemCount: Int, originalLength: Int, batch: Boolean = false
    ) {
        val pending = PendingWebhook(
            receivedAt = item.receivedAt, sourceLabel = if (batch) "合批 · $itemCount 笔" else item.sourceLabel,
            sourceName = if (batch) "消费通知" else item.sender, originalLength = originalLength,
            deliveryId = deliveryId, payloadBytes = body, retryStartedAt = now,
            localTestOnly = item.localTestOnly, itemCount = itemCount
        )
        val id = dao.insertWebhook(pending)
        putHistory(pending.copy(id = id))
    }

    suspend fun next() = dao.nextWebhook(time.now())
    suspend fun nextDeliveryAt() = dao.nextDeliveryAt()

    suspend fun refreshWebhookStatus() = database.withTransaction {
        dao.ensureCounters()
        dao.updateWebhookStatus(dao.outstandingError())
    }

    suspend fun recordDelivery(item: PendingWebhook, result: WebhookResult): String = database.withTransaction {
        dao.ensureCounters()
        if (result.outcome == WebhookOutcome.BLOCKED) {
            dao.deleteWebhook(item.id)
            dao.deleteHistory(item.id)
            dao.countBlocked()
            dao.updateWebhookStatus(dao.outstandingError())
            return@withTransaction "BLOCKED"
        }
        val temporary = result.outcome in setOf(WebhookOutcome.TEMPORARY, WebhookOutcome.TEMPORARY_RATE_LIMIT)
        val now = time.now()
        val attempts = item.attemptCount + if (temporary) 1 else 0
        val status = when (result.outcome) {
            WebhookOutcome.SENT -> "SENT"
            WebhookOutcome.TEMPORARY, WebhookOutcome.TEMPORARY_RATE_LIMIT ->
                if (WebhookRetry.canRetry(item.attemptCount, item.retryStartedAt, now)) "PENDING"
                else "FAILED_RETRY_EXHAUSTED"
            WebhookOutcome.FAILED_PAUSED -> "FAILED_PAUSED"
            WebhookOutcome.FAILED_AUTH -> "FAILED_AUTH"
            else -> "FAILED_PERMANENT"
        }
        val error = if (status == "SENT") null else if (status == "FAILED_RETRY_EXHAUSTED") status else result.errorKey
        if (status == "SENT") {
            dao.countSent(item.itemCount)
            dao.deleteWebhook(item.id)
        } else {
            val nextRetryAt = if (status == "PENDING") {
                minOf(now + WebhookRetry.delayMs(result, attempts, now), item.retryStartedAt + WebhookRetry.MAX_AGE_MS)
            } else 0
            dao.updateWebhook(item.id, status, attempts, error, nextRetryAt)
        }
        dao.updateWebhookStatus(dao.outstandingError())
        putHistory(item.copy(status = status, attemptCount = attempts, error = error))
        status
    }

    suspend fun expire(item: PendingWebhook) = database.withTransaction {
        val status = "FAILED_RETRY_EXHAUSTED"
        dao.updateWebhook(item.id, status, item.attemptCount, status)
        putHistory(item.copy(status = status, error = status))
        dao.ensureCounters()
        dao.updateWebhookStatus(dao.outstandingError())
    }

    suspend fun resetFailed(id: Long?) = database.withTransaction {
        val now = time.now()
        if (dao.retry(id, now) == 0) return@withTransaction
        dao.updateHistoryForRetry(id, now)
        dao.ensureCounters()
        dao.updateWebhookStatus(dao.outstandingError())
    }

    suspend fun purgeExpiredFingerprints() = dao.purgeFingerprints(time.now() - DedupWindow.RETENTION_MS)

    private suspend fun countBlocked() = database.withTransaction { incrementBlocked() }

    private suspend fun incrementBlocked() {
        dao.ensureCounters()
        dao.countBlocked()
    }

    private suspend fun putHistory(item: PendingWebhook) {
        dao.putHistory(
            HistoryEntry(item.id, item.receivedAt, item.sourceLabel, item.sourceName,
                item.originalLength, item.status, item.attemptCount, item.error, item.itemCount)
        )
        dao.trimHistory()
    }
}
