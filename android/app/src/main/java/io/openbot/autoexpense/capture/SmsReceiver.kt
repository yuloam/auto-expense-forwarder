package io.openbot.autoexpense.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import io.openbot.autoexpense.domain.SmsPart
import io.openbot.autoexpense.domain.mergeSmsParts
import io.openbot.autoexpense.expenseApplication
import kotlinx.coroutines.CancellationException

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val pending = goAsync()
        val receivedAt = System.currentTimeMillis()
        context.expenseApplication.quietly {
            try {
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (messages.isEmpty() || messages.any { it == null || it.originatingAddress.isNullOrBlank() || it.messageBody == null }) {
                    return@quietly
                }
                val parts = messages.map { SmsPart(it.originatingAddress.orEmpty(), it.messageBody.orEmpty()) }
                context.expenseApplication.processSms(mergeSmsParts(parts, receivedAt))
            } catch (canceled: CancellationException) {
                throw canceled
            } finally {
                pending.finish()
            }
        }
    }
}
