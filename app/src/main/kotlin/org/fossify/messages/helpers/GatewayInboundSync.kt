package org.fossify.messages.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.fossify.messages.services.GatewaySyncService
import java.io.OutputStreamWriter
import java.net.HttpURLConnection

object GatewayInboundSync {
    private const val TAG = "GatewayInboundSync"
    private const val PREFS_NAME = "gateway_prefs"

    @Synchronized
    fun syncInboundSms(
        context: Context,
        senderPhone: String,
        messageBody: String,
        localMessageId: Long? = null
    ): Boolean {
        if (
            senderPhone.isBlank() ||
            !NetGuardMessageFilter.isNetGuardClientMessage(messageBody)
        ) return false

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isGatewayEnabled = prefs.getBoolean("gateway_enabled", false)
        val serverUrl = GatewaySyncService.getConfiguredServerUrl(prefs)
        val token = prefs.getString("api_token", "") ?: ""

        if (!isGatewayEnabled || token.isBlank()) return false

        val msgHash = GatewaySyncState.messageKey(senderPhone, messageBody)
        val legacyHash = "${senderPhone.trim()}:${messageBody.hashCode()}"
        val currentSynced = prefs.getStringSet("synced_msg_hashes", emptySet()) ?: emptySet()
        if (currentSynced.contains(msgHash) || currentSynced.contains(legacyHash)) {
            GatewaySyncState.markSynced(context, msgHash, localMessageId?.toString())
            if (localMessageId != null) refreshMessages()
            return true
        }

        GatewaySyncState.markPending(context, msgHash, localMessageId?.toString())
        refreshMessages()

        var connection: HttpURLConnection? = null
        return try {
            val url = GatewayApiUrl.build(serverUrl, "api/v1/communications/gateway/inbound/")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Gateway-Token", token)
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
            }
            connection = conn

            val json = JSONObject().apply {
                put("sender_phone", senderPhone.trim())
                put("message_body", messageBody)
            }
            OutputStreamWriter(conn.outputStream).use { it.write(json.toString()) }

            val responseCode = conn.responseCode
            Log.d(TAG, "Synced inbound SMS to Django → HTTP $responseCode (from=$senderPhone, len=${messageBody.length})")

            if (responseCode in 200..299) {
                GatewaySyncState.markSynced(context, msgHash, localMessageId?.toString())
                refreshMessages()
                true
            } else {
                val errorBody = conn.errorStream?.bufferedReader()?.use { it.readText().take(400) }.orEmpty()
                GatewaySyncState.markFailed(context, msgHash, localMessageId?.toString())
                Log.w(TAG, "Django inbound sync failed: HTTP $responseCode $errorBody")
                refreshMessages()
                false
            }
        } catch (e: Exception) {
            GatewaySyncState.markFailed(context, msgHash, localMessageId?.toString())
            refreshMessages()
            Log.e(TAG, "Error syncing inbound SMS to Django: ${e.message}")
            false
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Filet de sécurité : parcourt les SMS reçus dans les 15 dernières minutes dans la boîte de réception
     * système au cas où un constructeur Android (Xiaomi, Samsung, etc.) aurait bloqué le broadcast.
     */
    fun syncRecentInboxMessages(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_enabled", false)) return
        val token = prefs.getString("api_token", "") ?: ""
        if (token.isBlank()) return

        val cutoffMs = System.currentTimeMillis() - (15 * 60 * 1000L)
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                "${Telephony.Sms.DATE} >= ?",
                arrayOf(cutoffMs.toString()),
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Telephony.Sms._ID)
                val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else null
                    val addr = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else ""
                    val body = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else ""
                    if (addr.isNotBlank() && body.isNotBlank()) {
                        syncInboundSms(context, addr, body, id)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning recent inbox SMS: ${e.message}")
        }
    }
}
