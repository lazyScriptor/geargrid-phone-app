package live.geargrid.phone.sms

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telephony.SmsManager

/**
 * Abstraction over Android's [SmsManager] so unit and instrumented tests can swap in a fake transport
 * that records sends and simulates any result code without touching real SIMs.
 */
interface SmsTransport {
    fun divideMessage(subscriptionId: Int?, body: String): List<String>
    fun sendMultipart(
        subscriptionId: Int?,
        destination: String,
        parts: List<String>,
        messageId: Long,
        leaseToken: String
    )
}

class AndroidSmsTransport(private val context: Context) : SmsTransport {

    private fun managerFor(subscriptionId: Int?): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (subscriptionId != null && subscriptionId > 0) {
                base.createForSubscriptionId(subscriptionId)
            } else {
                base
            }
        } else {
            @Suppress("DEPRECATION")
            if (subscriptionId != null && subscriptionId > 0) {
                SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
            } else {
                SmsManager.getDefault()
            }
        }
    }

    override fun divideMessage(subscriptionId: Int?, body: String): List<String> {
        val divided = runCatching { managerFor(subscriptionId).divideMessage(body) }.getOrNull()
        return if (!divided.isNullOrEmpty()) divided else SmsSegmenter.split(body)
    }

    override fun sendMultipart(
        subscriptionId: Int?,
        destination: String,
        parts: List<String>,
        messageId: Long,
        leaseToken: String
    ) {
        val manager = managerFor(subscriptionId)
        val arrayListParts = ArrayList(parts)
        val sentIntents = ArrayList<PendingIntent>(parts.size)
        val deliveredIntents = ArrayList<PendingIntent>(parts.size)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        for (index in parts.indices) {
            val sentIntent = Intent(context, SmsResultReceiver::class.java).apply {
                action = SmsResultReceiver.ACTION_SMS_SENT
                putExtra(SmsResultReceiver.EXTRA_MESSAGE_ID, messageId)
                putExtra(SmsResultReceiver.EXTRA_PART_INDEX, index)
                putExtra(SmsResultReceiver.EXTRA_PARTS_TOTAL, parts.size)
                putExtra(SmsResultReceiver.EXTRA_LEASE_TOKEN, leaseToken)
            }
            val deliveredIntent = Intent(context, SmsResultReceiver::class.java).apply {
                action = SmsResultReceiver.ACTION_SMS_DELIVERED
                putExtra(SmsResultReceiver.EXTRA_MESSAGE_ID, messageId)
                putExtra(SmsResultReceiver.EXTRA_PART_INDEX, index)
                putExtra(SmsResultReceiver.EXTRA_PARTS_TOTAL, parts.size)
                putExtra(SmsResultReceiver.EXTRA_LEASE_TOKEN, leaseToken)
            }
            val baseCode = ((messageId and 0xFFFFF).toInt() * 100) + index
            sentIntents.add(PendingIntent.getBroadcast(context, baseCode, sentIntent, flags))
            deliveredIntents.add(PendingIntent.getBroadcast(context, baseCode + 50, deliveredIntent, flags))
        }

        manager.sendMultipartTextMessage(destination, null, arrayListParts, sentIntents, deliveredIntents)
    }
}
