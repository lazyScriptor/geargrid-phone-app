package live.geargrid.phone.sms

import android.content.Context
import live.geargrid.phone.AlertStore
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.api.DeviceApiClient
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.messaging.BurstLimiterLogic
import live.geargrid.phone.messaging.DeviceBurstLimiter
import live.geargrid.phone.messaging.OutboundReportQueue
import live.geargrid.phone.messaging.SimHelper
import live.geargrid.phone.messaging.SimInfo
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

data class LeasedOutboundMessage(
    val messageId: Long,
    val leaseToken: String,
    val leaseExpiresAt: String,
    val to: String,
    val body: String,
    val channel: String,
    val simSubscriptionId: String?,
    val simSlot: Int?,
    val whatsappApp: String?,
    val senderId: Long,
    val isTest: Boolean = false
)

enum class SmsJobOutcome {
    IDLE,
    SENT,
    FAILED,
    UNVERIFIED,
    PAUSED
}

/** Injectable dependencies so [SmsSendJobRunner] is 100% unit-testable on the JVM. */
interface SmsJobGateway {
    suspend fun leaseOne(): LeasedOutboundMessage?
    suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String? = null, detail: String? = null)
    suspend fun upsertJob(job: OutboundJobEntity)
    suspend fun findInFlightSmsJobs(): List<OutboundJobEntity>
    suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean)
    fun isPaused(): Boolean
    fun hasSmsCapability(): Boolean
    fun hasSmsPermission(): Boolean
    fun isAirplaneModeOn(): Boolean
    fun listSims(): List<SimInfo>
    fun canSendBurst(simKey: String, nowMs: Long): Boolean
    fun recordBurstSent(simKey: String, nowMs: Long)
    fun recordLastResult(result: String, nowMs: Long)
    fun addLimitAlert(detail: String)
    suspend fun registerAndAwaitParts(messageId: Long, partsTotal: Int, timeoutMs: Long, sendAction: () -> Unit): SmsAggregateResult
    fun nowMs(): Long = System.currentTimeMillis()
}

class SmsSendJobRunner(
    private val gateway: SmsJobGateway,
    private val transport: SmsTransport,
    private val sendTimeoutMs: Long = 60_000L
) {
    /**
     * Crash/reboot recovery: any SMS job left in `attempting` without a final result MUST be
     * reported as `unverified` and NEVER resent.
     */
    suspend fun recoverInFlightJobs(): Int {
        val stuck = gateway.findInFlightSmsJobs()
        var recovered = 0
        val now = gateway.nowMs()
        for (job in stuck) {
            if (job.state == OutboundJobEntity.STATE_ATTEMPTING) {
                val detail = "Recovered after crash/reboot while attempting SMS"
                gateway.report(
                    messageId = job.messageId,
                    event = "failed",
                    leaseToken = job.leaseToken,
                    code = "unverified",
                    detail = detail
                )
                gateway.markFinished(
                    messageId = job.messageId,
                    state = OutboundJobEntity.STATE_UNVERIFIED,
                    errorCode = "unverified",
                    detail = detail,
                    finishedAtMs = now,
                    reported = true
                )
                gateway.recordLastResult("unverified", now)
                recovered++
            }
        }
        return recovered
    }

    /** Processes a single leased SMS message if available. */
    suspend fun runOnce(): SmsJobOutcome {
        recoverInFlightJobs()

        if (gateway.isPaused() || !gateway.hasSmsCapability()) {
            return SmsJobOutcome.PAUSED
        }

        val leased = gateway.leaseOne() ?: return SmsJobOutcome.IDLE
        if (leased.channel != "sms") return SmsJobOutcome.IDLE
        return processLeased(leased)
    }

    suspend fun processLeased(leased: LeasedOutboundMessage): SmsJobOutcome {
        val now = gateway.nowMs()
        val simKey = leased.simSubscriptionId?.takeIf { it.isNotBlank() } ?: "default"

        // Pre-checks BEFORE persisting attempting or calling SmsManager.
        if (gateway.isPaused()) {
            return failPrecheck(leased, "paused", "SMS sending paused on phone", now)
        }
        if (!gateway.hasSmsPermission()) {
            return failPrecheck(leased, "permission_denied", "SEND_SMS permission not granted", now)
        }
        if (gateway.isAirplaneModeOn()) {
            return failPrecheck(leased, "radio_off", "Airplane mode is enabled", now)
        }
        val sims = gateway.listSims()
        if (!leased.simSubscriptionId.isNullOrBlank()) {
            val matchedSim = sims.firstOrNull { it.subscriptionId == leased.simSubscriptionId }
            if (matchedSim == null || !matchedSim.isReady) {
                return failPrecheck(leased, "sim_not_ready", "SIM ${leased.simSubscriptionId} is missing or not ready", now)
            }
        } else if (sims.isNotEmpty() && sims.none { it.isReady }) {
            return failPrecheck(leased, "sim_not_ready", "No SIM ready", now)
        }
        if (!gateway.canSendBurst(simKey, now)) {
            gateway.addLimitAlert("Local 30-minute SMS burst limit reached for SIM $simKey")
            return failPrecheck(leased, "rate_limited", "Phone local burst or daily SMS limit reached", now)
        }

        val subIdInt = leased.simSubscriptionId?.toIntOrNull()
        val parts = transport.divideMessage(subIdInt, leased.body).ifEmpty { listOf(leased.body) }

        // Persist attempting in Room BEFORE calling SmsManager ("never twice" guarantee).
        val entity = OutboundJobEntity(
            messageId = leased.messageId,
            leaseToken = leased.leaseToken,
            channel = "sms",
            toPhone = leased.to,
            body = leased.body,
            bodyHash = sha256Hex(leased.body),
            simSubscriptionId = leased.simSubscriptionId,
            simSlot = leased.simSlot,
            senderId = leased.senderId,
            isTest = leased.isTest,
            state = OutboundJobEntity.STATE_ATTEMPTING,
            partsTotal = parts.size,
            createdAtMs = now,
            attemptingAtMs = now
        )
        gateway.upsertJob(entity)
        gateway.report(leased.messageId, "attempting", leased.leaseToken)

        val result = try {
            gateway.registerAndAwaitParts(leased.messageId, parts.size, sendTimeoutMs) {
                transport.sendMultipart(subIdInt, leased.to, parts, leased.messageId, leased.leaseToken)
            }
        } catch (e: SecurityException) {
            SmsAggregateResult(false, timedOut = false, firstErrorCode = "permission_denied", detail = e.message)
        } catch (e: Exception) {
            SmsAggregateResult(false, timedOut = false, firstErrorCode = "generic_failure", detail = e.message)
        }

        val finishedAt = gateway.nowMs()
        return when {
            result.allSucceeded -> {
                gateway.recordBurstSent(simKey, finishedAt)
                gateway.report(leased.messageId, "sent", leased.leaseToken)
                gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_SENT, null, null, finishedAt, true)
                gateway.recordLastResult("sent", finishedAt)
                SmsJobOutcome.SENT
            }
            result.timedOut -> {
                val detail = result.detail ?: "SMS sent confirmation timed out"
                gateway.report(leased.messageId, "failed", leased.leaseToken, code = "unverified", detail = detail)
                gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_UNVERIFIED, "unverified", detail, finishedAt, true)
                gateway.recordLastResult("unverified", finishedAt)
                SmsJobOutcome.UNVERIFIED
            }
            else -> {
                val errCode = result.firstErrorCode ?: "generic_failure"
                if (errCode == "limit_prompt") {
                    gateway.addLimitAlert(result.detail ?: "Android SMS limit prompt triggered")
                }
                gateway.report(leased.messageId, "failed", leased.leaseToken, code = errCode, detail = result.detail)
                gateway.markFinished(leased.messageId, OutboundJobEntity.STATE_FAILED, errCode, result.detail, finishedAt, true)
                gateway.recordLastResult(errCode, finishedAt)
                SmsJobOutcome.FAILED
            }
        }
    }

    private suspend fun failPrecheck(
        leased: LeasedOutboundMessage,
        code: String,
        detail: String,
        now: Long
    ): SmsJobOutcome {
        gateway.report(leased.messageId, "failed", leased.leaseToken, code = code, detail = detail)
        gateway.recordLastResult(code, now)
        return SmsJobOutcome.FAILED
    }

    companion object {
        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Concrete Android gateway wiring [SmsSendJobRunner] to Room, OkHttp, SmsManager and CredentialStore. */
class AndroidSmsJobGateway(
    private val context: Context,
    private val store: CredentialStore
) : SmsJobGateway {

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

    override suspend fun report(
        messageId: Long,
        event: String,
        leaseToken: String?,
        code: String?,
        detail: String?
    ) {
        OutboundReportQueue.report(context, store, messageId, event, leaseToken, code, detail)
    }

    override suspend fun upsertJob(job: OutboundJobEntity) {
        dao.upsert(job)
    }

    override suspend fun findInFlightSmsJobs(): List<OutboundJobEntity> =
        dao.findActiveByChannel("sms")

    override suspend fun markFinished(
        messageId: Long,
        state: String,
        errorCode: String?,
        detail: String?,
        finishedAtMs: Long,
        reported: Boolean
    ) {
        dao.updateFinished(messageId, state, errorCode, detail, finishedAtMs, reported)
    }

    override fun isPaused(): Boolean = store.isSmsPaused()
    override fun hasSmsCapability(): Boolean = store.isCapabilityEnabled("sms_sender")
    override fun hasSmsPermission(): Boolean = SimHelper.hasSendSmsPermission(context)
    override fun isAirplaneModeOn(): Boolean = SimHelper.isAirplaneModeOn(context)
    override fun listSims(): List<SimInfo> = SimHelper.listSims(context)
    override fun canSendBurst(simKey: String, nowMs: Long): Boolean = DeviceBurstLimiter.canSendSms(context, simKey, nowMs)
    override fun recordBurstSent(simKey: String, nowMs: Long) = DeviceBurstLimiter.recordSmsSent(context, simKey, nowMs)
    override fun recordLastResult(result: String, nowMs: Long) {
        store.setLastSmsResult(result, Instant.ofEpochMilli(nowMs).toString())
    }

    override fun addLimitAlert(detail: String) {
        runCatching {
            AlertStore.add(store, "SMS limit warning", detail, "alerts", "sender_limit_near", null)
        }
    }

    override suspend fun registerAndAwaitParts(
        messageId: Long,
        partsTotal: Int,
        timeoutMs: Long,
        sendAction: () -> Unit
    ): SmsAggregateResult {
        SmsPendingTracker.register(messageId, partsTotal)
        try {
            sendAction()
        } catch (e: Exception) {
            SmsPendingTracker.clear(messageId)
            throw e
        }
        return SmsPendingTracker.awaitAll(messageId, timeoutMs)
    }
}
