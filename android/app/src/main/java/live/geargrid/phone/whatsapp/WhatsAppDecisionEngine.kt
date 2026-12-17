package live.geargrid.phone.whatsapp

/** Minimal accessibility-node projection used by [WhatsAppDecisionEngine]. */
data class ScreenNode(
    val index: Int,
    val viewId: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val clickable: Boolean = false,
    val editable: Boolean = false
)

data class ScreenSnapshot(
    val packageName: String,
    val nodes: List<ScreenNode>
)

data class ArmedWhatsAppJob(
    val messageId: Long,
    val leaseToken: String,
    val targetPackage: String,
    val toPhone: String,
    val body: String,
    val isTest: Boolean = false,
    @Volatile var sendClicked: Boolean = false
)

sealed class WhatsAppDecision {
    object Ignore : WhatsAppDecision()
    object Wait : WhatsAppDecision()
    data class ClickSend(val sendNodeIndex: Int) : WhatsAppDecision()
    object ConfirmSent : WhatsAppDecision()
    data class DismissAndFail(val code: String, val detail: String, val dismissNodeIndex: Int?) : WhatsAppDecision()
    data class ReportUiChanged(val detail: String) : WhatsAppDecision()
}

/**
 * Pure, deterministic decision logic for WhatsApp accessibility automation.
 * Tested directly on the JVM against saved accessibility-tree fixtures.
 */
object WhatsAppDecisionEngine {

    fun decideNextAction(snapshot: ScreenSnapshot, job: ArmedWhatsAppJob): WhatsAppDecision {
        if (snapshot.packageName != job.targetPackage) return WhatsAppDecision.Ignore

        val allTextLower = snapshot.nodes
            .mapNotNull { it.text?.takeIf { s -> s.isNotBlank() } }
            .joinToString(" ")
            .lowercase()

        // 1. Recognise special dialogs before touching anything else.
        val dismissIdx = findDismissButtonIndex(snapshot.nodes)
        if (WhatsAppSelectors.NOT_ON_WHATSAPP_PHRASES.any { allTextLower.contains(it) }) {
            return WhatsAppDecision.DismissAndFail(
                code = "not_on_whatsapp",
                detail = "Number is not registered on WhatsApp",
                dismissNodeIndex = dismissIdx
            )
        }
        if (WhatsAppSelectors.NEEDS_ATTENTION_PHRASES.any { allTextLower.contains(it) }) {
            return WhatsAppDecision.DismissAndFail(
                code = "app_needs_attention",
                detail = "WhatsApp requires update, verification or restore",
                dismissNodeIndex = dismissIdx
            )
        }

        val entryNode = snapshot.nodes.firstOrNull {
            WhatsAppSelectors.isEntryId(it.viewId, job.targetPackage)
        }
        val expectedBody = WhatsAppSelectors.normalizeText(job.body)
        val entryText = WhatsAppSelectors.normalizeText(entryNode?.text)

        // 2. After Send was clicked once: confirm message box is empty AND newest bubble has prefix.
        if (job.sendClicked) {
            if (entryNode == null) return WhatsAppDecision.Wait
            val prefix = expectedBody.take(24)
            val bubbles = snapshot.nodes.filter {
                WhatsAppSelectors.isOutgoingBubbleId(it.viewId, job.targetPackage) && !it.text.isNullOrBlank()
            }
            val latestBubbleText = WhatsAppSelectors.normalizeText(bubbles.lastOrNull()?.text)
            if (entryText.isEmpty() && prefix.isNotEmpty() && latestBubbleText.contains(prefix)) {
                return WhatsAppDecision.ConfirmSent
            }
            return WhatsAppDecision.Wait
        }

        // 3. Before Send is clicked: must see the conversation entry box with the exact expected text.
        if (entryNode == null) {
            return WhatsAppDecision.ReportUiChanged("WhatsApp conversation entry box not found")
        }
        if (entryText.isEmpty()) {
            return WhatsAppDecision.ReportUiChanged("WhatsApp message box is empty")
        }
        if (entryText != expectedBody) {
            return WhatsAppDecision.ReportUiChanged("WhatsApp message box text does not match armed job")
        }

        // 4. Find the Send button by view id first, then by EN/SI/TA content description.
        val sendNode = snapshot.nodes.firstOrNull { WhatsAppSelectors.isSendId(it.viewId, job.targetPackage) }
            ?: snapshot.nodes.firstOrNull { WhatsAppSelectors.isSendContentDesc(it.contentDescription) }

        if (sendNode == null) {
            return WhatsAppDecision.ReportUiChanged("WhatsApp Send button not found")
        }

        return WhatsAppDecision.ClickSend(sendNode.index)
    }

    private fun findDismissButtonIndex(nodes: List<ScreenNode>): Int? {
        nodes.firstOrNull { it.viewId in WhatsAppSelectors.DIALOG_DISMISS_IDS && it.clickable }
            ?.let { return it.index }
        nodes.firstOrNull { node ->
            node.clickable && WhatsAppSelectors.normalizeText(node.text).lowercase() in WhatsAppSelectors.DIALOG_OK_LABELS
        }?.let { return it.index }
        return null
    }
}
