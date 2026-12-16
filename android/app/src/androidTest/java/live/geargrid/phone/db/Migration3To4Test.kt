package live.geargrid.phone.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Room migration 3 -> 4 (customer tier columns on `briefs`). The same database holds the outbox and the
 * call alerts, so this builds a real version-3 file by hand, fills it, upgrades it through Room with the
 * production migration and checks that nothing was lost. No destructive fallback is configured, so a bad
 * migration fails here instead of silently wiping the outbox.
 *
 * The version-3 tables below are written out by hand (version 3 never exported a schema file). If Room
 * rejects them, compare with the 3.json that `exportSchema = true` would have produced at version 3.
 */
@RunWith(AndroidJUnit4::class)
class Migration3To4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbName = "migration_3_4_test.db"

    @After
    fun cleanUp() {
        context.deleteDatabase(dbName)
    }

    private fun createVersion3(): Unit {
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `briefs` (`customerId` INTEGER NOT NULL, `displayName` TEXT NOT NULL, `companyName` TEXT, `parentCompany` TEXT, `rating` REAL, `status` TEXT NOT NULL, `balanceDue` REAL NOT NULL, `depositBalance` REAL NOT NULL, `idRetained` INTEGER NOT NULL, `activeItemsJson` TEXT NOT NULL, `invoiceCount` INTEGER NOT NULL, `firstRental` TEXT, `lastRental` TEXT, `lastPaymentJson` TEXT, `lastReviewComment` TEXT, `summaryLine` TEXT NOT NULL, `updatedAt` TEXT NOT NULL, `syncedAt` TEXT NOT NULL, `hasDues` INTEGER NOT NULL, `nicNumber` TEXT, PRIMARY KEY(`customerId`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `brief_phones` (`phoneE164` TEXT NOT NULL, `customerId` INTEGER NOT NULL, PRIMARY KEY(`phoneE164`, `customerId`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_brief_phones_phoneE164` ON `brief_phones` (`phoneE164`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `contact_index` (`phoneE164` TEXT NOT NULL, `displayName` TEXT NOT NULL, `contactKey` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`phoneE164`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `contact_state` (`contactKey` TEXT NOT NULL, `payloadHash` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`contactKey`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `outbox` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `kind` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `nextRetryAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `active_calls` (`id` INTEGER NOT NULL, `clientCallId` TEXT NOT NULL, `rawNumber` TEXT, `phoneE164` TEXT, `direction` TEXT NOT NULL, `startedAtIso` TEXT NOT NULL, `startedAtMs` INTEGER NOT NULL, `answered` INTEGER NOT NULL, `ringingPosted` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("INSERT INTO briefs VALUES (7, 'Test Customer', NULL, NULL, 4.5, 'Active', 1500.0, 0.0, 0, '[]', 2, NULL, NULL, NULL, NULL, 'summary', 'u', 's', 1, NULL)")
                        db.execSQL("INSERT INTO brief_phones VALUES ('+94770000007', 7)")
                        db.execSQL("INSERT INTO outbox (kind, payloadJson, attempts, nextRetryAt, createdAt) VALUES ('call_note', '{}', 2, 0, 1000)")
                        db.execSQL("INSERT INTO active_calls VALUES (1, 'call-1', '0770000007', '+94770000007', 'incoming', '2026-12-17T00:00:00Z', 1, 0, 1)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()
    }

    @Test
    fun upgradeKeepsBriefsOutboxAndActiveCallAndAddsTierColumns() = runBlocking {
        createVersion3()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_3_4)
            .build()
        try {
            val brief = db.briefDao().findBriefByPhone("+94770000007")
            assertNotNull(brief)
            assertEquals("Test Customer", brief!!.displayName)
            assertEquals(1500.0, brief.balanceDue, 0.0)
            assertNull(brief.tierLevel)
            assertNull(brief.tierName)
            assertNull(brief.tierColor)
            assertFalse(brief.tierPinned)

            // The outbox and the call alerts live in the same file and must survive.
            assertEquals(1, db.contactSyncDao().countOutbox())
            assertNotNull(db.activeCallDao().getActiveCall())

            // New columns are writable.
            db.briefDao().upsertBriefs(listOf(brief.copy(tierLevel = 2, tierName = "Regular", tierColor = "success", tierPinned = true)))
            val after = db.briefDao().findBriefByPhone("+94770000007")!!
            assertEquals(2, after.tierLevel)
            assertEquals("Regular", after.tierName)
            assertEquals(true, after.tierPinned)
        } finally {
            db.close()
        }
    }
}
