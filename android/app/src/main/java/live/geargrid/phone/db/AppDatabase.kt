package live.geargrid.phone.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "briefs")
data class BriefEntity(
    @PrimaryKey val customerId: Long,
    val displayName: String,
    val companyName: String?,
    val parentCompany: String?,
    val rating: Double?,
    val status: String,
    val balanceDue: Double,
    val depositBalance: Double,
    val idRetained: Boolean,
    val activeItemsJson: String,
    val invoiceCount: Int,
    val firstRental: String?,
    val lastRental: String?,
    val lastPaymentJson: String?,
    val lastReviewComment: String?,
    val summaryLine: String,
    val updatedAt: String,
    val syncedAt: String,
    // Release 3: set when the shop's profile sends them. Used for the offline customer search.
    val hasDues: Boolean = false,
    val nicNumber: String? = null,
    // Customer tiers (slice 1): null until the shop has tiers on and the customer has been evaluated.
    val tierLevel: Int? = null,
    val tierName: String? = null,
    val tierColor: String? = null,
    val tierPinned: Boolean = false
)

@Entity(
    tableName = "brief_phones",
    primaryKeys = ["phoneE164", "customerId"],
    indices = [Index(value = ["phoneE164"])]
)
data class BriefPhoneEntity(
    val phoneE164: String,
    val customerId: Long
)

@Entity(tableName = "contact_index")
data class ContactIndexEntity(
    @PrimaryKey val phoneE164: String,
    val displayName: String,
    val contactKey: String,
    val updatedAt: Long
)

@Entity(tableName = "contact_state")
data class ContactStateEntity(
    @PrimaryKey val contactKey: String,
    val payloadHash: String,
    val updatedAt: Long
)

@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val payloadJson: String,
    val attempts: Int = 0,
    val nextRetryAt: Long = 0,
    val createdAt: Long
)

@Dao
interface ContactSyncDao {
    @Query("SELECT * FROM contact_state")
    suspend fun getAllState(): List<ContactStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStates(rows: List<ContactStateEntity>)

    @Query("DELETE FROM contact_state WHERE contactKey IN (:keys)")
    suspend fun deleteStatesByKeys(keys: List<String>)

    @Query("SELECT COUNT(*) FROM outbox")
    suspend fun countOutbox(): Int

    @Query("DELETE FROM contact_state")
    suspend fun clearAllState()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContactIndex(rows: List<ContactIndexEntity>)

    @Query("DELETE FROM contact_index WHERE contactKey IN (:keys)")
    suspend fun deleteContactIndexByKeys(keys: List<String>)

    @Query("DELETE FROM contact_index")
    suspend fun clearAllContactIndex()

    @Insert
    suspend fun enqueueOutbox(row: OutboxEntity)

    @Query("SELECT * FROM outbox WHERE nextRetryAt <= :nowMs ORDER BY createdAt ASC LIMIT :limit")
    suspend fun getDueOutbox(nowMs: Long, limit: Int = 50): List<OutboxEntity>

    @Query("DELETE FROM outbox WHERE id = :id")
    suspend fun deleteOutboxById(id: Long)

    @Query("UPDATE outbox SET attempts = :attempts, nextRetryAt = :nextRetryAt WHERE id = :id")
    suspend fun updateOutboxRetry(id: Long, attempts: Int, nextRetryAt: Long)
}

@Dao
interface BriefDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBriefs(rows: List<BriefEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBriefPhones(rows: List<BriefPhoneEntity>)

    @Query("DELETE FROM brief_phones WHERE customerId IN (:customerIds)")
    suspend fun deleteBriefPhonesByCustomerIds(customerIds: List<Long>)

    @Query("DELETE FROM briefs WHERE customerId IN (:customerIds)")
    suspend fun deleteBriefsByCustomerIds(customerIds: List<Long>)

    @Query(
        "SELECT b.* FROM briefs b " +
            "INNER JOIN brief_phones bp ON bp.customerId = b.customerId " +
            "WHERE bp.phoneE164 = :phoneE164 LIMIT 1"
    )
    suspend fun findBriefByPhone(phoneE164: String): BriefEntity?

    @Query("SELECT * FROM contact_index WHERE phoneE164 = :phoneE164 LIMIT 1")
    suspend fun findContactByPhone(phoneE164: String): ContactIndexEntity?

    /**
     * Offline customer search over the local cache: name, company, NIC, customer ID or phone.
     * [text] and [nic] are already trimmed; [nic] has spaces removed and is upper case.
     */
    @Query(
        "SELECT DISTINCT b.* FROM briefs b " +
            "LEFT JOIN brief_phones bp ON bp.customerId = b.customerId " +
            "WHERE (:text != '' AND (b.displayName LIKE '%' || :text || '%' OR b.companyName LIKE '%' || :text || '%')) " +
            "OR (:nic != '' AND b.nicNumber IS NOT NULL AND REPLACE(UPPER(b.nicNumber), ' ', '') LIKE '%' || :nic || '%') " +
            "OR (:id > 0 AND b.customerId = :id) " +
            "OR (:digits != '' AND bp.phoneE164 LIKE '%' || :digits || '%') " +
            "ORDER BY b.displayName ASC LIMIT :limit"
    )
    suspend fun searchCustomers(text: String, nic: String, id: Long, digits: String, limit: Int = 30): List<BriefEntity>

    /** Synced phone contacts: by phone number only. */
    @Query("SELECT * FROM contact_index WHERE phoneE164 LIKE '%' || :digits || '%' ORDER BY displayName ASC LIMIT :limit")
    suspend fun searchContactsByPhone(digits: String, limit: Int = 10): List<ContactIndexEntity>

    @Query("SELECT COUNT(*) FROM briefs")
    suspend fun countBriefs(): Int

    @Query("SELECT phoneE164 FROM brief_phones WHERE customerId = :customerId")
    suspend fun getPhonesForCustomer(customerId: Long): List<String>

    @Query("DELETE FROM briefs")
    suspend fun clearBriefs()

    @Query("DELETE FROM brief_phones")
    suspend fun clearBriefPhones()
}

@Database(
    entities = [
        BriefEntity::class,
        BriefPhoneEntity::class,
        ContactIndexEntity::class,
        ContactStateEntity::class,
        OutboxEntity::class,
        ActiveCallEntity::class,
        OutboundJobEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun contactSyncDao(): ContactSyncDao
    abstract fun briefDao(): BriefDao
    abstract fun activeCallDao(): ActiveCallDao
    abstract fun outboundJobDao(): OutboundJobDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * 3 -> 4: tier columns on the cached briefs. This database also holds the outbox and the call
         * alerts, so the upgrade only ADDS columns and never drops or recreates a table. The SQL lives
         * in [MIGRATION_3_4_SQL] so a plain JVM test can check it without a device.
         */
        val MIGRATION_3_4_SQL = listOf(
            "ALTER TABLE `briefs` ADD COLUMN `tierLevel` INTEGER",
            "ALTER TABLE `briefs` ADD COLUMN `tierName` TEXT",
            "ALTER TABLE `briefs` ADD COLUMN `tierColor` TEXT",
            "ALTER TABLE `briefs` ADD COLUMN `tierPinned` INTEGER NOT NULL DEFAULT 0"
        )

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_3_4_SQL.forEach { db.execSQL(it) }
            }
        }

        /**
         * 4 -> 5: durable outbound_jobs table shared by SMS and WhatsApp senders so a crash or reboot
         * mid-send is always reported as unverified / not_attempted and never sent twice.
         */
        val MIGRATION_4_5_SQL = listOf(
            """
            CREATE TABLE IF NOT EXISTS `outbound_jobs` (
                `messageId` INTEGER NOT NULL,
                `leaseToken` TEXT NOT NULL,
                `channel` TEXT NOT NULL,
                `toPhone` TEXT NOT NULL,
                `body` TEXT NOT NULL,
                `bodyHash` TEXT NOT NULL,
                `simSubscriptionId` TEXT,
                `simSlot` INTEGER,
                `whatsappApp` TEXT,
                `targetPackage` TEXT,
                `senderId` INTEGER NOT NULL,
                `isTest` INTEGER NOT NULL,
                `state` TEXT NOT NULL,
                `partsTotal` INTEGER NOT NULL,
                `partsSentOk` INTEGER NOT NULL,
                `partsFailed` INTEGER NOT NULL,
                `lastErrorCode` TEXT,
                `detail` TEXT,
                `createdAtMs` INTEGER NOT NULL,
                `attemptingAtMs` INTEGER,
                `finishedAtMs` INTEGER,
                `reported` INTEGER NOT NULL,
                PRIMARY KEY(`messageId`)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_outbound_jobs_channel_state` ON `outbound_jobs` (`channel`, `state`)"
        )

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_4_5_SQL.forEach { db.execSQL(it) }
            }
        }

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "geargrid_phone_assistant.db"
                )
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
