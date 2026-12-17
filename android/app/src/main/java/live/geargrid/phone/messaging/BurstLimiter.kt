package live.geargrid.phone.messaging

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Pure rolling-window burst limiter and daily counter.
 * Keeps the phone under Android's ~30 SMS / 30 min approval prompt threshold (default 25 / 30 min)
 * and enforces a local daily safety cap even if the server misbehaves.
 */
class BurstLimiterLogic(
    private val burstLimit: Int = DEFAULT_SMS_BURST_LIMIT,
    private val burstWindowMs: Long = DEFAULT_BURST_WINDOW_MS,
    private val dailyLimit: Int = DEFAULT_SMS_DAILY_LIMIT
) {
    private val recentByKey = mutableMapOf<String, MutableList<Long>>()
    private val dailyDateByKey = mutableMapOf<String, String>()
    private val dailyCountByKey = mutableMapOf<String, Int>()

    fun canSend(key: String, nowMs: Long, todayKey: String): Boolean {
        prune(key, nowMs)
        val inWindow = recentByKey[key]?.size ?: 0
        if (inWindow >= burstLimit) return false
        val todayCount = countToday(key, todayKey)
        return todayCount < dailyLimit
    }

    fun recordSend(key: String, nowMs: Long, todayKey: String) {
        prune(key, nowMs)
        recentByKey.getOrPut(key) { mutableListOf() }.add(nowMs)
        if (dailyDateByKey[key] != todayKey) {
            dailyDateByKey[key] = todayKey
            dailyCountByKey[key] = 1
        } else {
            dailyCountByKey[key] = (dailyCountByKey[key] ?: 0) + 1
        }
    }

    fun countInWindow(key: String, nowMs: Long): Int {
        prune(key, nowMs)
        return recentByKey[key]?.size ?: 0
    }

    fun countToday(key: String, todayKey: String): Int =
        if (dailyDateByKey[key] == todayKey) dailyCountByKey[key] ?: 0 else 0

    fun allDailyCounts(todayKey: String): Map<String, Int> =
        dailyDateByKey.filterValues { it == todayKey }.mapValues { (k, _) -> dailyCountByKey[k] ?: 0 }

    fun toJson(): String {
        val root = JSONObject()
        val recentObj = JSONObject()
        for ((k, list) in recentByKey) {
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            recentObj.put(k, arr)
        }
        val dailyObj = JSONObject()
        for ((k, date) in dailyDateByKey) {
            dailyObj.put(k, JSONObject().apply {
                put("date", date)
                put("count", dailyCountByKey[k] ?: 0)
            })
        }
        root.put("recent", recentObj)
        root.put("daily", dailyObj)
        return root.toString()
    }

    fun loadJson(raw: String?) {
        if (raw.isNullOrBlank()) return
        runCatching {
            val root = JSONObject(raw)
            root.optJSONObject("recent")?.let { recentObj ->
                val keys = recentObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = recentObj.optJSONArray(k) ?: continue
                    val list = mutableListOf<Long>()
                    for (i in 0 until arr.length()) list.add(arr.optLong(i))
                    recentByKey[k] = list
                }
            }
            root.optJSONObject("daily")?.let { dailyObj ->
                val keys = dailyObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val item = dailyObj.optJSONObject(k) ?: continue
                    val date = item.optString("date", "")
                    if (date.isNotEmpty()) {
                        dailyDateByKey[k] = date
                        dailyCountByKey[k] = item.optInt("count", 0)
                    }
                }
            }
        }
    }

    private fun prune(key: String, nowMs: Long) {
        val cutoff = nowMs - burstWindowMs
        recentByKey[key]?.removeAll { it < cutoff }
    }

    companion object {
        const val DEFAULT_SMS_BURST_LIMIT = 25
        const val DEFAULT_BURST_WINDOW_MS = 30 * 60 * 1000L
        const val DEFAULT_SMS_DAILY_LIMIT = 150
    }
}

/** SharedPreferences-backed wrapper around [BurstLimiterLogic]. */
object DeviceBurstLimiter {
    private const val PREFS = "geargrid_messaging_limits"
    private const val KEY_STATE = "sms_limiter_state"
    private val COLOMBO = ZoneId.of("Asia/Colombo")
    private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        Instant.ofEpochMilli(nowMs).atZone(COLOMBO).format(DATE_FMT)

    @Synchronized
    fun canSendSms(context: Context, simKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val logic = load(context)
        return logic.canSend(simKey, nowMs, todayKey(nowMs))
    }

    @Synchronized
    fun recordSmsSent(context: Context, simKey: String, nowMs: Long = System.currentTimeMillis()) {
        val logic = load(context)
        logic.recordSend(simKey, nowMs, todayKey(nowMs))
        save(context, logic)
    }

    @Synchronized
    fun sentTodayBySim(context: Context, nowMs: Long = System.currentTimeMillis()): Map<String, Int> {
        val logic = load(context)
        return logic.allDailyCounts(todayKey(nowMs))
    }

    private fun load(context: Context): BurstLimiterLogic {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return BurstLimiterLogic().apply { loadJson(prefs.getString(KEY_STATE, null)) }
    }

    private fun save(context: Context, logic: BurstLimiterLogic) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_STATE, logic.toJson()).apply()
    }
}
