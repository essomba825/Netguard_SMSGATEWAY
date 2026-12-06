package org.fossify.messages.helpers

import android.content.Context
import android.telephony.PhoneNumberUtils
import android.util.Log
import org.json.JSONException
import org.json.JSONObject

object GatewaySyncState {
    private const val PREFS_NAME = "gateway_prefs"
    const val PENDING_KEY = "pending_msg_hashes"
    const val SYNCED_KEY = "synced_msg_hashes"
    const val FAILED_KEY = "failed_msg_hashes"
    private const val PART_RESULTS_PREFIX = "sms_part_results_"
    private const val OUTBOUND_SMS_PREFIX = "pending_outbound_sms_"
    private const val FAILURE_REASON_PREFIX = "gateway_failure_reason_"

    private val lock = Any()

    data class PendingOutboundSms(
        val messageId: String,
        val localMessageId: String,
        val recipient: String,
        val body: String,
        val sentAt: Long,
        val carrierStatus: String
    )

    enum class SmsPartProgress {
        PENDING,
        SENT,
        FAILED
    }

    fun messageKey(phoneNumber: String, body: String): String {
        val normalizedPhone = PhoneNumberUtils.stripSeparators(phoneNumber.trim())
        return "$normalizedPhone:${body.hashCode()}"
    }

    fun markPending(context: Context, messageKey: String, messageId: String? = null) {
        transition(context, PENDING_KEY, setOf(SYNCED_KEY, FAILED_KEY), identifiers(messageKey, messageId))
        removeFailureReason(context, messageId)
    }

    fun markSynced(context: Context, messageKey: String?, messageId: String? = null) {
        transition(context, SYNCED_KEY, setOf(PENDING_KEY, FAILED_KEY), identifiers(messageKey, messageId))
        removeFailureReason(context, messageId)
    }

    fun markFailed(
        context: Context,
        messageKey: String?,
        messageId: String? = null,
        reason: String? = null
    ) {
        transition(context, FAILED_KEY, setOf(PENDING_KEY, SYNCED_KEY), identifiers(messageKey, messageId))
        if (!messageId.isNullOrBlank()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
                if (reason.isNullOrBlank()) remove(FAILURE_REASON_PREFIX + messageId)
                else putString(FAILURE_REASON_PREFIX + messageId, reason)
            }.apply()
        }
    }

    fun getFailureReason(context: Context, messageId: String): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(FAILURE_REASON_PREFIX + messageId, null)

    fun recordSmsPartResult(
        context: Context,
        messageId: String,
        partIndex: Int,
        partCount: Int,
        succeeded: Boolean
    ): SmsPartProgress {
        if (partCount < 1 || partIndex !in 0 until partCount) {
            return SmsPartProgress.FAILED
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = PART_RESULTS_PREFIX + messageId
        synchronized(lock) {
            val saved = prefs.getString(key, null)
            val state = try {
                if (saved == null) JSONObject() else JSONObject(saved)
            } catch (e: JSONException) {
                Log.e("GatewaySyncState", "Invalid saved SMS part state for message $messageId", e)
                prefs.edit().remove(key).apply()
                return SmsPartProgress.FAILED
            }

            if (state.has("count") && state.optInt("count") != partCount) {
                prefs.edit().remove(key).apply()
                return SmsPartProgress.FAILED
            }

            val results = state.optJSONObject("results") ?: JSONObject()
            val index = partIndex.toString()
            if (results.has(index) && results.optBoolean(index) != succeeded) {
                prefs.edit().remove(key).apply()
                return SmsPartProgress.FAILED
            }

            results.put(index, succeeded)
            state.put("count", partCount)
            state.put("results", results)
            if (results.length() < partCount) {
                prefs.edit().putString(key, state.toString()).apply()
                return SmsPartProgress.PENDING
            }

            prefs.edit().remove(key).apply()
            return if ((0 until partCount).all { results.optBoolean(it.toString(), false) }) {
                SmsPartProgress.SENT
            } else {
                SmsPartProgress.FAILED
            }
        }
    }

    fun enqueueOutboundSms(context: Context, sms: PendingOutboundSms) {
        val payload = JSONObject().apply {
            put("message_id", sms.messageId)
            put("local_message_id", sms.localMessageId)
            put("recipient", sms.recipient)
            put("body", sms.body)
            put("sent_at", sms.sentAt)
            put("carrier_status", sms.carrierStatus)
        }
        synchronized(lock) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(OUTBOUND_SMS_PREFIX + sms.messageId, payload.toString())
                .apply()
        }
    }

    fun getPendingOutboundSms(context: Context): List<PendingOutboundSms> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return synchronized(lock) {
            prefs.all.entries
                .filter { it.key.startsWith(OUTBOUND_SMS_PREFIX) }
                .mapNotNull { (key, value) ->
                    val json = value as? String ?: return@mapNotNull null
                    try {
                        val payload = JSONObject(json)
                        PendingOutboundSms(
                            messageId = payload.getString("message_id"),
                            localMessageId = payload.getString("local_message_id"),
                            recipient = payload.getString("recipient"),
                            body = payload.getString("body"),
                            sentAt = payload.getLong("sent_at"),
                            carrierStatus = payload.optString("carrier_status", "sent")
                        )
                    } catch (e: JSONException) {
                        Log.e("GatewaySyncState", "Invalid queued SMS payload at $key", e)
                        prefs.edit().remove(key).apply()
                        null
                    }
                }
                .sortedBy(PendingOutboundSms::sentAt)
        }
    }

    fun removePendingOutboundSms(context: Context, messageId: String) {
        synchronized(lock) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(OUTBOUND_SMS_PREFIX + messageId)
                .apply()
        }
    }

    private fun identifiers(messageKey: String?, messageId: String?): Set<String> =
        listOfNotNull(messageKey, messageId).filter(String::isNotBlank).toSet()

    private fun removeFailureReason(context: Context, messageId: String?) {
        if (!messageId.isNullOrBlank()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(FAILURE_REASON_PREFIX + messageId)
                .apply()
        }
    }

    private fun transition(
        context: Context,
        addTo: String,
        removeFrom: Set<String>,
        values: Set<String>
    ) {
        if (values.isEmpty()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(lock) {
            val keys = removeFrom + addTo
            val updatedSets = keys.associateWith { key ->
                prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
            }
            removeFrom.forEach { key -> updatedSets[key]?.removeAll(values) }
            updatedSets[addTo]?.addAll(values)

            prefs.edit().apply {
                updatedSets.forEach { (key, valuesForKey) -> putStringSet(key, valuesForKey) }
            }.apply()
        }
    }
}
