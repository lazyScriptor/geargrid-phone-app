package live.geargrid.phone.messaging

import android.content.Context
import live.geargrid.phone.CredentialStore
import live.geargrid.phone.api.DeviceApiClient
import live.geargrid.phone.db.AppDatabase
import live.geargrid.phone.db.OutboxEntity
import live.geargrid.phone.sync.OutboxWorker
import org.json.JSONObject

/**
 * Reports outbound message lifecycle events (attempting, sent, delivered, failed) to the server.
 * When offline or encountering transient server errors, falls back to the durable Room outbox so
 * reports are never lost during no-data periods.
 */
object OutboundReportQueue {

    suspend fun report(
        context: Context,
        store: CredentialStore,
        messageId: Long,
        event: String,
        leaseToken: String? = null,
        code: String? = null,
        detail: String? = null,
        providerMessageId: String? = null
    ): Boolean {
        val body = JSONObject().apply {
            put("event", event)
            if (!leaseToken.isNullOrBlank()) put("lease_token", leaseToken.take(64))
            if (!code.isNullOrBlank()) put("code", code.take(40))
            if (!detail.isNullOrBlank()) put("detail", detail.take(300))
            if (!providerMessageId.isNullOrBlank()) put("provider_message_id", providerMessageId.take(120))
        }
        return try {
            DeviceApiClient(store).post("/device/messages/$messageId/report", body)
            true
        } catch (e: DeviceApiClient.HttpException) {
            if (e.code == 400 || e.code == 401 || e.code == 403 || e.code == 404 || e.code == 409) {
                false
            } else {
                enqueueOutbox(context, messageId, body)
                false
            }
        } catch (_: Exception) {
            enqueueOutbox(context, messageId, body)
            false
        }
    }

    private suspend fun enqueueOutbox(context: Context, messageId: Long, body: JSONObject) {
        val envelope = JSONObject().apply {
            put("message_id", messageId)
            put("body", body)
        }
        AppDatabase.getInstance(context).contactSyncDao().enqueueOutbox(
            OutboxEntity(
                kind = OutboxWorker.KIND_MESSAGE_REPORT,
                payloadJson = envelope.toString(),
                createdAt = System.currentTimeMillis()
            )
        )
        OutboxWorker.enqueueOneShot(context)
    }
}
