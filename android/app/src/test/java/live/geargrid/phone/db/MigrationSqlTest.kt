package live.geargrid.phone.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Plain JVM guard for the Room 3 -> 4 upgrade (the instrumented Migration3To4Test needs a device).
 * The outbox and the call alerts share this database, so the upgrade may only ADD columns, and the
 * database builder must never fall back to wiping data.
 */
class MigrationSqlTest {
    private val source = File("src/main/java/live/geargrid/phone/db/AppDatabase.kt").readText()

    @Test
    fun migrationOnlyAddsTierColumnsToBriefs() {
        val sql = AppDatabase.MIGRATION_3_4_SQL
        assertEquals(4, sql.size)
        for (statement in sql) {
            assertTrue(statement, statement.startsWith("ALTER TABLE `briefs` ADD COLUMN `tier"))
            assertFalse(statement, Regex("DROP|DELETE|CREATE TABLE|RENAME", RegexOption.IGNORE_CASE).containsMatchIn(statement))
        }
        assertTrue(sql.any { it.contains("`tierLevel` INTEGER") })
        assertTrue(sql.any { it.contains("`tierName` TEXT") })
        assertTrue(sql.any { it.contains("`tierColor` TEXT") })
        // Boolean columns must be NOT NULL with a default so old rows are valid.
        assertTrue(sql.any { it.contains("`tierPinned` INTEGER NOT NULL DEFAULT 0") })
    }

    @Test
    fun databaseVersionIsFiveAndThereIsNoDestructiveFallback() {
        assertTrue(source.contains("version = 5"))
        assertTrue(source.contains(".addMigrations(MIGRATION_3_4, MIGRATION_4_5)"))
        assertFalse(source.contains("fallbackToDestructiveMigration"))
    }

    @Test
    fun migration4To5OnlyCreatesOutboundJobsTableAndIndex() {
        val sql = AppDatabase.MIGRATION_4_5_SQL
        assertEquals(2, sql.size)
        assertTrue(sql[0].contains("CREATE TABLE IF NOT EXISTS `outbound_jobs`"))
        assertTrue(sql[0].contains("`messageId` INTEGER NOT NULL"))
        assertTrue(sql[0].contains("`state` TEXT NOT NULL"))
        assertTrue(sql[1].contains("CREATE INDEX IF NOT EXISTS `index_outbound_jobs_channel_state`"))
        for (statement in sql) {
            assertFalse(statement, Regex("DROP|DELETE|RENAME", RegexOption.IGNORE_CASE).containsMatchIn(statement))
        }
    }

    @Test
    fun migrationHasNoRoomAnnotationDefaultsThatWouldDiffer() {
        // Room validates the migrated schema against the entity: the entity must declare tierPinned without
        // a @ColumnInfo default (Kotlin default only), and the SQL above supplies DEFAULT 0 for existing rows.
        assertTrue(source.contains("val tierPinned: Boolean = false"))
    }
}
