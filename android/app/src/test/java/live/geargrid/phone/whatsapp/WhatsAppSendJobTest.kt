package live.geargrid.phone.whatsapp

import kotlinx.coroutines.runBlocking
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.sms.LeasedOutboundMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppSendJobTest {

    private data class ReportEntry(val messageId: Long, val event: String, val code: String?)

    private class FakeWhatsAppGateway : WhatsAppJobGateway {
        var nextLease: LeasedOutboundMessage? = null
        var pausedState = false
        var capability = true
        var accessibilityOn = true
        var installedPackages = mutableSetOf(WhatsAppSelectors.PKG_BUSINESS, WhatsAppSelectors.PKG_PERSONAL)
        var locked = false
        var inCall = false
        var lastSent = 0L
        var sentCount = 0
        var uiChangedStreak = 0
        var now = 1_700_000_000_000L
        var nextAttemptResult = WhatsAppAttemptResult("sent", "ok")
        var launchedPackages = mutableListOf<String>()
        val jobs = linkedMapOf<Long, OutboundJobEntity>()
        val reports = mutableListOf<ReportEntry>()
        var channelPausedNotified = false

        override suspend fun leaseOne(): LeasedOutboundMessage? = nextLease.also { nextLease = null }
        override suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String?, detail: String?) {
            reports.add(ReportEntry(messageId, event, code))
        }
        override suspend fun upsertJob(job: OutboundJobEntity) { jobs[job.messageId] = job }
        override suspend fun findInFlightWhatsAppJobs() =
            jobs.values.filter { it.channel == "whatsapp_device" && it.state in listOf(OutboundJobEntity.STATE_ATTEMPTING, OutboundJobEntity.STATE_SEND_CLICKED) }
        override suspend fun markSendClicked(messageId: Long) {
            jobs[messageId]?.let { jobs[messageId] = it.copy(state = OutboundJobEntity.STATE_SEND_CLICKED) }
        }
        override suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean) {
            jobs[messageId]?.let { jobs[messageId] = it.copy(state = state, lastErrorCode = errorCode, detail = detail, finishedAtMs = finishedAtMs, reported = reported) }
        }
        override fun isPaused() = pausedState
        override fun setPaused(paused: Boolean) { this.pausedState = paused }
        override fun hasWhatsAppCapability() = capability
        override fun isAccessibilityOn() = accessibilityOn
        override fun isAppInstalled(packageName: String) = packageName in installedPackages
        override fun appVersion(packageName: String) = "2.24.25"
        override fun isDeviceLocked() = locked
        override fun isCallInProgress() = inCall
        override fun lastSentMs() = lastSent
        override fun sentToday() = sentCount
        override fun recordSent(nowMs: Long) { lastSent = nowMs; sentCount++; uiChangedStreak = 0 }
        override fun incrementUiChangedStreak(): Int { uiChangedStreak++; return uiChangedStreak }
        override fun resetUiChangedStreak() { uiChangedStreak = 0 }
        override fun recordLastResult(result: String, nowMs: Long) {}
        override fun notifyChannelPaused(detail: String) { channelPausedNotified = true }
        override suspend fun armLaunchAndAwait(job: ArmedWhatsAppJob, onSendClicked: (Long) -> Unit, timeoutMs: Long): WhatsAppAttemptResult {
            launchedPackages.add(job.targetPackage)
            return nextAttemptResult
        }
        override fun nowMs() = now
    }

    private fun waMessage(id: Long, app: String = "business", isTest: Boolean = false) = LeasedOutboundMessage(
        messageId = id,
        leaseToken = "tok-$id",
        leaseExpiresAt = "2026-12-17T10:05:00Z",
        to = "94770000111",
        body = "Test WhatsApp reminder",
        channel = "whatsapp_device",
        simSubscriptionId = null,
        simSlot = null,
        whatsappApp = app,
        senderId = 20L,
        isTest = isTest
    )

    @Test
    fun customerUsesBusinessAndTestUsesPersonal() = runBlocking {
        val gw = FakeWhatsAppGateway()
        gw.nextLease = waMessage(1L, app = "business", isTest = false)
        assertEquals(WhatsAppJobOutcome.SENT, WhatsAppSendJobRunner(gw).runOnce())
        assertEquals(WhatsAppSelectors.PKG_BUSINESS, gw.launchedPackages.last())

        gw.now += 25_000L
        gw.nextLease = waMessage(2L, app = "personal", isTest = true)
        assertEquals(WhatsAppJobOutcome.SENT, WhatsAppSendJobRunner(gw).runOnce())
        assertEquals(WhatsAppSelectors.PKG_PERSONAL, gw.launchedPackages.last())
    }

    @Test
    fun preChecksFailFastWithoutOpeningWhatsApp() = runBlocking {
        val gw = FakeWhatsAppGateway()
        val runner = WhatsAppSendJobRunner(gw)

        gw.locked = true
        gw.nextLease = waMessage(10L)
        assertEquals(WhatsAppJobOutcome.FAILED, runner.runOnce())
        assertEquals("screen_locked", gw.reports.last().code)

        gw.locked = false
        gw.accessibilityOn = false
        gw.nextLease = waMessage(11L)
        assertEquals(WhatsAppJobOutcome.FAILED, runner.runOnce())
        assertEquals("accessibility_off", gw.reports.last().code)

        gw.accessibilityOn = true
        gw.inCall = true
        gw.nextLease = waMessage(12L)
        assertEquals(WhatsAppJobOutcome.FAILED, runner.runOnce())
        assertEquals("busy_call", gw.reports.last().code)

        gw.inCall = false
        gw.installedPackages.remove(WhatsAppSelectors.PKG_BUSINESS)
        gw.nextLease = waMessage(13L)
        assertEquals(WhatsAppJobOutcome.FAILED, runner.runOnce())
        assertEquals("app_missing", gw.reports.last().code)

        assertTrue(gw.launchedPackages.isEmpty())
    }

    @Test
    fun threeUiChangedInARowPausesWhatsAppAndReportsChannelPaused() = runBlocking {
        val gw = FakeWhatsAppGateway()
        val runner = WhatsAppSendJobRunner(gw)
        gw.nextAttemptResult = WhatsAppAttemptResult("ui_changed", "Send button missing")

        gw.nextLease = waMessage(21L)
        runner.runOnce()
        assertEquals("ui_changed", gw.reports.last().code)
        assertEquals(false, gw.pausedState)

        gw.nextLease = waMessage(22L)
        runner.runOnce()
        assertEquals("ui_changed", gw.reports.last().code)
        assertEquals(false, gw.pausedState)

        gw.nextLease = waMessage(23L)
        runner.runOnce()
        assertEquals("channel_paused", gw.reports.last().code)
        assertEquals(true, gw.pausedState)
        assertTrue(gw.channelPausedNotified)
    }

    @Test
    fun crashRecoveryDistinguishesBeforeAndAfterSendClick() = runBlocking {
        val gw = FakeWhatsAppGateway()
        gw.jobs[31L] = OutboundJobEntity(31L, "t31", "whatsapp_device", "94770000111", "Before click", "h", whatsappApp = "business", targetPackage = WhatsAppSelectors.PKG_BUSINESS, state = OutboundJobEntity.STATE_ATTEMPTING, createdAtMs = 100L)
        gw.jobs[32L] = OutboundJobEntity(32L, "t32", "whatsapp_device", "94770000111", "After click", "h", whatsappApp = "business", targetPackage = WhatsAppSelectors.PKG_BUSINESS, state = OutboundJobEntity.STATE_SEND_CLICKED, createdAtMs = 200L)

        val recovered = WhatsAppSendJobRunner(gw).recoverInFlightJobs()

        assertEquals(2, recovered)
        assertEquals(OutboundJobEntity.STATE_NOT_ATTEMPTED, gw.jobs[31L]?.state)
        assertEquals(OutboundJobEntity.STATE_UNVERIFIED, gw.jobs[32L]?.state)
        assertEquals(listOf("not_attempted", "unverified"), gw.reports.map { it.code })
    }
}
