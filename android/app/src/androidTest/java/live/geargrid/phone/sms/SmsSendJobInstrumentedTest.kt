package live.geargrid.phone.sms

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.messaging.BurstLimiterLogic
import live.geargrid.phone.messaging.SimInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test exercising the real Room outbound_jobs table with a fake SmsTransport:
 * lease -> attempting -> sent, airplane mode pre-check, crash recovery (never twice), and pause.
 */
@RunWith(AndroidJUnit4::class)
class SmsSendJobInstrumentedTest {

    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun roomPersistsAttemptingAndRecoversCrashAsUnverified() = runBlocking {
        val dao = db.outboundJobDao()
        val reports = mutableListOf<Pair<String, String?>>()
        var airplane = false
        var paused = false
        val limiter = BurstLimiterLogic()
        val sent = mutableListOf<String>()

        val transport = object : SmsTransport {
            override fun divideMessage(subscriptionId: Int?, body: String) = SmsSegmenter.split(body)
            override fun sendMultipart(subscriptionId: Int?, destination: String, parts: List<String>, messageId: Long, leaseToken: String) {
                sent.add("$destination:${parts.size}")
            }
        }

        val gateway = object : SmsJobGateway {
            var next: LeasedOutboundMessage? = null
            override suspend fun leaseOne(): LeasedOutboundMessage? = next.also { next = null }
            override suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String?, detail: String?) {
                reports.add(event to code)
            }
            override suspend fun upsertJob(job: OutboundJobEntity) = dao.upsert(job)
            override suspend fun findInFlightSmsJobs() = dao.findActiveByChannel("sms")
            override suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean) =
                dao.updateFinished(messageId, state, errorCode, detail, finishedAtMs, reported)
            override fun isPaused() = paused
            override fun hasSmsCapability() = true
            override fun hasSmsPermission() = true
            override fun isAirplaneModeOn() = airplane
            override fun listSims() = listOf(SimInfo("1", 0, "Dialog", "Dialog", true))
            override fun canSendBurst(simKey: String, nowMs: Long) = limiter.canSend(simKey, nowMs, "2026-12-17")
            override fun recordBurstSent(simKey: String, nowMs: Long) = limiter.recordSend(simKey, nowMs, "2026-12-17")
            override fun recordLastResult(result: String, nowMs: Long) {}
            override fun addLimitAlert(detail: String) {}
            override suspend fun registerAndAwaitParts(messageId: Long, partsTotal: Int, timeoutMs: Long, sendAction: () -> Unit): SmsAggregateResult {
                sendAction()
                return SmsAggregateResult(allSucceeded = true, timedOut = false)
            }
        }

        val runner = SmsSendJobRunner(gateway, transport)

        // 1. Happy path
        gateway.next = LeasedOutboundMessage(1L, "tok1", "2026-12-17T10:05:00Z", "94770000001", "Hello", "sms", "1", 0, null, 10L)
        assertEquals(SmsJobOutcome.SENT, runner.runOnce())
        assertEquals(OutboundJobEntity.STATE_SENT, dao.findById(1L)?.state)

        // 2. Simulate crash during attempting -> must report unverified and never resend
        dao.upsert(OutboundJobEntity(2L, "tok2", "sms", "94770000002", "Mid-crash", "h", "1", 0, null, null, 10L, false, OutboundJobEntity.STATE_ATTEMPTING, 1, 0, 0, null, null, 100L, 100L, null, false))
        assertEquals(1, runner.recoverInFlightJobs())
        assertEquals(OutboundJobEntity.STATE_UNVERIFIED, dao.findById(2L)?.state)
        assertEquals("failed" to "unverified", reports.last())

        // 3. Airplane mode
        airplane = true
        gateway.next = LeasedOutboundMessage(3L, "tok3", "2026-12-17T10:05:00Z", "94770000003", "Air", "sms", "1", 0, null, 10L)
        assertEquals(SmsJobOutcome.FAILED, runner.runOnce())
        assertEquals("failed" to "radio_off", reports.last())

        // 4. Pause
        airplane = false
        paused = true
        gateway.next = LeasedOutboundMessage(4L, "tok4", "2026-12-17T10:05:00Z", "94770000004", "Paused", "sms", "1", 0, null, 10L)
        assertEquals(SmsJobOutcome.PAUSED, runner.runOnce())
        assertEquals(1, sent.size)
    }
}
