package live.geargrid.phone

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import live.geargrid.phone.api.DeviceApiClient
import org.json.JSONObject

/**
 * Tells the server about this phone's Android permissions whenever they change.
 *
 * They used to be reported only at pairing, so permissions granted afterwards in Android Settings
 * never reached the server and the device card kept showing them as off.
 */
object DeviceStateReporter {

    private const val PREFS = "geargrid_state_report"
    private const val KEY_LAST_SENT = "last_sent_state"

    /** Optional hook for additional channel state (e.g. WhatsApp in Part C). */
    @Volatile
    var extraStateContributor: ((Context, CredentialStore, JSONObject) -> Unit)? = null

    fun currentState(context: Context): JSONObject {
        val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val store = CredentialStore(context)
        val has = { perm: String ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
        val sims = live.geargrid.phone.messaging.SimHelper.listSims(context)
        val sentBySim = live.geargrid.phone.messaging.DeviceBurstLimiter.sentTodayBySim(context)
        val battery = live.geargrid.phone.messaging.MessagingHeartbeat.batteryPercent(context)
        val charging = live.geargrid.phone.messaging.MessagingHeartbeat.isCharging(context)
        val signalObj = JSONObject().apply {
            sims.forEach { sim -> if (sim.signalLevel != null) put(sim.subscriptionId, sim.signalLevel) }
        }
        val sentObj = JSONObject().apply {
            sentBySim.forEach { (k, v) -> put(k, v) }
        }
        return JSONObject().apply {
            put("call_screening_role", roleManager?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true)
            put("overlay_permission", Settings.canDrawOverlays(context))
            put(
                "notifications_permission",
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || has(Manifest.permission.POST_NOTIFICATIONS),
            )
            put("contacts_permission", has(Manifest.permission.READ_CONTACTS))
            put(
                "call_log_permission",
                has(Manifest.permission.READ_CALL_LOG) && has(Manifest.permission.READ_PHONE_STATE),
            )
            put("battery_optimization_exempt", pm?.isIgnoringBatteryOptimizations(context.packageName) == true)
            put("sms_permission", has(Manifest.permission.SEND_SMS))
            put("sms_paused", store.isSmsPaused())
            put("sims", live.geargrid.phone.messaging.SimHelper.listSimsAsJson(context))
            put("sent_today_by_sim", sentObj)
            store.getLastSmsResult()?.let { put("last_sms_result", it) }
            store.getLastSmsResultAt()?.let { put("last_sms_result_at", it) }
            if (battery != null) put("battery_percent", battery)
            put("charging", charging)
            put("signal_by_sim", signalObj)
            put("os_skin", live.geargrid.phone.messaging.SimHelper.detectOsSkin())
            put("os_version", ("Android " + (Build.VERSION.RELEASE ?: "")).trim())
            put("device_model", "${Build.MANUFACTURER ?: ""} ${Build.MODEL ?: ""}".trim())
            extraStateContributor?.invoke(context, store, this)
        }
    }

    /** Sends the state in the background if it differs from what was last sent. */
    fun reportIfChanged(context: Context, appVersion: String) {
        val appContext = context.applicationContext
        val store = CredentialStore(appContext)
        if (!store.hasCredentials()) return
        val state = currentState(appContext)
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val serialized = state.toString()
        if (prefs.getString(KEY_LAST_SENT, null) == serialized) return

        CoroutineScope(Dispatchers.IO).launch {
            try {
                DeviceApiClient(store).post("/device/register", JSONObject().apply {
                    put("app_version", appVersion)
                    put("contact_sync_enabled", store.isContactSyncEnabled())
                    put("reported_state", state)
                })
                prefs.edit().putString(KEY_LAST_SENT, serialized).apply()
            } catch (_: Exception) {
                // Not saved as sent, so the next resume tries again.
            }
        }
    }
}
