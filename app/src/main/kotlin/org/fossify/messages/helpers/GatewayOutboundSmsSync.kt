package org.fossify.messages.helpers

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.fossify.messages.services.GatewaySyncService
import java.io.OutputStreamWriter
import java.net.HttpURLConnection

object GatewayOutboundSmsSync {
    private const val TAG = "GatewayOutboundSmsSync"
    private const val PREFS_NAME = "gateway_prefs"
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 4_000
    private const val OUTBOUND_SMS_LOOKBACK_MS = 24 * 60 * 60 * 1000L
    private const val MAX_OUTBOUND_SMS_SCAN = 100

    private data class OutboundSms(
        val recipient: String,
        val body: String,
        val sentAt: Long
    )

    fun handleSmsPartResult(
        context: Context,
        messageUri: Uri?,
        resultCode: Int,
        partIndex: Int,
        partCount: Int
    ) {
        if (messageUri == null) return
        val messageId = messageUri.lastPathSegment ?: return
        val outboundSms = readOutboundSms(context, messageUri) ?: return
        if (!NetGuardMessageFilter.isNetGuardClientMessage(outboundSms.body)) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_enabled", false)) return

        val messageKey = GatewaySyncState.messageKey(outboundSms.recipient, outboundSms.body)
        val partProgress = GatewaySyncState.recordSmsPartResult(
            context = context,
            messageId = messageId,
            partIndex = partIndex,
            partCount = partCount,
            succeeded = resultCode == Activity.RESULT_OK
        )

        val carrierStatus = when (partProgress) {
            GatewaySyncState.SmsPartProgress.PENDING -> null
            GatewaySyncState.SmsPartProgress.SENT -> "sent"
            GatewaySyncState.SmsPartProgress.FAILED -> "failed"
        }
        if (carrierStatus != null) {
            val outboundId = outboundId(context, messageId, outboundSms.sentAt)
            GatewaySyncState.markPending(context, messageKey, messageId)
            GatewaySyncState.enqueueOutboundSms(
                context,
                GatewaySyncState.PendingOutboundSms(
                    messageId = outboundId,
                    localMessageId = messageId,
                    recipient = outboundSms.recipient,
                    body = outboundSms.body,
                    sentAt = outboundSms.sentAt,
                    carrierStatus = carrierStatus
                )
            )
            syncPendingOutboundSms(context, outboundId)
        } else {
            GatewaySyncState.markPending(context, messageKey, messageId)
        }
        refreshMessages()
    }

    fun syncPendingOutboundSms(context: Context, onlyMessageId: String? = null) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_enabled", false)) return
        val token = prefs.getString("api_token", "").orEmpty()
        if (token.isBlank()) {
            Log.w(TAG, "Gateway is enabled but has no API token; queued NetGuard SMS remain pending")
            return
        }

        val serverUrl = GatewaySyncService.getConfiguredServerUrl(prefs)
        GatewaySyncState.getPendingOutboundSms(context)
            .filter { onlyMessageId == null || it.messageId == onlyMessageId }
            .forEach { sms ->
            when (val result = postOutboundSms(serverUrl, token, sms)) {
                PostResult.SYNCED -> {
                    GatewaySyncState.removePendingOutboundSms(context, sms.messageId)
                    val messageKey = GatewaySyncState.messageKey(sms.recipient, sms.body)
                    GatewaySyncState.markSynced(context, messageKey, sms.localMessageId)
                }
                PostResult.RETRY -> {
                    Log.w(TAG, "Could not sync outbound NetGuard SMS yet; it remains queued")
                }
                is PostResult.REJECTED -> {
                    GatewaySyncState.removePendingOutboundSms(context, sms.messageId)
                    val messageKey = GatewaySyncState.messageKey(sms.recipient, sms.body)
                    GatewaySyncState.markFailed(
                        context,
                        messageKey,
                        sms.localMessageId,
                        reason = "DJANGO_HTTP:${result.statusCode}"
                    )
                }
            }
        }
        refreshMessages()
    }

    fun syncRecentOutboundSms(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("gateway_enabled", false) || prefs.getString("api_token", "").isNullOrBlank()) {
            return
        }

        val cutoffMs = System.currentTimeMillis() - OUTBOUND_SMS_LOOKBACK_MS
        val syncedIds = prefs.getStringSet(GatewaySyncState.SYNCED_KEY, emptySet()) ?: emptySet()
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE
                ),
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.TYPE} IN (?, ?)",
                arrayOf(
                    cutoffMs.toString(),
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                    Telephony.Sms.MESSAGE_TYPE_FAILED.toString()
                ),
                "${Telephony.Sms.DATE} DESC LIMIT $MAX_OUTBOUND_SMS_SCAN"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(Telephony.Sms._ID)
                val recipientIndex = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIndex = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIndex = cursor.getColumnIndex(Telephony.Sms.DATE)
                val typeIndex = cursor.getColumnIndex(Telephony.Sms.TYPE)

                while (cursor.moveToNext()) {
                    if (idIndex < 0 || recipientIndex < 0 || bodyIndex < 0 || dateIndex < 0 || typeIndex < 0) break
                    val localMessageId = cursor.getLong(idIndex).toString()
                    val recipient = cursor.getString(recipientIndex).orEmpty().trim()
                    val body = cursor.getString(bodyIndex).orEmpty()
                    val sentAt = cursor.getLong(dateIndex)
                    val carrierStatus = if (
                        cursor.getInt(typeIndex) == Telephony.Sms.MESSAGE_TYPE_FAILED
                    ) "failed" else "sent"
                    if (
                        localMessageId in syncedIds ||
                        recipient.isBlank() ||
                        !NetGuardMessageFilter.isNetGuardClientMessage(body)
                    ) continue

                    val messageKey = GatewaySyncState.messageKey(recipient, body)
                    val messageId = outboundId(context, localMessageId, sentAt)
                    GatewaySyncState.markPending(context, messageKey, localMessageId)
                    GatewaySyncState.enqueueOutboundSms(
                        context,
                        GatewaySyncState.PendingOutboundSms(
                            messageId = messageId,
                            localMessageId = localMessageId,
                            recipient = recipient,
                            body = body,
                            sentAt = sentAt,
                            carrierStatus = carrierStatus
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error scanning recent outbound SMS for NetGuard messages", e)
        }
    }

    private sealed class PostResult {
        object SYNCED : PostResult()
        object RETRY : PostResult()
        data class REJECTED(val statusCode: Int) : PostResult()
    }

    private fun postOutboundSms(
        serverUrl: String,
        token: String,
        sms: GatewaySyncState.PendingOutboundSms
    ): PostResult {
        var connection: HttpURLConnection? = null
        return try {
            val url = GatewayApiUrl.build(serverUrl, "api/v1/communications/gateway/outbound/sent/")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Gateway-Token", token)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
            }

            val payload = JSONObject().apply {
                put("message_id", sms.messageId)
                put("recipient_phone", sms.recipient)
                put("message_body", sms.body)
                put("carrier_status", sms.carrierStatus)
            }
            OutputStreamWriter(connection.outputStream).use { it.write(payload.toString()) }

            when (val code = connection.responseCode) {
                408, 429 -> {
                    Log.w(TAG, "Django returned HTTP $code for an outbound NetGuard SMS")
                    PostResult.RETRY
                }
                in 200..299 -> PostResult.SYNCED
                in 400..499 -> {
                    Log.e(TAG, "Django rejected an outbound NetGuard SMS with HTTP $code")
                    PostResult.REJECTED(code)
                }
                else -> {
                    Log.w(TAG, "Django returned HTTP $code for an outbound NetGuard SMS")
                    PostResult.RETRY
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing outbound NetGuard SMS to Django: ${e.message}")
            PostResult.RETRY
        } finally {
            connection?.disconnect()
        }
    }

    private fun readOutboundSms(context: Context, uri: Uri): OutboundSms? {
        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )
        return context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val recipientIndex = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIndex = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIndex = cursor.getColumnIndex(Telephony.Sms.DATE)
            if (recipientIndex < 0 || bodyIndex < 0 || dateIndex < 0) return@use null
            val recipient = cursor.getString(recipientIndex).orEmpty().trim()
            val body = cursor.getString(bodyIndex).orEmpty()
            val sentAt = cursor.getLong(dateIndex)
            if (recipient.isBlank() || body.isBlank()) null else             OutboundSms(recipient, body, sentAt)
        }
    }

    private fun outboundId(context: Context, messageId: String, sentAt: Long): String =
        "${context.packageName}:$messageId:$sentAt"
}
