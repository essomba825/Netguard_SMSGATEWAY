package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.helpers.GatewayInboundSync

/**
 * Reçoit les SMS entrants (SMS_RECEIVED) même lorsque l'application n'est PAS
 * l'application SMS par défaut du téléphone, et les transmet au backend NetGuard.
 */
class InboundGatewaySmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val pending = goAsync()
        val appContext = context.applicationContext

        ensureBackgroundThread {
            try {
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (parts.isEmpty()) return@ensureBackgroundThread

                val address = parts.lastOrNull()?.originatingAddress.orEmpty()
                val body = buildString { parts.forEach { append(it.messageBody.orEmpty()) } }
                if (address.isNotBlank() && body.isNotBlank()) {
                    GatewayInboundSync.syncInboundSms(
                        context = appContext,
                        senderPhone = address,
                        messageBody = body
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }
}
