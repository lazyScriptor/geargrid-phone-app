package live.geargrid.phone.whatsapp

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import live.geargrid.phone.AlertStore
import live.geargrid.phone.BuildConfig
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.DeviceStateReporter
import live.geargrid.phone.PhoneStrings
import live.geargrid.phone.api.DeviceApiClient
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.messaging.MessagingForegroundService
import live.geargrid.phone.messaging.MessagingHeartbeat
import live.geargrid.phone.messaging.OutboundReportQueue
import live.geargrid.phone.sms.LeasedOutboundMessage
import live.geargrid.phone.sms.SmsSendJobRunner
import org.json.JSONObject

enum class WhatsAppJobOutcome {
    IDLE,
    SENT,
    FAILED,
    UNVERIFIED,
    PAUSED
}

/** Injectable gateway so [WhatsAppSendJobRunner] is 100% unit-testable on the JVM. */
interface WhatsAppJobGateway {
    suspend fun leaseOne(): LeasedOutboundMessage?
    suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String? = null, detail: String? = null)
    suspend fun upsertJob(job: OutboundJobEntity)
    suspend fun findInFlightWhatsAppJobs(): List<OutboundJobEntity>
    suspend fun markSendClicked(messageId: Long)
    suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean)
    fun isPaused(): Boolean
    fun setPaused(paused: Boolean)
    fun hasWhatsAppCapability(): Boolean
    fun isAccessibilityOn(): Boolean
    fun isAppInstalled(packageName: String): Boolean
    fun appVersion(packageName: String): String?
    fun isDeviceLocked(): Boolean
    fun isCallInProgress(): Boolean
    fun lastSentMs(): Long
    fun sentToday(): Int
    fun recordSent(nowMs: Long)
    fun incrementUiChangedStreak(): Int
    fun resetUiChangedStreak()
    fun recordLastResult(result: String, nowMs: Long)
    fun notifyChannelPaused(detail: String)
    suspend fun armLaunchAndAwait(job: ArmedWhatsAppJob, onSendClicked: (Long) -> Unit, timeoutMs: Long): WhatsAppAttemptResult
    fun allowFakeWhatsApp(): Boolean = false
    fun nowMs(): Long = System.currentTimeMillis()
}

class WhatsAppSendJobRunner(
    private val gateway: WhatsAppJobGateway,
    private val minGapSeconds: Int = DEFAULT_MIN_GAP_SECONDS,
    private val dailyLimit: Int = DEFAULT_DAILY_LIMIT,
    private val openAndConfirmTimeoutMs: Long = 30_000L
) {
    /**
     * Crash/reboot recovery:
     * - `attempting` (Send was NOT clicked yet) -> report `not_attempted`
     * - `send_clicked` (Send may have been pressed) -> report `unverified`, NEVER retry.
     */
    suspend fun recoverInFlightJobs(): Int {
        val stuck = gateway.findInFlightWhatsAppJobs()
        var recovered = 0
        val now = gateway.nowMs()
        for (job in stuck) {
            if (job.state == OutboundJobEntity.STATE_SEND_CLICKED) {
                val detail = "Recovered after crash/reboot after Send was clicked"
                gateway.report(job.messageId, "failed", job.leaseToken, code = "unverified", detail = detail)
                gateway.markFinished(job.messageId, OutboundJobEntity.STATE_UNVERIFIED, "unverified", detail, now, true)
                gateway.recordLastResult("unverified", now)
                recovered++
            } else if (job.state == OutboundJobEntity.STATE_ATTEMPTING) {
                val detail = "Recovered after crash/reboot before Send was clicked"
                gateway.report(job.messageId, "failed", job.leaseToken, code = "not_attempted", detail = detail)
                gateway.markFinished(job.messageId, OutboundJobEntity.STATE_NOT_ATTEMPTED, "not_attempted", detail, now, true)
                gateway.recordLastResult("not_attempted", now)
                recovered++
            }
        }
        return recovered
    }

    suspend fun runOnce(): WhatsAppJobOutcome {
        recoverInFlightJobs()
        if (gateway.isPaused() || !gateway.hasWhatsAppCapability()) return WhatsAppJobOutcome.PAUSED

        val leased = gateway.leaseOne() ?: return WhatsAppJobOutcome.IDLE
        if (leased.channel != "whatsapp_device") return WhatsAppJobOutcome.IDLE
        return processLeased(leased)
    }

    suspend fun processLeased(leased: LeasedOutboundMessage): WhatsAppJobOutcome {
        val now = gateway.nowMs()
        val targetPkg = resolveTargetPackage(leased)

        // Pre-checks (fail fast, report, do NOT open WhatsApp).
        if (gateway.isPaused()) {
            return failPrecheck(leased, "not_attempted", "WhatsApp sending paused on phone", now)
        }
        if (!gateway.isAccessibilityOn()) {
            return failPrecheck(leased, "accessibility_off", "GearGrid accessibility service is disabled", now)
        }
        if (!gateway.isAppInstalled(targetPkg)) {
            return failPrecheck(leased, "app_missing", "Package $targetPkg is not installed", now)
        }
        if (gateway.isDeviceLocked()) {
            return failPrecheck(leased, "screen_locked", "Phone is behind a secure lock screen", now)
        }
        if (gateway.isCallInProgress()) {
            return failPrecheck(leased, "busy_call", "Phone call in progress", now)
        }
        val lastSent = gateway.lastSentMs()
        if (lastSent > 0L && (now - lastSent) < minGapSeconds * 1000L) {
            return failPrecheck(leased, "rate_limited", "Minimum gap between WhatsApp sends not elapsed", now)
        }
        if (gateway.sentToday() >= dailyLimit) {
            return failPrecheck(leased, "rate_limited", "Daily WhatsApp limit ($dailyLimit) reached on phone", now)
        }

        // Arm in Room BEFORE opening WhatsApp.
        val entity = OutboundJobEntity(
            messageId = leased.messageId,
            leaseToken = leased.leaseToken,
            channel = "whatsapp_device",
            toPhone = leased.to,
            body = leased.body,
            bodyHash = SmsSendJobRunner.sha256Hex(leased.body),
            whatsappApp = leased.whatsappApp,
            targetPackage = targetPkg,
            senderId = leased.senderId,
            isTest = leased.isTest,
            state = OutboundJobEntity.STATE_ATTEMPTING,
            createdAtMs = now,
            attemptingAtMs = now
        )
        gateway.upsertJob(entity)
        gateway.report(leased.messageId, "attempting", leased.leaseToken)

        val armed = ArmedWhatsAppJob(
            messageId = leased.messageId,
            leaseToken = leased.leaseToken,
            targetPackage = targetPkg,
            toPhone = leased.to,
            body = leased.body,
            isTest = leased.isTest
        )
        val attemptResult = gateway.armLaunchAndAwait(
            job = armed,
            onSendClicked = { msgId ->
                CoroutineScope(Dispatchers.IO).launch { gateway.markSendClicked(msgId) }
            },
            timeoutMs = openAndConfirmTimeoutMs
        )

        val finishedAt = gateway.nowMs()
        val waVer = gateway.appVersion(targetPkg)?.let { " (WA $it)" }.orEmpty()

        return when (attemptResult.result) {
            "sent" -> {
                gateway.recordSent(finishedAt)
                gateway.report(leased.messageId, "sent", leased.leaseToken, detail = "sent$waVer")
                gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_SENT, null, "sent$waVer", finishedAt, true)
                gateway.recordLastResult("sent", finishedAt)
                WhatsAppJobOutcome.SENT
            }
            "unverified" -> {
                val detail = (attemptResult.detail ?: "Send clicked but confirmation timed out") + waVer
                gateway.report(leased.messageId, "failed", leased.leaseToken, code = "unverified", detail = detail)
                gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_UNVERIFIED, "unverified", detail, finishedAt, true)
                gateway.recordLastResult("unverified", finishedAt)
                WhatsAppJobOutcome.UNVERIFIED
            }
            "ui_changed" -> {
                val streak = gateway.incrementUiChangedStreak()
                val detail = (attemptResult.detail ?: "WhatsApp UI did not match selectors") + waVer
                if (streak >= UI_CHANGED_PAUSE_THRESHOLD) {
                    gateway.setPaused(true)
                    gateway.notifyChannelPaused("3 ui_changed in a row$waVer")
                    gateway.report(leased.messageId, "failed", leased.leaseToken, code = "channel_paused", detail = "3 ui_changed in a row: $detail")
                    gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_FAILED, "channel_paused", detail, finishedAt, true)
                    gateway.recordLastResult("channel_paused", finishedAt)
                } else {
                    gateway.report(leased.messageId, "failed", leased.leaseToken, code = "ui_changed", detail = detail)
                    gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_FAILED, "ui_changed", detail, finishedAt, true)
                    gateway.recordLastResult("ui_changed", finishedAt)
                }
                WhatsAppJobOutcome.FAILED
            }
            else -> {
                gateway.resetUiChangedStreak()
                val code = attemptResult.result
                val detail = (attemptResult.detail ?: code) + waVer
                gateway.report(leased.messageId, "failed", leased.leaseToken, code = code, detail = detail)
                val state = if (code == "not_attempted") OutboundJobEntity.STATE_NOT_ATTEMPTED else OutboundJobEntity.STATE_FAILED
                gateway.markFinished(leased.messageId, state, code, detail, finishedAt, true)
                gateway.recordLastResult(code, finishedAt)
                WhatsAppJobOutcome.FAILED
            }
        }
    }

    private suspend fun failPrecheck(
        leased: LeasedOutboundMessage,
        code: String,
        detail: String,
        now: Long
    ): WhatsAppJobOutcome {
        gateway.report(leased.messageId, "failed", leased.leaseToken, code = code, detail = detail)
        gateway.recordLastResult(code, now)
        return WhatsAppJobOutcome.FAILED
    }

    private fun resolveTargetPackage(leased: LeasedOutboundMessage): String {
        if (gateway.allowFakeWhatsApp() && leased.whatsappApp == "fake") {
            return WhatsAppSelectors.PKG_FAKE
        }
        return if (leased.whatsappApp == "personal" || leased.isTest) {
            WhatsAppSelectors.PKG_PERSONAL
        } else {
            WhatsAppSelectors.PKG_BUSINESS
        }
    }

    companion object {
        const val DEFAULT_MIN_GAP_SECONDS = 20
        const val DEFAULT_DAILY_LIMIT = 30
        const val UI_CHANGED_PAUSE_THRESHOLD = 3
    }
}

/** Concrete Android gateway wiring [WhatsAppSendJobRunner] into Part B's shared infrastructure. */
class AndroidWhatsAppJobGateway(
    private val context: Context,
    private val store: CredentialStore
) : WhatsAppJobGateway {

    private val dao by lazy { AppDatabase.getInstance(context).outboundJobDao() }

    override suspend fun leaseOne(): LeasedOutboundMessage? {
        val res = runCatching {
            DeviceApiClient(store).post("/device/messages/lease", JSONObject().apply { put("max", 1) })
        }.getOrNull() ?: return null
        val data = res.optJSONObject("data") ?: res
        val arr = data.optJSONArray("messages") ?: return null
        if (arr.length() == 0) return null
        val m = arr.optJSONObject(0) ?: return null
        return LeasedOutboundMessage(
            messageId = m.optLong("message_id", -1L),
            leaseToken = m.optString("lease_token", ""),
            leaseExpiresAt = m.optString("lease_expires_at", ""),
            to = m.optString("to", ""),
            body = m.optString("body", ""),
            channel = m.optString("channel", ""),
            simSubscriptionId = m.optString("sim_subscription_id", "").takeIf { it.isNotBlank() && it != "null" },
            simSlot = if (m.isNull("sim_slot")) null else m.optInt("sim_slot"),
            whatsappApp = m.optString("whatsapp_app", "").takeIf { it.isNotBlank() && it != "null" },
            senderId = m.optLong("sender_id", 0L),
            isTest = m.optBoolean("is_test", false)
        ).takeIf { it.messageId > 0L && it.leaseToken.isNotBlank() }
    }

    override suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String?, detail: String?) {
        OutboundReportQueue.report(context, store, messageId, event, leaseToken, code, detail)
    }

    override suspend fun upsertJob(job: OutboundJobEntity) = dao.upsert(job)
    override suspend fun findInFlightWhatsAppJobs() = dao.findActiveByChannel("whatsapp_device")
    override suspend fun markSendClicked(messageId: Long) = dao.markSendClicked(messageId)
    override suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean) =
        dao.updateFinished(messageId, state, errorCode, detail, finishedAtMs, reported)

    override fun isPaused() = store.isWhatsAppPaused()
    override fun setPaused(paused: Boolean) = store.setWhatsAppPaused(paused)
    override fun hasWhatsAppCapability() = store.isCapabilityEnabled("whatsapp_sender")
    override fun isAccessibilityOn() = WhatsAppRuntime.isAccessibilityEnabled(context)
    override fun isAppInstalled(packageName: String) = WhatsAppRuntime.getAppInfo(context, packageName).installed
    override fun appVersion(packageName: String) = WhatsAppRuntime.getAppInfo(context, packageName).version
    override fun isDeviceLocked() = WhatsAppRuntime.isDeviceLocked(context)
    override fun isCallInProgress() = WhatsAppRuntime.isCallInProgress(context)
    override fun lastSentMs() = WhatsAppRuntime.getLastSentMs(context)
    override fun sentToday() = WhatsAppRuntime.getSentToday(context)
    override fun recordSent(nowMs: Long) = WhatsAppRuntime.recordSent(context, nowMs)
    override fun incrementUiChangedStreak() = WhatsAppRuntime.recordUiChangedAndGetStreak(context)
    override fun resetUiChangedStreak() = WhatsAppRuntime.resetUiChangedStreak(context)
    override fun recordLastResult(result: String, nowMs: Long) = WhatsAppRuntime.recordLastResult(context, result, nowMs)
    override fun allowFakeWhatsApp(): Boolean = BuildConfig.ALLOW_FAKE_WHATSAPP

    override fun notifyChannelPaused(detail: String) {
        val lang = PhoneStrings.resolveLanguage(store.getAppLanguage())
        val title = PhoneStrings.get(lang, "notif_wa_paused_title")
        val body = PhoneStrings.get(lang, "notif_wa_paused_body")
        runCatching {
            AlertStore.add(store, title, "$body ($detail)", "alerts", "whatsapp_problem", null)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val icon = context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_alert
            val notif = NotificationCompat.Builder(context, "alerts")
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(9205, notif)
        }
    }

    override suspend fun armLaunchAndAwait(
        job: ArmedWhatsAppJob,
        onSendClicked: (Long) -> Unit,
        timeoutMs: Long
    ): WhatsAppAttemptResult {
        val deferred = WhatsAppRuntime.arm(job, onSendClicked)
        try {
            WhatsAppLauncherActivity.launch(context, job.targetPackage, job.toPhone, job.body)
            val completed = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (completed != null) return completed
            return if (job.sendClicked) {
                WhatsAppAttemptResult("unverified", "Send pressed but confirmation timed out")
            } else {
                WhatsAppAttemptResult("ui_changed", "Timed out waiting for WhatsApp conversation screen")
            }
        } finally {
            WhatsAppRuntime.disarm()
        }
    }
}

/** Registers WhatsApp into Part B's shared foreground service, heartbeat, and DeviceStateReporter. */
object WhatsAppChannelWiring {

    @Volatile
    private var registered = false

    fun register() {
        if (registered) return
        registered = true

        MessagingForegroundService.extraChannelDrain = { appContext, store ->
            val gw = AndroidWhatsAppJobGateway(appContext, store)
            val runner = WhatsAppSendJobRunner(gw)
            runner.recoverInFlightJobs()
            var count = 0
            while (count < 5) {
                val outcome = runner.runOnce()
                if (outcome == WhatsAppJobOutcome.IDLE || outcome == WhatsAppJobOutcome.PAUSED) break
                count++
            }
        }

        MessagingHeartbeat.extraSendersProvider = { appContext, store, battery ->
            val accOn = WhatsAppRuntime.isAccessibilityEnabled(appContext)
            val paused = store.isWhatsAppPaused()
            val list = mutableListOf<JSONObject>()
            val apps = listOf(
                "business" to WhatsAppSelectors.PKG_BUSINESS,
                "personal" to WhatsAppSelectors.PKG_PERSONAL
            )
            for ((appKey, pkg) in apps) {
                val info = WhatsAppRuntime.getAppInfo(appContext, pkg)
                if (info.installed) {
                    list.add(JSONObject().apply {
                        put("channel", "whatsapp_device")
                        put("whatsapp_app", appKey)
                        put("reported", JSONObject().apply {
                            put("accessibility_on", accOn && !paused)
                            put("app_installed", true)
                            if (battery != null) put("battery_percent", battery)
                        })
                    })
                }
            }
            list
        }

        DeviceStateReporter.extraStateContributor = { appContext, store, target ->
            target.put("whatsapp", WhatsAppRuntime.buildReportedState(appContext, store))
        }
    }
}
