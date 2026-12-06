package org.fossify.messages.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.IBinder
import android.telephony.SmsManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fossify.messages.activities.MainActivity
import org.fossify.messages.helpers.GatewaySyncState
import org.fossify.messages.helpers.GatewayApiUrl
import org.fossify.messages.helpers.refreshMessages
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class GatewaySyncService : Service() {

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var isRunning = false

    /** BroadcastReceiver wired to the Android SMS sent-intent callback. */
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: return
            val token     = intent.getStringExtra(EXTRA_TOKEN)     ?: return
            val messageId = intent.getStringExtra(EXTRA_MESSAGE_ID) ?: return
            val messageKey = intent.getStringExtra(EXTRA_MESSAGE_KEY)

            val deliveryStatus = when (resultCode) {
                android.app.Activity.RESULT_OK -> {
                    Log.d(TAG, "SMS sent OK for messageId=$messageId")
                    markMessageSynced(messageId, messageKey)
                    "sent"
                }
                else -> {
                    val errorName = when (resultCode) {
                        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "GENERIC_FAILURE"
                        SmsManager.RESULT_ERROR_NO_SERVICE      -> "NO_SERVICE"
                        SmsManager.RESULT_ERROR_NULL_PDU        -> "NULL_PDU"
                        SmsManager.RESULT_ERROR_RADIO_OFF       -> "RADIO_OFF"
                        else                                    -> "UNKNOWN($resultCode)"
                    }
                    Log.e(TAG, "SMS send FAILED for messageId=$messageId: $errorName")
                    markMessageFailed(messageId, messageKey)
                    "failed"
                }
            }

            serviceScope.launch {
                updateOutboundStatus(serverUrl, token, messageId, deliveryStatus,
                    if (deliveryStatus == "failed") "SMS send result: $resultCode" else null)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val filter = IntentFilter().apply { addAction(ACTION_SMS_SENT_PREFIX) }
        // Register for any SMS_SENT_* action — we match by prefix in the receiver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(smsSentReceiver, IntentFilter(ACTION_SMS_SENT_PREFIX), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(smsSentReceiver, IntentFilter(ACTION_SMS_SENT_PREFIX))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildServiceNotification("NetGuard SMS Gateway — Polling actif…")
        startForeground(NOTIFICATION_ID, notification)

        if (!isRunning) {
            isRunning = true
            startSyncLoop()
        }

        return START_STICKY
    }

    private fun startSyncLoop() {
        serviceScope.launch {
            Log.d(TAG, "Gateway Sync Loop started")
            while (isActive && isRunning) {
                try {
                    val prefs     = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val isEnabled = prefs.getBoolean("gateway_enabled", false)
                    val serverUrl = getConfiguredServerUrl(prefs)
                    val token     = prefs.getString("api_token", "") ?: ""

                    if (isEnabled && token.isNotBlank()) {
                        org.fossify.messages.helpers.GatewayOutboundSmsSync
                            .syncRecentOutboundSms(applicationContext)
                        org.fossify.messages.helpers.GatewayOutboundSmsSync
                            .syncPendingOutboundSms(applicationContext)
                        org.fossify.messages.helpers.GatewayInboundSync.syncRecentInboxMessages(applicationContext)
                        pollOutboundSms(serverUrl, token)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Gateway poll loop error: ${e.message}")
                }
                delay(10_000)
            }
        }
    }

    // ─── Outbound SMS polling ─────────────────────────────────────────────────

    private fun pollOutboundSms(serverUrl: String, token: String) {
        try {
            val url  = GatewayApiUrl.build(serverUrl, "api/v1/communications/gateway/outbound/pending/")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Gateway-Token", token)
                setRequestProperty("Accept", "application/json")
                connectTimeout = 6_000
                readTimeout    = 6_000
            }

            if (conn.responseCode == 200) {
                val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                val jsonArray    = JSONArray(responseText)

                Log.d(TAG, "Fetched ${jsonArray.length()} pending outbound messages")

                if (jsonArray.length() > 0) {
                    showPendingAlert(jsonArray.length())
                }

                for (i in 0 until jsonArray.length()) {
                    val msgObj    = jsonArray.getJSONObject(i)
                    val messageId = msgObj.getString("message_id")
                    val rawPhone  = msgObj.getString("recipient")
                    val body      = msgObj.getString("message")

                    // ── Bug fix #1: sanitize phone number ────────────────────
                    val cleanPhone = sanitizePhoneNumber(rawPhone)
                    if (cleanPhone.length < 7) {
                        Log.e(TAG, "Skipping messageId=$messageId — invalid phone after sanitization: '$rawPhone' → '$cleanPhone'")
                        markMessageFailed(messageId, null)
                        updateOutboundStatus(serverUrl, token, messageId, "failed",
                            "Invalid recipient phone: $rawPhone")
                        continue
                    }

                    sendPhysicalSms(serverUrl, token, messageId, cleanPhone, body)
                }
            } else {
                Log.w(TAG, "Outbound poll returned HTTP ${conn.responseCode}")
            }
            conn.disconnect()
        } catch (e: Exception) {
            Log.e(TAG, "Error polling Django outbound: ${e.message}")
        }
    }

    /**
     * Sanitizes a phone number string for use with SmsManager.
     * Strips everything after the first space/parenthesis that isn't part of the number,
     * keeping only digits, +, and hyphens.
     *
     * Examples:
     *   "+237 6 99 00 00 00 (Abonnés affectés)" → "+237699000000"
     *   "+237600000001"                          → "+237600000001"
     */
    private fun sanitizePhoneNumber(raw: String): String {
        // Take the portion before any parenthesis or bracket
        val beforeParen = raw.substringBefore('(').substringBefore('[').trim()
        // Keep only digits and leading +
        return buildString {
            var first = true
            for (ch in beforeParen) {
                when {
                    first && ch == '+' -> { append('+'); first = false }
                    ch.isDigit()       -> { append(ch); first = false }
                    ch == ' ' || ch == '-' -> { /* strip spaces/hyphens */ }
                }
            }
        }
    }

    // ─── Physical SMS dispatch ────────────────────────────────────────────────

    private fun sendPhysicalSms(
        serverUrl: String,
        token: String,
        messageId: String,
        recipient: String,
        messageBody: String
    ) {
        val messageKey = GatewaySyncState.messageKey(recipient, messageBody)
        GatewaySyncState.markPending(applicationContext, messageKey, messageId)
        refreshMessages()

        try {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                applicationContext.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }

            // ── Bug fix #2: PendingIntent for SMS_SENT callback ──────────────
            val sentAction  = "$ACTION_SMS_SENT_PREFIX.$messageId"
            val sentIntent  = Intent(sentAction).apply {
                putExtra(EXTRA_SERVER_URL, serverUrl)
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_MESSAGE_ID, messageId)
                putExtra(EXTRA_MESSAGE_KEY, messageKey)
            }

            // Register our receiver for THIS specific action
            val filter = IntentFilter(sentAction)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(smsSentReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(smsSentReceiver, filter)
            }

            val sentPendingIntent = PendingIntent.getBroadcast(
                applicationContext, messageId.hashCode(), sentIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )

            Log.d(TAG, "Sending SMS to '$recipient' (messageId=$messageId, len=${messageBody.length})")

            if (messageBody.length > 160) {
                val parts  = smsManager.divideMessage(messageBody)
                val sents  = ArrayList<PendingIntent>().apply { add(sentPendingIntent) }
                smsManager.sendMultipartTextMessage(recipient, null, parts, sents, null)
            } else {
                smsManager.sendTextMessage(recipient, null, messageBody, sentPendingIntent, null)
            }

            // Update foreground notification to reflect activity
            updateServiceNotification("📤 Envoi SMS vers $recipient…")

        } catch (e: Exception) {
            Log.e(TAG, "Exception in sendPhysicalSms for $messageId: ${e.message}")
            updateOutboundStatus(serverUrl, token, messageId, "failed", e.message ?: "Exception")
            markMessageFailed(messageId, messageKey)
        }
    }

    // ─── Django status callback ───────────────────────────────────────────────

    private fun updateOutboundStatus(
        serverUrl: String,
        token: String,
        messageId: String,
        status: String,
        errorMsg: String?
    ) {
        try {
            val url  = GatewayApiUrl.build(serverUrl, "api/v1/communications/gateway/outbound/$messageId/status/")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Gateway-Token", token)
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 6_000
                readTimeout    = 6_000
                doOutput = true
            }

            val json = JSONObject().apply {
                put("status", status)
                if (errorMsg != null) put("error_message", errorMsg)
            }

            OutputStreamWriter(conn.outputStream).use { it.write(json.toString()) }

            val code = conn.responseCode
            Log.d(TAG, "Status '$status' reported for messageId=$messageId → HTTP $code")
            conn.disconnect()
        } catch (e: Exception) {
            Log.e(TAG, "Error reporting outbound status: ${e.message}")
        }
    }

    // ─── SharedPreferences sync-state helpers ─────────────────────────────────

    private fun markMessageSynced(messageId: String, messageKey: String?) {
        GatewaySyncState.markSynced(this, messageKey, messageId)
        refreshMessages()
    }

    private fun markMessageFailed(messageId: String, messageKey: String?) {
        GatewaySyncState.markFailed(this, messageKey, messageId)
        refreshMessages()
    }

    // ─── Notifications ────────────────────────────────────────────────────────

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Silent foreground service channel
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SERVICE,
                    "NetGuard SMS Gateway Service",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setSound(null, null) }
            )

            // High-importance alert channel (sound + heads-up) for new pending SMS
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ALERT,
                    "NetGuard SMS Gateway — Alertes",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications sonores quand un SMS est en attente d'envoi"
                    enableVibration(true)
                }
            )
        }
    }

    private fun buildServiceNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setContentTitle("NetGuard SMS Gateway")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateServiceNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildServiceNotification(text))
    }

    private fun showPendingAlert(count: Int) {
        val pi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setContentTitle("📤 NetGuard SMS Gateway")
            .setContentText("$count SMS en attente d'envoi via ce téléphone")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ALERT_ID, notif)
    }

    // ─── Utility ──────────────────────────────────────────────────────────────

    override fun onDestroy() {
        isRunning = false
        serviceJob.cancel()
        try { unregisterReceiver(smsSentReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GatewaySyncService"
        const val NOTIFICATION_ID       = 9001
        const val NOTIFICATION_ALERT_ID = 9002
        const val CHANNEL_SERVICE       = "netguard_gateway_channel"
        const val CHANNEL_ALERT         = "netguard_gateway_alert_channel"
        const val PREFS_NAME            = "gateway_prefs"
        const val DEFAULT_URL           = "https://pelou.isroot.in:8444/"
        const val LOCAL_URL              = "http://10.0.2.2:8000/"
        const val LEGACY_DEFAULT_URL     = "http://192.168.0.132:8000/"
        private const val INCORRECT_PRODUCTION_URL = "https://pelou.isroot.in/api/"
        const val ACTION_SMS_SENT_PREFIX = "org.fossify.messages.SMS_SENT"
        const val EXTRA_SERVER_URL       = "server_url"
        const val EXTRA_TOKEN            = "token"
        const val EXTRA_MESSAGE_ID       = "message_id"
        const val EXTRA_MESSAGE_KEY      = "message_key"

        fun getConfiguredServerUrl(prefs: SharedPreferences): String {
            val storedServerUrl = prefs.getString("server_url", null)
            if (storedServerUrl.isNullOrBlank()) {
                return DEFAULT_URL
            }

            if (
                storedServerUrl.trimEnd('/') == LEGACY_DEFAULT_URL.trimEnd('/') ||
                storedServerUrl.trimEnd('/') == INCORRECT_PRODUCTION_URL.trimEnd('/')
            ) {
                prefs.edit().putString("server_url", DEFAULT_URL).apply()
                return DEFAULT_URL
            }

            return storedServerUrl
        }
    }
}
