package live.geargrid.phone.messaging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.sync.BriefSyncWorker
import live.geargrid.phone.sync.OutboxWorker

/**
 * Restores periodic outbound polling and triggers crash/reboot recovery for any job left in
 * `attempting` state when the Vivo phone restarts.
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val appContext = context.applicationContext
        val store = CredentialStore(appContext)
        if (!store.hasCredentials()) return
        BriefSyncWorker.schedulePeriodic(appContext)
        OutboxWorker.enqueueOneShot(appContext)
        OutboundPollWorker.schedulePeriodic(appContext)
        OutboundPollWorker.enqueueOneShot(appContext)
    }
}
