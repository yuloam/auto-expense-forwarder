package io.openbot.autoexpense

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.openbot.autoexpense.data.ExpenseDatabase
import io.openbot.autoexpense.data.ExpenseRepository
import io.openbot.autoexpense.data.SettingsStore
import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.domain.ExpenseFilterEngine
import io.openbot.autoexpense.domain.NotificationEvent
import io.openbot.autoexpense.domain.SmsEvent
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.webhook.WebhookClient
import io.openbot.autoexpense.webhook.WebhookEndpoint
import io.openbot.autoexpense.webhook.WebhookOutcome
import io.openbot.autoexpense.webhook.WebhookPayload
import io.openbot.autoexpense.webhook.WebhookProtocol
import io.openbot.autoexpense.webhook.WebhookResult
import io.openbot.autoexpense.webhook.WebhookRetry
import io.openbot.autoexpense.work.ExpenseWork
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ExpenseApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var settings: SettingsStore
        private set
    internal lateinit var repository: ExpenseRepository
        private set
    lateinit var work: ExpenseWork
        private set

    private val deliveryLock = Mutex()
    private val engine = ExpenseFilterEngine()
    private val clock = Clock.systemUTC()
    private val protocol = WebhookProtocol(clock)
    private val client = WebhookClient(BuildConfig.DEBUG, protocol)

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this)
        val database = Room.databaseBuilder(this, ExpenseDatabase::class.java, "expenses.db")
            .addMigrations(ExpenseDatabase.MIGRATION_1_2, ExpenseDatabase.MIGRATION_2_3)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.query("PRAGMA secure_delete=ON").use { it.moveToFirst() }
                }
            })
            .build()
        repository = ExpenseRepository(database)
        work = ExpenseWork(this)
        work.initialize()
        quietly {
            settings.retireLegacyPreferences()
            settings.migrateCapabilityAddress()
            settings.credentials()
            recoverQueue()
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(PUSH_ALERTS, "直推异常提醒", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    fun quietly(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            // Capture data and exception text must stay out of logs.
        }
    }

    private val captureLock = Mutex()

    suspend fun processSms(events: List<SmsEvent>) = captureLock.withLock {
        val snapshot = settings.snapshots.first()
        val loopback = BuildConfig.DEBUG && WebhookEndpoint.isLocalTest(snapshot.webhookUrl)
        var accepted = false
        for (event in events) {
            accepted = repository.accept(engine.classify(event, snapshot.filters), snapshot.profile, loopback) || accepted
        }
        if (accepted) scheduleQueue(snapshot.profile)
    }

    suspend fun processNotification(event: NotificationEvent, localTestOnly: Boolean = false) = captureLock.withLock {
        val snapshot = settings.snapshots.first()
        val loopback = BuildConfig.DEBUG && WebhookEndpoint.isLocalTest(snapshot.webhookUrl)
        if (localTestOnly && !loopback) return@withLock
        if (repository.accept(engine.classify(event, snapshot.filters), snapshot.profile, loopback)) {
            scheduleQueue(snapshot.profile)
        }
    }

    internal suspend fun saveWebhook(address: String, secret: String, mode: ProtocolMode) = deliveryLock.withLock {
        captureLock.withLock {
            val previous = settings.snapshots.first()
            if (previous.mode != mode) repository.flush(previous.profile, force = true)
            settings.saveWebhook(address, secret, mode, previous.profile)
            repository.refreshWebhookStatus()
            scheduleQueue(previous.profile)
        }
    }

    internal suspend fun changeProfile(profile: BatchProfile) = captureLock.withLock {
        settings.setBatchProfile(profile)
        scheduleQueue(profile)
    }

    internal suspend fun resend(id: Long?) = deliveryLock.withLock {
        captureLock.withLock {
            val profile = settings.snapshots.first().profile
            if (id == null) repository.flush(profile, force = true)
            repository.resetFailed(id)
            scheduleQueue(profile)
        }
    }

    internal suspend fun recoverQueue() = captureLock.withLock {
        scheduleQueue(settings.snapshots.first().profile)
    }

    private suspend fun scheduleQueue(profile: BatchProfile) {
        repository.flush(profile)?.let(work::scheduleFlush)
        val due = repository.nextDeliveryAt() ?: return
        if (due <= clock.millis()) work.schedule() else work.scheduleRetry(due)
    }

    internal suspend fun finishDrain() = deliveryLock.withLock {
        val due = repository.nextDeliveryAt() ?: return@withLock
        if (settings.credentials() == null) return@withLock
        if (due <= clock.millis()) work.schedule() else work.scheduleRetry(due)
    }

    internal suspend fun sendTest(): WebhookResult = deliveryLock.withLock {
        val credentials = settings.credentials() ?: return@withLock WebhookResult(WebhookOutcome.CONFIGURATION)
        client.send(
            credentials.address, credentials.secret, protocol.deliveryId(test = true),
            WebhookPayload.connectionTest(clock.instant(), credentials.mode), credentials.mode
        )
    }

    internal suspend fun deliverNext(): Boolean = deliveryLock.withLock {
        val item = repository.next() ?: return@withLock false
        if (WebhookPayload.isSensitive(item.payloadBytes)) {
            repository.recordDelivery(item, WebhookResult(WebhookOutcome.BLOCKED))
            return@withLock true
        }
        if (!WebhookRetry.canSend(item.attemptCount, item.retryStartedAt, clock.millis())) {
            repository.expire(item)
            notifyFailure()
            return@withLock true
        }
        val credentials = settings.credentials() ?: return@withLock false
        withContext(NonCancellable) {
            val result = if (item.localTestOnly && !WebhookEndpoint.isLocalTest(credentials.address)) {
                WebhookResult(WebhookOutcome.FAILED_PERMANENT)
            } else {
                client.send(credentials.address, credentials.secret, item.deliveryId, item.payloadBytes, credentials.mode)
            }
            val status = repository.recordDelivery(item, result)
            if (status.startsWith("FAILED")) notifyFailure()
            true
        }
    }

    private fun notifyFailure() {
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val alert = NotificationCompat.Builder(this, PUSH_ALERTS)
            .setSmallIcon(R.drawable.ic_expense_notification)
            .setContentTitle("消费入账助手")
            .setContentText("有消费直推失败，请打开应用查看。")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(1, alert)
        } catch (_: SecurityException) {
            // Permission can be revoked while a request is in flight.
        }
    }

    companion object {
        private const val PUSH_ALERTS = "webhook_failure"
    }
}

val Context.expenseApplication: ExpenseApplication
    get() = applicationContext as ExpenseApplication
