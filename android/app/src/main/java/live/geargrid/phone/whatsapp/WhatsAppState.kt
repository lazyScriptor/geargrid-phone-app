package live.geargrid.phone.whatsapp

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import kotlinx.coroutines.CompletableDeferred
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.call.ActiveCallSession
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class WhatsAppAppInfo(
    val installed: Boolean,
    val version: String?
)

data class WhatsAppAttemptResult(
    val result: String, // "sent" | "unverified" | "not_on_whatsapp" | "app_needs_attention" | "ui_changed"
    val detail: String? = null
)

/**
 * In-memory coordinator between [WhatsAppSendJobRunner] and [GearGridWhatsAppAccessibilityService],
 * plus inspection helpers for installed WhatsApp apps, Vivo App Clone detection, lock state,
 * active calls, and rate limits.
 */
object WhatsAppRuntime {

    private const val PREFS = "geargrid_whatsapp_state"
    private const val KEY_LAST_SENT_MS = "last_sent_ms"
    private const val KEY_DAILY_DATE = "daily_date"
    private const val KEY_DAILY_COUNT = "daily_count"
    private const val KEY_UI_CHANGED_STREAK = "ui_changed_streak"
    private const val KEY_LAST_RESULT = "last_result"
    private const val KEY_LAST_RESULT_AT = "last_result_at"
    private val COLOMBO = ZoneId.of("Asia/Colombo")
    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    @Volatile
    var armedJob: ArmedWhatsAppJob? = null

    @Volatile
    var activeDeferred: CompletableDeferred<WhatsAppAttemptResult>? = null

    @Volatile
    var onSendClickedCallback: ((Long) -> Unit)? = null

    fun arm(job: ArmedWhatsAppJob, onSendClicked: (Long) -> Unit): CompletableDeferred<WhatsAppAttemptResult> {
        val deferred = CompletableDeferred<WhatsAppAttemptResult>()
        onSendClickedCallback = onSendClicked
        activeDeferred = deferred
        armedJob = job
        return deferred
    }

    fun disarm() {
        armedJob = null
        activeDeferred = null
        onSendClickedCallback = null
    }

    fun completeActive(result: WhatsAppAttemptResult) {
        val d = activeDeferred
        disarm()
        if (d != null && !d.isCompleted) d.complete(result)
    }

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        Instant.ofEpochMilli(nowMs).atZone(COLOMBO).format(DATE_FMT)

    fun getAppInfo(context: Context, packageName: String): WhatsAppAppInfo {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            WhatsAppAppInfo(installed = true, version = info.versionName ?: "unknown")
        } catch (_: Exception) {
            WhatsAppAppInfo(installed = false, version = null)
        }
    }

    /** Detects Vivo App Clone / Dual WhatsApp packages (not supported; warn user on setup screen). */
    fun hasVivoAppClone(context: Context): Boolean = runCatching {
        val pkgs = context.packageManager.getInstalledPackages(0)
        pkgs.any { p ->
            val name = p.packageName.lowercase()
            name.contains("whatsapp") &&
                name != WhatsAppSelectors.PKG_BUSINESS &&
                name != WhatsAppSelectors.PKG_PERSONAL &&
                name != WhatsAppSelectors.PKG_FAKE
        }
    }.getOrDefault(false)

    fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = ComponentName(context, GearGridWhatsAppAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    fun isDeviceLocked(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isDeviceLocked
    }

    fun isScreenLockSecure(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardSecure
    }

    fun isCallInProgress(context: Context): Boolean {
        if (ActiveCallSession.peek() != null) return true
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null && (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_RINGTONE || am.mode == AudioManager.MODE_IN_COMMUNICATION)) {
            return true
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return runCatching {
            @Suppress("DEPRECATION")
            tm != null && tm.callState != TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(false)
    }

    @Synchronized
    fun getLastSentMs(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_SENT_MS, 0L)

    @Synchronized
    fun getSentToday(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = todayKey(nowMs)
        return if (prefs.getString(KEY_DAILY_DATE, null) == today) prefs.getInt(KEY_DAILY_COUNT, 0) else 0
    }

    @Synchronized
    fun recordSent(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = todayKey(nowMs)
        val nextCount = if (prefs.getString(KEY_DAILY_DATE, null) == today) prefs.getInt(KEY_DAILY_COUNT, 0) + 1 else 1
        prefs.edit()
            .putLong(KEY_LAST_SENT_MS, nowMs)
            .putString(KEY_DAILY_DATE, today)
            .putInt(KEY_DAILY_COUNT, nextCount)
            .putInt(KEY_UI_CHANGED_STREAK, 0)
            .apply()
    }

    @Synchronized
    fun recordUiChangedAndGetStreak(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getInt(KEY_UI_CHANGED_STREAK, 0) + 1
        prefs.edit().putInt(KEY_UI_CHANGED_STREAK, next).apply()
        return next
    }

    @Synchronized
    fun resetUiChangedStreak(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_UI_CHANGED_STREAK, 0).apply()
    }

    @Synchronized
    fun recordLastResult(context: Context, result: String, nowMs: Long = System.currentTimeMillis()) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_RESULT, result)
            .putString(KEY_LAST_RESULT_AT, Instant.ofEpochMilli(nowMs).toString())
            .apply()
    }

    @Synchronized
    fun getLastResult(context: Context): Pair<String?, String?> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_RESULT, null) to prefs.getString(KEY_LAST_RESULT_AT, null)
    }

    fun buildReportedState(context: Context, store: CredentialStore): JSONObject {
        val biz = getAppInfo(context, WhatsAppSelectors.PKG_BUSINESS)
        val personal = getAppInfo(context, WhatsAppSelectors.PKG_PERSONAL)
        val (lastResult, lastResultAt) = getLastResult(context)
        return JSONObject().apply {
            put("business", JSONObject().apply {
                put("installed", biz.installed)
                put("version", biz.version ?: JSONObject.NULL)
            })
            put("personal", JSONObject().apply {
                put("installed", personal.installed)
                put("version", personal.version ?: JSONObject.NULL)
            })
            put("accessibility_on", isAccessibilityEnabled(context))
            put("screen_lock_secure", isScreenLockSecure(context))
            put("paused", store.isWhatsAppPaused())
            put("sent_today", getSentToday(context))
            put("last_result", lastResult ?: JSONObject.NULL)
            put("last_result_at", lastResultAt ?: JSONObject.NULL)
            put("vivo_clone_detected", hasVivoAppClone(context))
        }
    }
}
