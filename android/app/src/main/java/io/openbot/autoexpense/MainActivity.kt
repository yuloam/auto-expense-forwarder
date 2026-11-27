package io.openbot.autoexpense

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import io.openbot.autoexpense.capture.ExpenseNotificationListener
import io.openbot.autoexpense.data.Counters
import io.openbot.autoexpense.data.HistoryEntry
import io.openbot.autoexpense.data.SettingsSnapshot
import io.openbot.autoexpense.data.StagingStatus
import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.domain.ExpenseFilterEngine
import io.openbot.autoexpense.ui.ExpenseScreen
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.webhook.WebhookEndpoint
import io.openbot.autoexpense.webhook.WebhookOutcome
import io.openbot.autoexpense.webhook.webhookFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PermissionHealth(
    val listenerGranted: Boolean = false,
    val smsGranted: Boolean = false,
    val batteryExempt: Boolean = false,
    val notificationsAllowed: Boolean = false
)

class MainActivity : ComponentActivity() {
    private val model: ExpenseViewModel by viewModels()
    private val permissions = MutableStateFlow(PermissionHealth())
    private val sms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshHealth() }
    private val post = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshHealth() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        syncRecentsPreference()
        lifecycleScope.launch {
            model.settings.filterNotNull().map { it.hideFromRecents }.distinctUntilChanged()
                .collect(::setRecentsExcluded)
        }
        setContent {
            ExpenseScreen(
                model, permissions, ::recheck, ::openDetails,
                { openSystem(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
                ::grantSms, ::grantBattery, ::changeRecentsPreference,
                { if (Build.VERSION.SDK_INT >= 33) post.launch(Manifest.permission.POST_NOTIFICATIONS) }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        syncRecentsPreference()
        refreshHealthAndBinding()
        model.resumeQueue()
    }

    private fun changeRecentsPreference(excluded: Boolean) {
        setRecentsExcluded(excluded)
        model.setHideFromRecents(excluded)
    }

    private fun syncRecentsPreference() {
        model.settings.value?.let { setRecentsExcluded(it.hideFromRecents) }
    }

    private fun setRecentsExcluded(excluded: Boolean) {
        val activityManager = getSystemService(ActivityManager::class.java)
        for (task in activityManager.appTasks) {
            try {
                task.setExcludeFromRecents(excluded)
            } catch (_: IllegalArgumentException) {
                // A task can disappear between listing it and changing its flags.
            }
        }
    }

    private fun refreshHealth() {
        permissions.value = PermissionHealth(
            listenerGranted = packageName in NotificationManagerCompat.getEnabledListenerPackages(this),
            smsGranted = smsPermissions.all(::granted),
            batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            notificationsAllowed = NotificationManagerCompat.from(this).areNotificationsEnabled()
        )
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun refreshHealthAndBinding() {
        refreshHealth()
        if (!permissions.value.listenerGranted || ExpenseNotificationListener.connected.value) return
        try {
            NotificationListenerService.requestRebind(ComponentName(this, ExpenseNotificationListener::class.java))
        } catch (_: SecurityException) {
            // The system grant can be revoked between reading it and requesting a bind.
            refreshHealth()
        }
    }

    private fun recheck() {
        refreshHealthAndBinding()
        model.recoverCredentials()
    }

    private fun grantSms(snapshot: SettingsSnapshot) {
        val missing = smsPermissions.filterNot(::granted)
        if (missing.isEmpty()) return
        if (snapshot.smsPermissionRequested && missing.none(::shouldShowRequestPermissionRationale)) {
            openDetails()
            return
        }
        lifecycleScope.launch {
            model.noteSmsRequest()
            sms.launch(missing.toTypedArray())
        }
    }

    private fun grantBattery() {
        if (!openSystem(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()))) {
            openSystem(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openDetails() {
        openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()))
    }

    private fun packageUri() = Uri.fromParts("package", packageName, null)

    private fun openSystem(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    companion object {
        private val smsPermissions = listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
    }
}

data class Dashboard(
    val counters: Counters? = null,
    val pending: Int = 0,
    val history: List<HistoryEntry> = emptyList(),
    val listenerBound: Boolean = false,
    val staging: StagingStatus = StagingStatus(0, null, null)
)

data class FormStatus(
    val busy: Boolean = false,
    val error: Boolean = false,
    val waiting: Boolean = false,
    val message: String? = null,
    val savedRevision: Int = 0
)

class ExpenseViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ExpenseApplication
    val settings = app.settings.snapshots.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val dashboard = combine(
        app.repository.counters, app.repository.pending, app.repository.history, ExpenseNotificationListener.connected,
        app.repository.staging
    ) { counters, pending, history, listener, staging ->
        Dashboard(counters, pending + staging.count, history, listener, staging)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Dashboard())

    private val currentForm = MutableStateFlow(FormStatus())
    val form = currentForm.asStateFlow()
    private val currentExtensions = MutableStateFlow<String?>(null)
    val extensions = currentExtensions.asStateFlow()

    fun submit(rawAddress: String, rawSecret: String, mode: ProtocolMode, sendTest: Boolean) {
        if (currentForm.value.busy) return
        val split = if (mode == ProtocolMode.OPENMAUSBOT) WebhookEndpoint.split(rawAddress.trim(), BuildConfig.DEBUG) else null
        val address = split?.address ?: rawAddress.trim()
        val secret = split?.secret ?: rawSecret
        val revision = currentForm.value.savedRevision
        val error = when {
            !WebhookEndpoint.valid(address, BuildConfig.DEBUG, mode) -> "请输入当前协议的有效 HTTPS Webhook 地址"
            secret.isNotEmpty() && !WebhookEndpoint.validSecret(secret, mode) -> "请输入有效的 Webhook 密钥"
            secret.isEmpty() && (settings.value?.hasSecret != true || settings.value?.mode != mode) -> "请填写当前协议的 Webhook 密钥"
            else -> null
        }
        if (error != null) {
            currentForm.value = FormStatus(error = true, message = error, savedRevision = revision)
            return
        }
        currentForm.value = FormStatus(busy = true, savedRevision = revision)
        viewModelScope.launch {
            var saved = revision
            try {
                withContext(Dispatchers.IO) { app.saveWebhook(address, secret, mode) }
                saved += 1
                currentForm.value = FormStatus(busy = sendTest, savedRevision = saved)
                if (sendTest) {
                    val result = withContext(Dispatchers.IO) { app.sendTest() }
                    currentForm.value = FormStatus(
                        error = result.outcome != WebhookOutcome.SENT,
                        waiting = result.httpCode in setOf(409, 429, 503),
                        message = if (result.outcome == WebhookOutcome.SENT) {
                            "测试推送已送达冥冥，未写入账本"
                        } else webhookFeedback(result.errorKey, mode) ?: "推送未完成，请核对配置",
                        savedRevision = saved
                    )
                } else {
                    currentForm.value = FormStatus(message = "直推配置已保存", savedRevision = saved)
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (_: Exception) {
                currentForm.value = FormStatus(
                    error = true, message = "无法保存或使用 Webhook 密钥，请重新输入后重试", savedRevision = saved
                )
            }
        }
    }

    fun setProfile(profile: BatchProfile) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { app.changeProfile(profile) }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (_: Exception) {
                currentForm.value = currentForm.value.copy(error = true, message = "攒批档位保存失败，请重试")
            }
        }
    }

    fun setChannel(channel: Channel, enabled: Boolean) {
        app.quietly { app.settings.setChannel(channel, enabled) }
    }

    fun setHideFromRecents(excluded: Boolean) {
        viewModelScope.launch {
            try {
                app.settings.setHideFromRecents(excluded)
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (_: java.io.IOException) {
                // On the next resume, reapply the last successfully saved preference.
            }
        }
    }

    fun setRomCheck(name: String, checked: Boolean) {
        app.quietly { app.settings.setRomCheck(name, checked) }
    }

    fun saveExtensions(rawNumbers: String, rawPackages: String, rawKeywords: String) {
        fun parts(text: String) = text.split(',', '，', '\n').map(String::trim).filter(String::isNotEmpty).toSet()
        val numbers = parts(rawNumbers)
        val packages = parts(rawPackages)
        val keywords = parts(rawKeywords)
        if (!numbers.all(ExpenseFilterEngine::validExtraBankNumber)) {
            currentExtensions.value = "银行短号须为至少 5 位数字，普通 11 位手机号禁止添加。"
            return
        }
        if (!packages.all { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) }) {
            currentExtensions.value = "请输入有效的银行 App 包名。"
            return
        }
        viewModelScope.launch {
            try {
                app.settings.setExtensions(numbers, packages, keywords)
                currentExtensions.value = "补充规则已保存。"
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (_: Exception) {
                currentExtensions.value = "无法保存补充规则，请重试。"
            }
        }
    }

    suspend fun noteSmsRequest() {
        try {
            app.settings.noteSmsPermissionRequest()
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            // The system permission request can still proceed.
        }
    }

    fun resumeQueue() {
        app.quietly { app.recoverQueue() }
    }

    fun recoverCredentials() {
        app.quietly { app.settings.credentials(); app.recoverQueue() }
    }

    fun retry(id: Long? = null) {
        app.quietly {
            app.resend(id)
        }
    }
}
