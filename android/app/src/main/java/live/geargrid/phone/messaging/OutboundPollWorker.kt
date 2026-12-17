package live.geargrid.phone.messaging

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.sms.AndroidSmsJobGateway
import live.geargrid.phone.sms.AndroidSmsTransport
import live.geargrid.phone.sms.SmsSendJobRunner
import java.util.concurrent.TimeUnit

/**
 * Periodic (every 15 minutes) and FCM-triggered worker that sends a messaging heartbeat, recovers
 * any crashed in-flight jobs, and starts [MessagingForegroundService] when work is pending.
 */
class OutboundPollWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        live.geargrid.phone.whatsapp.WhatsAppChannelWiring.register()
        val store = CredentialStore(applicationContext)
        if (!store.hasCredentials()) return@withContext Result.success()

        // Always recover any crashed in-flight jobs even if network or foreground service is restricted.
        val smsGateway = AndroidSmsJobGateway(applicationContext, store)
        SmsSendJobRunner(smsGateway, AndroidSmsTransport(applicationContext)).recoverInFlightJobs()

        val hasInFlight = runCatching {
            AppDatabase.getInstance(applicationContext).outboundJobDao().findAllInFlight().isNotEmpty()
        }.getOrDefault(false)

        val heartbeat = MessagingHeartbeat.send(applicationContext, store)
        val pending = heartbeat?.pending ?: 0

        val smsReady = store.isCapabilityEnabled("sms_sender") && !store.isSmsPaused()
        val waReady = store.isCapabilityEnabled("whatsapp_sender") && !store.isWhatsAppPaused()

        if ((pending > 0 && (smsReady || waReady)) || hasInFlight) {
            MessagingForegroundService.start(applicationContext)
        }
        Result.success()
    }

    companion object {
        private const val UNIQUE_PERIODIC = "geargrid_outbound_poll_periodic"
        private const val UNIQUE_ONESHOT = "geargrid_outbound_poll_oneshot"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<OutboundPollWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun enqueueOneShot(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<OutboundPollWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_ONESHOT, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(UNIQUE_PERIODIC)
            wm.cancelUniqueWork(UNIQUE_ONESHOT)
        }
    }
}
