package io.openbot.autoexpense.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import io.openbot.autoexpense.domain.NotificationEvent
import io.openbot.autoexpense.expenseApplication

class DebugNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "io.openbot.autoexpense.debug.INJECT_NOTIFICATION") return
        val pending = goAsync()
        val app = context.expenseApplication
        app.quietly {
            try {
                fun decode(key: String): String = intent.getStringExtra(key)?.let {
                    Base64.decode(it, Base64.NO_WRAP).toString(Charsets.UTF_8)
                }.orEmpty()
                val source = intent.getStringExtra("package") ?: return@quietly
                app.processNotification(
                    NotificationEvent(
                        packageName = source,
                        title = decode("title64"),
                        subText = decode("sub64"),
                        text = decode("text64"),
                        bigText = decode("big64"),
                        receivedAt = System.currentTimeMillis(),
                        groupSummary = intent.getBooleanExtra("summary", false),
                        ongoing = intent.getBooleanExtra("ongoing", false),
                        groupConversation = intent.getBooleanExtra("group", false),
                        conversationTitle = decode("conversation64")
                    ),
                    localTestOnly = true
                )
            } finally {
                pending.finish()
            }
        }
    }
}
