package io.openbot.autoexpense.capture

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.openbot.autoexpense.domain.NotificationEvent
import io.openbot.autoexpense.expenseApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class ExpenseNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        binding.value = true
    }

    override fun onListenerDisconnected() {
        binding.value = false
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        binding.value = false
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val notification = sbn.notification
        val flags = notification.flags
        if (flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return
        val extras = notification.extras ?: return
        val receivedAt = System.currentTimeMillis()
        val app = expenseApplication
        app.quietly {
            fun field(key: String) = extras.getCharSequence(key)?.toString().orEmpty()
            val event = NotificationEvent(
                packageName = sbn.packageName,
                title = field(Notification.EXTRA_TITLE),
                subText = field(Notification.EXTRA_SUB_TEXT),
                text = field(Notification.EXTRA_TEXT),
                bigText = field(Notification.EXTRA_BIG_TEXT),
                receivedAt = receivedAt,
                appName = appLabel(sbn.packageName),
                groupConversation = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false),
                conversationTitle = field(Notification.EXTRA_CONVERSATION_TITLE)
            )
            app.processNotification(event)
        }
    }

    private fun appLabel(sourcePackage: String): String = try {
        @Suppress("DEPRECATION")
        val info = packageManager.getApplicationInfo(sourcePackage, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        sourcePackage
    }

    companion object {
        private val binding = MutableStateFlow(false)
        val connected = binding.asStateFlow()
    }
}
