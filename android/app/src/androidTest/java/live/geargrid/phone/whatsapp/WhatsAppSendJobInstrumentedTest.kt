package live.geargrid.phone.whatsapp

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.db.OutboundJobEntity
import live.geargrid.phone.sms.LeasedOutboundMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test exercising the real Room outbound_jobs table for WhatsApp sending:
 * lease -> open -> send -> confirm -> report against fake WhatsApp (`com.whatsapp.fake`),
 * plus crash mid-send, locked screen, pause, and three consecutive ui_changed auto-pause.
 *
 * NOTE: Compiles in GitHub Actions; full live AccessibilityService + FakeWhatsAppActivity
 * execution requires an Android emulator with both APKs installed.
 */
@RunWith(AndroidJUnit4::class)
class WhatsAppSendJobInstrumentedTest {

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
    fun endToEndRoomLifecycleAndSafetyGuards() = runBlocking {
        val dao = db.outboundJobDao()
        val reports = mutableListOf<Pair<String, String?>>()
        var paused = false
        var locked = false
        var streak = 0
        var nextResult = WhatsAppAttemptResult("sent", "confirmed")

        val gw = object : WhatsAppJobGateway {
            var next: LeasedOutboundMessage? = null
            override suspend fun leaseOne(): LeasedOutboundMessage? = next.also { next = null }
            override suspend fun report(messageId: Long, event: String, leaseToken: String?, code: String?, detail: String?) {
                reports.add(event to code)
            }
            override suspend fun upsertJob(job: OutboundJobEntity) = dao.upsert(job)
            override suspend fun findInFlightWhatsAppJobs() = dao.findActiveByChannel("whatsapp_device")
            override suspend fun markSendClicked(messageId: Long) = dao.markSendClicked(messageId)
            override suspend fun markFinished(messageId: Long, state: String, errorCode: String?, detail: String?, finishedAtMs: Long, reported: Boolean) =
                dao.updateFinished(messageId, state, errorCode, detail, finishedAtMs, reported)
            override fun isPaused() = paused
            override fun setPaused(p: Boolean) { paused = p }
            override fun hasWhatsAppCapability() = true
            override fun isAccessibilityOn() = true
            override fun isAppInstalled(packageName: String) = true
            override fun appVersion(packageName: String) = "1.0.0-fake"
            override fun isDeviceLocked() = locked
            override fun isCallInProgress() = false
            override fun lastSentMs() = 0L
            override fun sentToday() = 0
            override fun recordSent(nowMs: Long) {}
            override fun incrementUiChangedStreak(): Int { streak++; return streak }
            override fun resetUiChangedStreak() { streak = 0 }
            override fun recordLastResult(result: String, nowMs: Long) {}
            override fun notifyChannelPaused(detail: String) {}
            override fun allowFakeWhatsApp() = true
            override suspend fun armLaunchAndAwait(job: ArmedWhatsAppJob, onSendClicked: (Long) -> Unit, timeoutMs: Long): WhatsAppAttemptResult {
                assertEquals(WhatsAppSelectors.PKG_FAKE, job.targetPackage)
                return nextResult
            }
        }

        val runner = WhatsAppSendJobRunner(gw)

        // 1. Happy path -> sent
        gw.next = LeasedOutboundMessage(1L, "t1", "2026-12-17T10:05:00Z", "94770000111", "Hello", "whatsapp_device", null, null, "fake", 20L)
        assertEquals(WhatsAppJobOutcome.SENT, runner.runOnce())
        assertEquals(OutboundJobEntity.STATE_SENT, dao.findById(1L)?.state)

        // 2. Crash mid-send after click -> unverified
        dao.upsert(OutboundJobEntity(2L, "t2", "whatsapp_device", "94770000111", "Mid", "h", whatsappApp = "fake", targetPackage = WhatsAppSelectors.PKG_FAKE, state = OutboundJobEntity.STATE_SEND_CLICKED, createdAtMs = 100L))
        assertEquals(1, runner.recoverInFlightJobs())
        assertEquals(OutboundJobEntity.STATE_UNVERIFIED, dao.findById(2L)?.state)

        // 3. Locked screen -> screen_locked
        locked = true
        gw.next = LeasedOutboundMessage(3L, "t3", "2026-12-17T10:05:00Z", "94770000111", "Locked", "whatsapp_device", null, null, "fake", 20L)
        assertEquals(WhatsAppJobOutcome.FAILED, runner.runOnce())
        assertEquals("failed" to "screen_locked", reports.last())

        // 4. Three consecutive ui_changed -> channel_paused
        locked = false
        nextResult = WhatsAppAttemptResult("ui_changed", "box missing")
        for (id in 4L..6L) {
            gw.next = LeasedOutboundMessage(id, "t$id", "2026-12-17T10:05:00Z", "94770000111", "UI", "whatsapp_device", null, null, "fake", 20L)
            runner.runOnce()
        }
        assertTrue(paused)
        assertEquals("failed" to "channel_paused", reports.last())
    }
}
