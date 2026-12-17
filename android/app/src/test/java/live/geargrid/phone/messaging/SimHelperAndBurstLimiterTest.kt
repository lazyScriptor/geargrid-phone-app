package live.geargrid.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimHelperAndBurstLimiterTest {

    private val sims = listOf(
        SimInfo(subscriptionId = "1", slotIndex = 0, carrierName = "Dialog", displayName = "Dialog Messaging", isReady = true, signalLevel = 4),
        SimInfo(subscriptionId = "2", slotIndex = 1, carrierName = "Mobitel", displayName = "Shop Main", isReady = true, signalLevel = 3)
    )

    @Test
    fun migratesLegacyDisplayNameFilterToSubscriptionId() {
        assertEquals("1", SimHelper.resolveMigratedSimFilter("Dialog Messaging", sims))
        assertEquals("1", SimHelper.resolveMigratedSimFilter("Dialog", sims))
        assertEquals("2", SimHelper.resolveMigratedSimFilter("Shop Main (SIM 2)", sims))
        assertEquals("2", SimHelper.resolveMigratedSimFilter("2", sims))
        assertNull(SimHelper.resolveMigratedSimFilter("all", sims))
        assertNull(SimHelper.resolveMigratedSimFilter(null, sims))
    }

    @Test
    fun matchesCallLogAccountToStableSimInfo() {
        assertEquals("1", SimHelper.matchSimForCallAccount("1", sims)?.subscriptionId)
        assertEquals("2", SimHelper.matchSimForCallAccount("sub_2_mobitel", sims)?.subscriptionId)
        assertEquals("2", SimHelper.matchSimForCallAccount("Shop Main", sims)?.subscriptionId)
        assertNull(SimHelper.matchSimForCallAccount("unknown", sims))
    }

    @Test
    fun burstLimiterEnforces30MinuteWindowAndResetsAfterExpiry() {
        val limiter = BurstLimiterLogic(burstLimit = 25, burstWindowMs = 30 * 60_000L, dailyLimit = 150)
        val start = 1_700_000_000_000L
        for (i in 0 until 25) {
            assertTrue("Send #$i should be allowed", limiter.canSend("1", start + i * 1000L, "2026-12-17"))
            limiter.recordSend("1", start + i * 1000L, "2026-12-17")
        }
        // 26th message inside 30 min must be blocked.
        assertFalse(limiter.canSend("1", start + 60_000L, "2026-12-17"))
        assertEquals(25, limiter.countInWindow("1", start + 60_000L))
        assertEquals(25, limiter.countToday("1", "2026-12-17"))

        // Other SIM is tracked independently.
        assertTrue(limiter.canSend("2", start + 60_000L, "2026-12-17"))

        // After 30 minutes + 1 ms, window clears.
        val afterWindow = start + 30 * 60_000L + 30_000L
        assertTrue(limiter.canSend("1", afterWindow, "2026-12-17"))
    }

    @Test
    fun burstLimiterRoundTripsThroughJson() {
        val limiter = BurstLimiterLogic(burstLimit = 3, dailyLimit = 10)
        val now = 1_700_000_000_000L
        limiter.recordSend("1", now, "2026-12-17")
        limiter.recordSend("1", now + 1000L, "2026-12-17")

        val restored = BurstLimiterLogic(burstLimit = 3, dailyLimit = 10)
        restored.loadJson(limiter.toJson())
        assertEquals(2, restored.countToday("1", "2026-12-17"))
        assertEquals(2, restored.countInWindow("1", now + 2000L))
        assertEquals(0, restored.countToday("1", "2026-12-18"))
    }
}
