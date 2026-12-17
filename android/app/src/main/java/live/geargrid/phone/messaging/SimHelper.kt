package live.geargrid.phone.messaging

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import live.geargrid.phone.CredentialStore
import org.json.JSONArray
import org.json.JSONObject

data class SimInfo(
    val subscriptionId: String,
    val slotIndex: Int,
    val carrierName: String,
    val displayName: String,
    val isReady: Boolean,
    val signalLevel: Int? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("subscription_id", subscriptionId)
        put("slot_index", slotIndex)
        put("carrier_name", carrierName)
        put("display_name", displayName)
        put("is_ready", isReady)
        if (signalLevel != null) put("signal_level", signalLevel)
    }
}

object SimHelper {

    fun hasReadPhoneState(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun hasSendSmsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun isAirplaneModeOn(context: Context): Boolean =
        runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)

    fun listSims(context: Context): List<SimInfo> {
        if (!hasReadPhoneState(context)) return emptyList()
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val tm = context.getSystemService(TelephonyManager::class.java)
        val activeList = runCatching { sm.activeSubscriptionInfoList }.getOrNull() ?: return emptyList()
        return activeList.map { info ->
            val subId = info.subscriptionId
            val slot = info.simSlotIndex
            val carrier = info.carrierName?.toString()?.trim().orEmpty()
            val display = info.displayName?.toString()?.trim().orEmpty()
                .ifBlank { carrier.ifBlank { "SIM ${slot + 1}" } }
            val ready = runCatching {
                tm?.getSimState(slot) == TelephonyManager.SIM_STATE_READY
            }.getOrDefault(true)
            val signal = runCatching {
                tm?.createForSubscriptionId(subId)?.signalStrength?.level
            }.getOrNull()
            SimInfo(
                subscriptionId = subId.toString(),
                slotIndex = slot,
                carrierName = carrier.ifBlank { display },
                displayName = display,
                isReady = ready,
                signalLevel = signal
            )
        }.sortedBy { it.slotIndex }
    }

    fun listSimsAsJson(context: Context): JSONArray {
        val arr = JSONArray()
        listSims(context).forEach { arr.put(it.toJson()) }
        return arr
    }

    /**
     * Migrates a legacy display-name SIM filter (e.g. "Dialog") to the stable Android subscriptionId.
     * Pure function so unit tests can verify without Android framework classes.
     */
    fun resolveMigratedSimFilter(currentFilter: String?, sims: List<SimInfo>): String? {
        val trimmed = currentFilter?.trim()?.takeIf { it.isNotEmpty() && it != "all" } ?: return null
        if (sims.any { it.subscriptionId == trimmed }) return trimmed
        // Already a numeric subscription id that isn't currently inserted — keep as-is.
        if (trimmed.all { it.isDigit() }) return trimmed
        val match = sims.firstOrNull {
            it.displayName.equals(trimmed, ignoreCase = true) ||
                it.carrierName.equals(trimmed, ignoreCase = true) ||
                "${it.displayName} (SIM ${it.slotIndex + 1})".equals(trimmed, ignoreCase = true)
        }
        return match?.subscriptionId ?: trimmed
    }

    fun migrateStoredSimFilterIfNeeded(context: Context, store: CredentialStore): String? {
        val current = store.getSimFilter() ?: return null
        val sims = listSims(context)
        if (sims.isEmpty()) return current
        val migrated = resolveMigratedSimFilter(current, sims)
        if (migrated != null && migrated != current) {
            store.setSimFilter(migrated)
        }
        return migrated
    }

    /**
     * Resolves a CallLog PHONE_ACCOUNT_ID to a matching SimInfo when possible,
     * so call events carry stable sim_subscription_id and sim_slot.
     */
    fun matchSimForCallAccount(accountId: String?, sims: List<SimInfo>): SimInfo? {
        val raw = accountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        sims.firstOrNull { it.subscriptionId == raw }?.let { return it }
        sims.firstOrNull { raw.contains(it.subscriptionId) }?.let { return it }
        sims.firstOrNull { it.displayName.equals(raw, ignoreCase = true) }?.let { return it }
        return null
    }

    /** Best-effort detection of OEM OS skin (e.g. Vivo Funtouch OS / OriginOS) for reported_state. */
    fun detectOsSkin(): String {
        val manufacturer = (Build.MANUFACTURER ?: "").lowercase()
        val vivoDisplay = getSystemProperty("ro.vivo.os.build.display.id")
        if (vivoDisplay.isNotEmpty()) return vivoDisplay
        val vivoVersion = getSystemProperty("ro.vivo.os.version")
        if (vivoVersion.isNotEmpty()) return "Funtouch OS $vivoVersion"
        if (manufacturer.contains("vivo") || manufacturer.contains("iqoo")) return "Funtouch/OriginOS"
        val oneUi = getSystemProperty("ro.build.version.oneui")
        if (oneUi.isNotEmpty()) return "One UI $oneUi"
        val miui = getSystemProperty("ro.miui.ui.version.name")
        if (miui.isNotEmpty()) return "MIUI $miui"
        return "Android ${Build.VERSION.RELEASE ?: ""}".trim()
    }

    private fun getSystemProperty(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")
}
