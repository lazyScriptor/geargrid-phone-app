package live.geargrid.phone.whatsapp

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import live.geargrid.phone.AlertStore
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.messaging.MessagingHeartbeat
import live.geargrid.phone.messaging.OutboundReportQueue

/**
 * Strictly scoped AccessibilityService for WhatsApp Business (com.whatsapp.w4b) and personal
 * WhatsApp (com.whatsapp).
 *
 * Safety rules:
 * - Does NOTHING when no job is armed for the foreground package.
 * - Never reads, stores, or uploads chat history or contact names.
 * - Never clicks anything other than the Send button (once!) or a known dialog's dismiss button.
 */
class GearGridWhatsAppAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val job = WhatsAppRuntime.armedJob ?: return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != job.targetPackage) return

        // Respect pause switch even mid-attempt if Send has not been pressed yet.
        val store = CredentialStore(applicationContext)
        if (store.isWhatsAppPaused() && !job.sendClicked) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            WhatsAppRuntime.completeActive(WhatsAppAttemptResult("not_attempted", "WhatsApp paused before Send"))
            return
        }

        val root = rootInActiveWindow ?: return
        val rawNodes = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, rawNodes, maxNodes = 250)

        val snapshot = ScreenSnapshot(
            packageName = pkg,
            nodes = rawNodes.mapIndexed { idx, node ->
                ScreenNode(
                    index = idx,
                    viewId = node.viewIdResourceName,
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    clickable = node.isClickable,
                    editable = node.isEditable
                )
            }
        )

        when (val decision = WhatsAppDecisionEngine.decideNextAction(snapshot, job)) {
            is WhatsAppDecision.Ignore,
            is WhatsAppDecision.Wait -> {
                // Keep waiting until timeout or next window update.
            }
            is WhatsAppDecision.ClickSend -> {
                if (job.sendClicked) return
                val target = rawNodes.getOrNull(decision.sendNodeIndex) ?: return
                // Mark send_clicked BEFORE clicking so a crash right after click is always unverified, never resent.
                job.sendClicked = true
                WhatsAppRuntime.onSendClickedCallback?.invoke(job.messageId)
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            is WhatsAppDecision.ConfirmSent -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                WhatsAppRuntime.completeActive(WhatsAppAttemptResult("sent", "Confirmed outgoing bubble"))
            }
            is WhatsAppDecision.DismissAndFail -> {
                decision.dismissNodeIndex?.let { idx ->
                    rawNodes.getOrNull(idx)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                performGlobalAction(GLOBAL_ACTION_HOME)
                WhatsAppRuntime.completeActive(WhatsAppAttemptResult(decision.code, decision.detail))
            }
            is WhatsAppDecision.ReportUiChanged -> {
                // Only report ui_changed if not mid-transition; WhatsAppSendJob applies a short grace period or completes.
                performGlobalAction(GLOBAL_ACTION_HOME)
                WhatsAppRuntime.completeActive(WhatsAppAttemptResult("ui_changed", decision.detail))
            }
        }
    }

    override fun onInterrupt() {
        notifyAccessibilityDisabled("Accessibility service interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        notifyAccessibilityDisabled("Accessibility service turned off")
        return super.onUnbind(intent)
    }

    private fun notifyAccessibilityDisabled(reason: String) {
        val appContext = applicationContext
        val store = CredentialStore(appContext)
        if (!store.hasCredentials()) return
        WhatsAppRuntime.recordLastResult(appContext, "accessibility_off")
        runCatching {
            AlertStore.add(store, "WhatsApp accessibility off", reason, "alerts", "whatsapp_problem", null)
        }
        val active = WhatsAppRuntime.armedJob
        if (active != null) {
            val code = if (active.sendClicked) "unverified" else "accessibility_off"
            WhatsAppRuntime.completeActive(WhatsAppAttemptResult(code, reason))
            CoroutineScope(Dispatchers.IO).launch {
                OutboundReportQueue.report(appContext, store, active.messageId, "failed", active.leaseToken, code, reason)
            }
        }
        CoroutineScope(Dispatchers.IO).launch {
            MessagingHeartbeat.send(appContext, store)
        }
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, maxNodes: Int) {
        if (node == null || out.size >= maxNodes) return
        out.add(node)
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            collectNodes(node.getChild(i), out, maxNodes)
        }
    }
}
