package io.openbot.autoexpense.work

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.openbot.autoexpense.expenseApplication
import io.openbot.autoexpense.webhook.WebhookRetry
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ExpenseWork(context: Context) {
    private val manager = WorkManager.getInstance(context)
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    internal fun initialize() {
        manager.cancelUniqueWork("expense_mail_drain")
        manager.cancelUniqueWork("expense_mail_recovery")
        manager.enqueueUniquePeriodicWork(
            "expense_webhook_recovery",
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<QueueRecoveryWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(15, TimeUnit.MINUTES)
                .build()
        )
    }

    internal fun schedule() {
        val request = OneTimeWorkRequestBuilder<ExpenseWebhookWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WebhookRetry.INITIAL_DELAY_SECONDS, TimeUnit.SECONDS)
        // Expedited WorkManager before API 31 requires a foreground service.
        if (Build.VERSION.SDK_INT >= 31) request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        manager.enqueueUniqueWork("expense_webhook_drain", ExistingWorkPolicy.APPEND_OR_REPLACE, request.build())
    }

    internal fun scheduleFlush(at: Long) {
        val request = OneTimeWorkRequestBuilder<BatchFlushWorker>()
            .setInitialDelay((at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        manager.enqueueUniqueWork("expense_batch_flush", ExistingWorkPolicy.REPLACE, request)
    }

    internal fun scheduleRetry(at: Long) {
        val request = OneTimeWorkRequestBuilder<DeliveryRetryWorker>()
            .setConstraints(constraints)
            .setInitialDelay((at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .build()
        manager.enqueueUniqueWork("expense_webhook_retry_due", ExistingWorkPolicy.REPLACE, request)
    }
}

class ExpenseWebhookWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext.expenseApplication
        try {
            while (app.deliverNext()) {
                if (isStopped) return@withContext Result.retry()
            }
            app.finishDrain()
            Result.success()
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

class BatchFlushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = recover(applicationContext)
}

class DeliveryRetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = recover(applicationContext)
}

class QueueRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = recover(applicationContext, purge = true)
}

private suspend fun recover(context: Context, purge: Boolean = false): ListenableResult {
    val app = context.expenseApplication
    return try {
        if (purge) app.repository.purgeExpiredFingerprints()
        app.recoverQueue()
        ListenableResult.success()
    } catch (canceled: CancellationException) {
        throw canceled
    } catch (_: Exception) {
        ListenableResult.retry()
    }
}

private typealias ListenableResult = androidx.work.ListenableWorker.Result
