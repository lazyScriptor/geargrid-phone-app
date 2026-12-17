package live.geargrid.phone.whatsapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests [WhatsAppDecisionEngine.decideNextAction] against saved accessibility-tree fixtures
 * (all fake numbers and fake reminder text; zero real customer data).
 */
class WhatsAppDecisionEngineTest {

    private val pkgBiz = WhatsAppSelectors.PKG_BUSINESS
    private val sampleBody = "ආයුබෝවන් කමල්, ඔබගේ යන්ත්‍ර කුලී බිල්පත පිළිබඳ මතක් කිරීමකි."

    private fun job(body: String = sampleBody, sendClicked: Boolean = false) = ArmedWhatsAppJob(
        messageId = 201L,
        leaseToken = "tok-201",
        targetPackage = pkgBiz,
        toPhone = "94770000111",
        body = body,
        sendClicked = sendClicked
    )

    @Test
    fun fixture1_normalChatClicksSendByViewId() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/conversation_contact_name", text = "+94 77 000 0111"),
                ScreenNode(1, viewId = "$pkgBiz:id/entry", text = sampleBody, editable = true),
                ScreenNode(2, viewId = "$pkgBiz:id/send", contentDescription = "Send", clickable = true)
            )
        )
        assertEquals(WhatsAppDecision.ClickSend(2), WhatsAppDecisionEngine.decideNextAction(snapshot, job()))
    }

    @Test
    fun fixture2_emptyBoxReportsUiChangedWithoutClicking() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/entry", text = "", editable = true),
                ScreenNode(1, viewId = "$pkgBiz:id/send", contentDescription = "Send", clickable = true)
            )
        )
        val decision = WhatsAppDecisionEngine.decideNextAction(snapshot, job())
        assertTrue(decision is WhatsAppDecision.ReportUiChanged)
    }

    @Test
    fun fixture3_wrongTextInBoxReportsUiChangedWithoutClicking() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/entry", text = "Some unrelated draft message", editable = true),
                ScreenNode(1, viewId = "$pkgBiz:id/send", contentDescription = "Send", clickable = true)
            )
        )
        val decision = WhatsAppDecisionEngine.decideNextAction(snapshot, job())
        assertTrue(decision is WhatsAppDecision.ReportUiChanged)
    }

    @Test
    fun fixture4_notOnWhatsAppDialogDismissesAndReportsNotOnWhatsApp() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "android:id/message", text = "The phone number shared via url is invalid."),
                ScreenNode(1, viewId = "android:id/button1", text = "OK", clickable = true)
            )
        )
        val decision = WhatsAppDecisionEngine.decideNextAction(snapshot, job())
        assertTrue(decision is WhatsAppDecision.DismissAndFail)
        val fail = decision as WhatsAppDecision.DismissAndFail
        assertEquals("not_on_whatsapp", fail.code)
        assertEquals(1, fail.dismissNodeIndex)
    }

    @Test
    fun fixture5_updateRequiredScreenReportsAppNeedsAttention() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "android:id/message", text = "This version of WhatsApp became obsolete. Please update WhatsApp."),
                ScreenNode(1, viewId = "android:id/button1", text = "OK", clickable = true)
            )
        )
        val decision = WhatsAppDecisionEngine.decideNextAction(snapshot, job())
        assertTrue(decision is WhatsAppDecision.DismissAndFail)
        assertEquals("app_needs_attention", (decision as WhatsAppDecision.DismissAndFail).code)
    }

    @Test
    fun fixture6_sinhalaUiFindsSendBySinhalaContentDescription() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/entry", text = sampleBody, editable = true),
                ScreenNode(1, viewId = "$pkgBiz:id/unknown_new_id", contentDescription = "යවන්න", clickable = true)
            )
        )
        assertEquals(WhatsAppDecision.ClickSend(1), WhatsAppDecisionEngine.decideNextAction(snapshot, job()))
    }

    @Test
    fun fixture7_englishAndTamilUiFindSendByContentDescription() {
        val enSnapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/entry", text = "Payment reminder", editable = true),
                ScreenNode(1, viewId = null, contentDescription = "Send", clickable = true)
            )
        )
        assertEquals(WhatsAppDecision.ClickSend(1), WhatsAppDecisionEngine.decideNextAction(enSnapshot, job(body = "Payment reminder")))

        val taSnapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/entry", text = "கட்டண நினைவூட்டல்", editable = true),
                ScreenNode(1, viewId = null, contentDescription = "அனுப்பு", clickable = true)
            )
        )
        assertEquals(WhatsAppDecision.ClickSend(1), WhatsAppDecisionEngine.decideNextAction(taSnapshot, job(body = "கட்டண நினைவூட்டல்")))
    }

    @Test
    fun fixture8_unknownScreenReportsUiChanged() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, text = "Settings"),
                ScreenNode(1, text = "Linked devices")
            )
        )
        assertTrue(WhatsAppDecisionEngine.decideNextAction(snapshot, job()) is WhatsAppDecision.ReportUiChanged)
    }

    @Test
    fun ignoresEventsFromOtherPackages() {
        val snapshot = ScreenSnapshot(
            packageName = "com.android.launcher",
            nodes = listOf(ScreenNode(0, text = "Home"))
        )
        assertEquals(WhatsAppDecision.Ignore, WhatsAppDecisionEngine.decideNextAction(snapshot, job()))
    }

    @Test
    fun confirmsSentWhenBoxEmptyAndNewestOutgoingBubbleMatchesPrefix() {
        val snapshot = ScreenSnapshot(
            packageName = pkgBiz,
            nodes = listOf(
                ScreenNode(0, viewId = "$pkgBiz:id/message_text", text = "Earlier message"),
                ScreenNode(1, viewId = "$pkgBiz:id/message_text", text = sampleBody),
                ScreenNode(2, viewId = "$pkgBiz:id/entry", text = "", editable = true)
            )
        )
        assertEquals(WhatsAppDecision.ConfirmSent, WhatsAppDecisionEngine.decideNextAction(snapshot, job(sendClicked = true)))
    }
}
