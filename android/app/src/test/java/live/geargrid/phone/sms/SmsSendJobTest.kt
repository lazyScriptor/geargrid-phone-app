package live.geargrid.phone.sms

import kotlinx.coroutines.runBlocking
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.messaging.BurstLimiterLogic
import live.geargrid.phone.messaging.SimInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsSendJobTest {

    private data class ReportCall(val messageId: Long, val event: String, val code: String?, val detail: String?)

    private class FakeTransport : SmsTransport {
        val sentCalls = mutableListOf<Triple<Int?, String, List<String>>>()
        override fun divideMessage(subscriptionId: Int?, body: String): List<String> = SmsSegmenter.split(body)
        override fun sendMultipart(
            subscriptionId: Int?,
            destination: String,
            parts: List<String>,
            messageId: Long,
            leaseToken: String
        ) {
            sentCalls.add(Triple(subscriptionId, destination, parts))
        }
    }

    private class FakeGateway : SmsJobGateway {
        var nextLease: LeasedOutboundMessage? = null
        var paused = false
        var capability = true
        var permission = true
        var airplane = false
        var sims = listOf(SimInfo("1", 0, "Dialog", "Dialog", true))
        val limiter = BurstLimiterLogic(burstLimit = 25, dailyLimit = 150)
        val jobs = linkedMapOf<Long, OutboundJobEntity>()
        val reports = mutableListOf<ReportCall>()
        val limitAlerts = mutableListOf<String>()
        var lastResult: String? = null
        var nextSendResult: SmsAggregateResult = SmsAggregateResult(allSucceeded = true, timedOut = false)
        var now = 1_700_000_000_000L

        override suspend fun leaseOne(): LeasedOutboundMessage? {
            val l = nextLease
            nextLease = null
            return l
        }

        override suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String?, detail: String?) {
            reports.add(ReportCall(messageId, event, code, detail))
        }

        override suspend fun upsertJob(job: OutboundJobEntity) {
            jobs[job.messageId] = job
        }

        override suspend fun findInFlightSmsJobs(): List<OutboundJobEntity> =
            jobs.values.filter { it.channel == "sms" && it.state == OutboundJobEntity.STATE_ATTEMPTING }

        override suspend fun markFinished(
            messageId: Long,
            state: String,
            errorCode: String?,
            detail: String?,
            finishedAtMs: Long,
            reported: Boolean
        ) {
            val prev = jobs[messageId] ?: return
            jobs[messageId] = prev.copy(state = state, lastErrorCode = errorCode, detail = detail, finishedAtMs = finishedAtMs, reported = reported)
        }

        override fun isPaused() = paused
        override fun hasSmsCapability() = capability
        override fun hasSmsPermission() = permission
        override fun isAirplaneModeOn() = airplane
        override fun listSims() = sims
        override fun canSendBurst(simKey: String, nowMs: Long) = limiter.canSend(simKey, nowMs, "2026-12-17")
        override fun recordBurstSent(simKey: String, nowMs: Long) = limiter.recordSend(simKey, nowMs, "2026-12-17")
        override fun recordLastResult(result: String, nowMs: Long) { lastResult = result }
        override fun addLimitAlert(detail: String) { limitAlerts.add(detail) }
        override suspend fun registerAndAwaitParts(
            messageId: Long,
            partsTotal: Int,
            timeoutMs: Long,
            sendAction: () -> Unit
        ): SmsAggregateResult {
            // Confirm attempting was already persisted in Room BEFORE sendAction runs.
            assertEquals(OutboundJobEntity.STATE_ATTEMPTING, jobs[messageId]?.state)
            sendAction()
            return nextSendResult
        }

        override fun nowMs() = now
    }

    private fun sampleMessage(id: Long = 101L, body: String = "Test reminder") = LeasedOutboundMessage(
        messageId = id,
        leaseToken = "tok-$id",
        leaseExpiresAt = "2026-12-17T10:05:00Z",
        to = "94770000001",
        body = body,
        channel = "sms",
        simSubscriptionId = "1",
        simSlot = 0,
        whatsappApp = null,
        senderId = 10L
    )

    @Test
    fun happyPathLeaseAttemptingSent() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.nextLease = sampleMessage()

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.SENT, outcome)
        assertEquals(1, tx.sentCalls.size)
        assertEquals(listOf("attempting", "sent"), gw.reports.map { it.event })
        assertEquals(OutboundJobEntity.STATE_SENT, gw.jobs[101L]?.state)
        assertEquals("sent", gw.lastResult)
    }

    @Test
    fun crashRecoveryReportsUnverifiedAndNeverResends() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.jobs[55L] = OutboundJobEntity(
            messageId = 55L,
            leaseToken = "tok-55",
            channel = "sms",
            toPhone = "94770000002",
            body = "Reminder",
            bodyHash = "abc",
            simSubscriptionId = "1",
            state = OutboundJobEntity.STATE_ATTEMPTING,
            createdAtMs = 1000L,
            attemptingAtMs = 1000L
        )

        val recovered = SmsSendJobRunner(gw, tx).recoverInFlightJobs()

        assertEquals(1, recovered)
        assertEquals(0, tx.sentCalls.size)
        assertEquals(1, gw.reports.size)
        assertEquals("failed", gw.reports[0].event)
        assertEquals("unverified", gw.reports[0].code)
        assertEquals(OutboundJobEntity.STATE_UNVERIFIED, gw.jobs[55L]?.state)
    }

    @Test
    fun multipartFailureInOnePartReportsFailed() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.nextLease = sampleMessage(id = 102L, body = "අ".repeat(150)) // 3 Sinhala UCS-2 parts
        gw.nextSendResult = SmsAggregateResult(allSucceeded = false, timedOut = false, firstErrorCode = "no_service", detail = "Part 2 failed")

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.FAILED, outcome)
        assertEquals(3, tx.sentCalls[0].third.size)
        assertEquals("failed", gw.reports.last().event)
        assertEquals("no_service", gw.reports.last().code)
        assertEquals(OutboundJobEntity.STATE_FAILED, gw.jobs[102L]?.state)
    }

    @Test
    fun timeoutWaitingForSentCallbackReportsUnverified() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.nextLease = sampleMessage(id = 103L)
        gw.nextSendResult = SmsAggregateResult(allSucceeded = false, timedOut = true, firstErrorCode = "unverified")

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.UNVERIFIED, outcome)
        assertEquals("failed", gw.reports.last().event)
        assertEquals("unverified", gw.reports.last().code)
        assertEquals(OutboundJobEntity.STATE_UNVERIFIED, gw.jobs[103L]?.state)
    }

    @Test
    fun burstLimitBlocksSendWithoutCallingSmsManager() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        for (i in 0 until 25) gw.limiter.recordSend("1", gw.now, "2026-12-17")
        gw.nextLease = sampleMessage(id = 104L)

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.FAILED, outcome)
        assertEquals(0, tx.sentCalls.size)
        assertEquals("rate_limited", gw.reports.single().code)
        assertTrue(gw.limitAlerts.isNotEmpty())
    }

    @Test
    fun limitPromptRaisesAlertAndReportsLimitPrompt() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.nextLease = sampleMessage(id = 105L)
        gw.nextSendResult = SmsAggregateResult(allSucceeded = false, timedOut = false, firstErrorCode = "limit_prompt", detail = "Android SMS limit")

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.FAILED, outcome)
        assertEquals("limit_prompt", gw.reports.last().code)
        assertTrue(gw.limitAlerts.isNotEmpty())
    }

    @Test
    fun pausedStopsSendingImmediately() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.paused = true
        gw.nextLease = sampleMessage(id = 106L)

        val outcome = SmsSendJobRunner(gw, tx).runOnce()

        assertEquals(SmsJobOutcome.PAUSED, outcome)
        assertEquals(0, tx.sentCalls.size)
        assertTrue(gw.reports.isEmpty())
    }

    @Test
    fun airplaneModeAndMissingPermissionFailPrecheckWithoutSending() = runBlocking {
        val gw = FakeGateway()
        val tx = FakeTransport()
        gw.airplane = true
        gw.nextLease = sampleMessage(id = 107L)
        assertEquals(SmsJobOutcome.FAILED, SmsSendJobRunner(gw, tx).runOnce())
        assertEquals("radio_off", gw.reports.last().code)
        assertEquals(0, tx.sentCalls.size)

        gw.airplane = false
        gw.permission = false
        gw.nextLease = sampleMessage(id = 108L)
        assertEquals(SmsJobOutcome.FAILED, SmsSendJobRunner(gw, tx).runOnce())
        assertEquals("permission_denied", gw.reports.last().code)
        assertEquals(0, tx.sentCalls.size)
    }

    @Test
    fun pendingTrackerAggregatesMultipartResults() = runBlocking {
        SmsPendingTracker.register(999L, 3)
        SmsPendingTracker.recordPart(999L, 0, SmsPartOutcome(true))
        SmsPendingTracker.recordPart(999L, 1, SmsPartOutcome(false, "no_service", "part 1 failed"))
        SmsPendingTracker.recordPart(999L, 2, SmsPartOutcome(true))

        val res = SmsPendingTracker.awaitAll(999L, 1000L)
        assertEquals(false, res.allSucceeded)
        assertEquals(false, res.timedOut)
        assertEquals("no_service", res.firstErrorCode)
    }
}
