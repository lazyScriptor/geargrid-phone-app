package live.geargrid.phone.messaging

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.api.DeviceApiClient
import org.json.JSONArray
import org.json.JSONObject

data class HeartbeatResult(
    val pending: Int,
    val sendersJson: String
)

/**
 * Sends POST /api/device/messages/heartbeat with each SIM's stable subscriptionId and health.
 * Additional sender providers (e.g. WhatsApp in Part C) can register extra sender items cleanly.
 */
object MessagingHeartbeat {

    @Volatile
    var extraSendersProvider: ((Context, CredentialStore, Int?) -> List<JSONObject>)? = null

    fun batteryPercent(context: Context): Int? = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else null
    }.getOrNull()

    fun isCharging(context: Context): Boolean = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }.getOrDefault(false)

    fun send(context: Context, store: CredentialStore): HeartbeatResult? {
        if (!store.hasCredentials()) return null
        val sims = SimHelper.listSims(context)
        val hasSmsPerm = SimHelper.hasSendSmsPermission(context)
        val airplane = SimHelper.isAirplaneModeOn(context)
        val battery = batteryPercent(context)

        val senders = JSONArray()
        for (sim in sims) {
            senders.put(JSONObject().apply {
                put("channel", "sms")
                put("sim_subscription_id", sim.subscriptionId.take(40))
                put("sim_slot", sim.slotIndex)
                put("sim_label", sim.displayName.take(60))
                put("reported", JSONObject().apply {
                    put("sim_ready", sim.isReady)
                    put("airplane_mode", airplane)
                    put("sms_permission", hasSmsPerm && !store.isSmsPaused())
                    if (battery != null) put("battery_percent", battery)
                })
            })
        }

        extraSendersProvider?.invoke(context, store, battery)?.forEach { senders.put(it) }
        if (senders.length() == 0) return HeartbeatResult(0, "[]")

        return runCatching {
            val res = DeviceApiClient(store).post(
                "/device/messages/heartbeat",
                JSONObject().apply { put("senders", senders) }
            )
            val data = res.optJSONObject("data") ?: res
            val returnedSenders = data.optJSONArray("senders")?.toString() ?: "[]"
            store.setSenderSummaryJson(returnedSenders)
            val pending = data.optInt("pending", 0)
            HeartbeatResult(pending = pending, sendersJson = returnedSenders)
        }.getOrNull()
    }
}
