package io.openbot.autoexpense.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.openbot.autoexpense.expenseApplication

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        val app = context.expenseApplication
        app.quietly {
            try {
                app.recoverQueue()
            } finally {
                pending.finish()
            }
        }
    }
}
