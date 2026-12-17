package live.geargrid.phone.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.PhoneStrings
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.sms.AndroidSmsJobGateway
import live.geargrid.phone.sms.AndroidSmsTransport
import live.geargrid.phone.sms.SmsJobOutcome
import live.geargrid.phone.sms.SmsSendJobRunner
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared foreground service that executes outbound SMS (and WhatsApp in Part C) send jobs one at a
 * time while displaying a quiet ongoing notification so Vivo Funtouch/OriginOS does not kill the
 * process mid-send.
 */
class MessagingForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        live.geargrid.phone.whatsapp.WhatsAppChannelWiring.register()
        ensureChannel(this)
        val notification = buildNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (running.compareAndSet(false, true)) {
            scope.launch {
                try {
                    drainOutbound(applicationContext)
                } finally {
                    running.set(false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        running.set(false)
    }

    private suspend fun drainOutbound(appContext: Context) {
        val store = CredentialStore(appContext)
        if (!store.hasCredentials()) return

        // 1. Recover any crashed SMS jobs and drain leased SMS messages one at a time.
        val smsGateway = AndroidSmsJobGateway(appContext, store)
        val smsRunner = SmsSendJobRunner(smsGateway, AndroidSmsTransport(appContext))
        smsRunner.recoverInFlightJobs()

        // 2. Allow additional channels (e.g. WhatsApp in Part C) to run recovery/sends in the same service.
        extraChannelDrain?.invoke(appContext, store)

        // 3. Process SMS messages one at a time (up to MAX_PER_WAKEUP per service run so shortService stays well under 3 min).
        var processed = 0
        while (processed < MAX_PER_WAKEUP) {
            val outcome = smsRunner.runOnce()
            if (outcome == SmsJobOutcome.IDLE || outcome == SmsJobOutcome.PAUSED) break
            processed++
        }

        // 4. Prune completed Room jobs older than 7 days.
        runCatching {
            val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000L
            AppDatabase.getInstance(appContext).outboundJobDao().pruneOldCompleted(cutoff)
        }
    }

    companion object {
        const val CHANNEL_MESSAGING = "messaging_sender"
        private const val NOTIFICATION_ID = 9201
        private const val MAX_PER_WAKEUP = 10
        private val running = AtomicBoolean(false)

        /** Hook registered by Part C (WhatsApp) so both channels share one foreground service. */
        @Volatile
        var extraChannelDrain: (suspend (Context, CredentialStore) -> Unit)? = null

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, MessagingForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(appContext, intent)
            }
        }

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(
                CHANNEL_MESSAGING,
                "Automated Messages",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while GearGrid is sending scheduled shop messages."
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }

        private fun buildNotification(context: Context): Notification {
            val store = CredentialStore(context)
            val lang = PhoneStrings.resolveLanguage(store.getAppLanguage())
            val title = PhoneStrings.get(lang, "notif_sending_title")
            val body = PhoneStrings.get(lang, "notif_sending_body")
            val icon = context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_email
            return NotificationCompat.Builder(context, CHANNEL_MESSAGING)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(body)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }
    }
}
