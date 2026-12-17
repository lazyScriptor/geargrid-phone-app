package live.geargrid.phone.sms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.messaging.OutboundReportQueue
import java.util.concurrent.ConcurrentHashMap

data class SmsPartOutcome(
    val ok: Boolean,
    val errorCode: String? = null,
    val detail: String? = null
)

data class SmsAggregateResult(
    val allSucceeded: Boolean,
    val timedOut: Boolean,
    val firstErrorCode: String? = null,
    val detail: String? = null
)

/**
 * In-memory coordinator that collects sent PendingIntent callbacks for every part of a multipart SMS
 * and wakes [SmsSendJobRunner] as soon as all parts report (or times out after 60 s).
 */
object SmsPendingTracker {
    private class PendingBatch(val partsTotal: Int) {
        val outcomes = ConcurrentHashMap<Int, SmsPartOutcome>()
        val done = CompletableDeferred<SmsAggregateResult>()

        fun record(partIndex: Int, outcome: SmsPartOutcome) {
            outcomes[partIndex] = outcome
            if (outcomes.size >= partsTotal && !done.isCompleted) {
                val failed = outcomes.values.firstOrNull { !it.ok }
                done.complete(
                    if (failed == null) {
                        SmsAggregateResult(allSucceeded = true, timedOut = false)
                    } else {
                        SmsAggregateResult(
                            allSucceeded = false,
                            timedOut = false,
                            firstErrorCode = failed.errorCode ?: "generic_failure",
                            detail = failed.detail
                        )
                    }
                )
            }
        }
    }

    private val batches = ConcurrentHashMap<Long, PendingBatch>()

    fun register(messageId: Long, partsTotal: Int) {
        batches[messageId] = PendingBatch(partsTotal.coerceAtLeast(1))
    }

    fun recordPart(messageId: Long, partIndex: Int, outcome: SmsPartOutcome) {
        batches[messageId]?.record(partIndex, outcome)
    }

    suspend fun awaitAll(messageId: Long, timeoutMs: Long = 60_000L): SmsAggregateResult {
        val batch = batches[messageId] ?: return SmsAggregateResult(false, timedOut = true)
        return try {
            withTimeoutOrNull(timeoutMs) { batch.done.await() }
                ?: SmsAggregateResult(
                    allSucceeded = false,
                    timedOut = true,
                    firstErrorCode = "unverified",
                    detail = "Timed out waiting for SMS sent callbacks (${batch.outcomes.size}/${batch.partsTotal})"
                )
        } finally {
            batches.remove(messageId)
        }
    }

    fun clear(messageId: Long) {
        batches.remove(messageId)
    }
}

class SmsResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val messageId = intent.getLongExtra(EXTRA_MESSAGE_ID, -1L)
        if (messageId <= 0L) return
        val partIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0)
        val leaseToken = intent.getStringExtra(EXTRA_LEASE_TOKEN)

        when (intent.action) {
            ACTION_SMS_SENT -> {
                val outcome = mapResultCode(resultCode)
                SmsPendingTracker.recordPart(messageId, partIndex, outcome)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val dao = AppDatabase.getInstance(context.applicationContext).outboundJobDao()
                        dao.recordPartResult(
                            messageId = messageId,
                            okDelta = if (outcome.ok) 1 else 0,
                            failDelta = if (outcome.ok) 0 else 1,
                            errorCode = outcome.errorCode
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_SMS_DELIVERED -> {
                if (resultCode != Activity.RESULT_OK) return
                val appContext = context.applicationContext
                val store = CredentialStore(appContext)
                if (!store.hasCredentials()) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        OutboundReportQueue.report(
                            context = appContext,
                            store = store,
                            messageId = messageId,
                            event = "delivered",
                            leaseToken = leaseToken
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_SMS_SENT = "live.geargrid.phone.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "live.geargrid.phone.SMS_DELIVERED"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_PART_INDEX = "part_index"
        const val EXTRA_PARTS_TOTAL = "parts_total"
        const val EXTRA_LEASE_TOKEN = "lease_token"

        fun mapResultCode(resultCode: Int): SmsPartOutcome = when (resultCode) {
            Activity.RESULT_OK -> SmsPartOutcome(ok = true)
            SmsManager.RESULT_ERROR_RADIO_OFF ->
                SmsPartOutcome(ok = false, errorCode = "radio_off", detail = "Radio off")
            SmsManager.RESULT_ERROR_NO_SERVICE ->
                SmsPartOutcome(ok = false, errorCode = "no_service", detail = "No mobile service")
            SmsManager.RESULT_ERROR_NULL_PDU ->
                SmsPartOutcome(ok = false, errorCode = "null_pdu", detail = "Null PDU")
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED ->
                SmsPartOutcome(ok = false, errorCode = "limit_prompt", detail = "Android SMS rate limit reached (code $resultCode)")
            else ->
                SmsPartOutcome(ok = false, errorCode = "generic_failure", detail = "SmsManager error $resultCode")
        }
    }
}
