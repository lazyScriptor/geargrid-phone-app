package live.geargrid.phone.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * Local durable record of every leased outbound message (shared by SMS and WhatsApp channels).
 *
 * Written with state = "attempting" BEFORE calling Android's SmsManager or opening WhatsApp so that
 * a crash or reboot mid-send can never cause the same message to be sent twice.
 */
@Entity(
    tableName = "outbound_jobs",
    indices = [Index(value = ["channel", "state"])]
)
data class OutboundJobEntity(
    @PrimaryKey val messageId: Long,
    val leaseToken: String,
    val channel: String,
    val toPhone: String,
    val body: String,
    val bodyHash: String,
    val simSubscriptionId: String? = null,
    val simSlot: Int? = null,
    val whatsappApp: String? = null,
    val targetPackage: String? = null,
    val senderId: Long = 0L,
    val isTest: Boolean = false,
    val state: String,
    val partsTotal: Int = 0,
    val partsSentOk: Int = 0,
    val partsFailed: Int = 0,
    val lastErrorCode: String? = null,
    val detail: String? = null,
    val createdAtMs: Long = 0L,
    val attemptingAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val reported: Boolean = false
) {
    companion object {
        const val STATE_LEASED = "leased"
        const val STATE_ATTEMPTING = "attempting"
        const val STATE_SEND_CLICKED = "send_clicked"
        const val STATE_SENT = "sent"
        const val STATE_FAILED = "failed"
        const val STATE_UNVERIFIED = "unverified"
        const val STATE_NOT_ATTEMPTED = "not_attempted"
    }
}

@Dao
interface OutboundJobDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: OutboundJobEntity)

    @Query("SELECT * FROM outbound_jobs WHERE messageId = :messageId LIMIT 1")
    suspend fun findById(messageId: Long): OutboundJobEntity?

    @Query("SELECT * FROM outbound_jobs WHERE channel = :channel AND state IN ('leased', 'attempting', 'send_clicked') ORDER BY createdAtMs ASC")
    suspend fun findActiveByChannel(channel: String): List<OutboundJobEntity>

    @Query("SELECT * FROM outbound_jobs WHERE state IN ('attempting', 'send_clicked') ORDER BY createdAtMs ASC")
    suspend fun findAllInFlight(): List<OutboundJobEntity>

    @Query("UPDATE outbound_jobs SET state = 'attempting', attemptingAtMs = :attemptingAtMs, partsTotal = :partsTotal WHERE messageId = :messageId")
    suspend fun markAttempting(messageId: Long, attemptingAtMs: Long, partsTotal: Int)

    @Query("UPDATE outbound_jobs SET state = 'send_clicked' WHERE messageId = :messageId")
    suspend fun markSendClicked(messageId: Long)

    @Query(
        "UPDATE outbound_jobs SET partsSentOk = partsSentOk + :okDelta, partsFailed = partsFailed + :failDelta, " +
            "lastErrorCode = COALESCE(:errorCode, lastErrorCode) WHERE messageId = :messageId"
    )
    suspend fun recordPartResult(messageId: Long, okDelta: Int, failDelta: Int, errorCode: String?)

    @Query(
        "UPDATE outbound_jobs SET state = :state, lastErrorCode = :errorCode, detail = :detail, " +
            "finishedAtMs = :finishedAtMs, reported = :reported WHERE messageId = :messageId"
    )
    suspend fun updateFinished(
        messageId: Long,
        state: String,
        errorCode: String?,
        detail: String?,
        finishedAtMs: Long,
        reported: Boolean
    )

    @Query("UPDATE outbound_jobs SET reported = 1 WHERE messageId = :messageId")
    suspend fun markReported(messageId: Long)

    @Query("DELETE FROM outbound_jobs WHERE reported = 1 AND finishedAtMs IS NOT NULL AND finishedAtMs < :cutoffMs")
    suspend fun pruneOldCompleted(cutoffMs: Long)
}
