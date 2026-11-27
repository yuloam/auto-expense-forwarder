package io.openbot.autoexpense.data

import androidx.room.ColumnInfo
import androidx.room.Index
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "dedup_cache")
data class DedupEntry(@PrimaryKey val fingerprint: String, val firstSeenAtEpochMs: Long)

@Entity(tableName = "staged_expenses", indices = [Index(value = ["itemId"], unique = true)])
internal data class StagedExpense(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: String,
    val receivedAt: Long,
    val sourceType: String,
    val sourceLabel: String,
    val sender: String,
    val title: String,
    val direction: String,
    val amountCents: Long?,
    val merchant: String?,
    val paymentMethod: String?,
    val cardLast4: String?,
    val rawText: String,
    val originalLength: Int,
    @ColumnInfo(defaultValue = "0") val localTestOnly: Boolean = false
)

data class StagingStatus(val count: Int, val firstAt: Long?, val lastAt: Long?)

@Entity(tableName = "pending_webhooks")
internal data class PendingWebhook(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val receivedAt: Long,
    val sourceLabel: String,
    val sourceName: String,
    val originalLength: Int,
    val deliveryId: String,
    val payloadBytes: ByteArray,
    val retryStartedAt: Long,
    val status: String = "PENDING",
    val attemptCount: Int = 0,
    val error: String? = null,
    val localTestOnly: Boolean = false,
    @ColumnInfo(defaultValue = "1") val itemCount: Int = 1,
    @ColumnInfo(defaultValue = "0") val nextRetryAt: Long = 0
)

@Entity(tableName = "send_history")
data class HistoryEntry(
    @PrimaryKey val id: Long,
    val receivedAt: Long,
    val sourceLabel: String,
    val sourceName: String,
    val originalLength: Int,
    val status: String,
    val attemptCount: Int,
    val error: String?,
    @ColumnInfo(defaultValue = "1") val itemCount: Int = 1
)

@Entity(tableName = "counters")
data class Counters(
    @PrimaryKey val id: Int = 1,
    val sent: Long = 0,
    val blocked: Long = 0,
    val webhookStatus: String? = null
)

@Dao
internal interface ExpenseDao {
    @Query("SELECT firstSeenAtEpochMs FROM dedup_cache WHERE fingerprint = :fingerprint")
    suspend fun firstSeen(fingerprint: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveFingerprint(entry: DedupEntry)

    @Query("DELETE FROM dedup_cache WHERE firstSeenAtEpochMs < :cutoff")
    suspend fun purgeFingerprints(cutoff: Long)

    @Insert
    suspend fun insertWebhook(item: PendingWebhook): Long

    @Insert
    suspend fun stage(item: StagedExpense): Long

    @Query("SELECT * FROM staged_expenses ORDER BY receivedAt, id")
    suspend fun staged(): List<StagedExpense>

    @Query("SELECT COUNT(*) AS count, MIN(receivedAt) AS firstAt, MAX(receivedAt) AS lastAt FROM staged_expenses")
    fun stagingStatus(): Flow<StagingStatus>

    @Query("DELETE FROM staged_expenses WHERE id IN (:ids)")
    suspend fun deleteStaged(ids: List<Long>)

    @Query("SELECT * FROM pending_webhooks WHERE status = 'PENDING' AND nextRetryAt <= :now ORDER BY id LIMIT 1")
    suspend fun nextWebhook(now: Long): PendingWebhook?

    @Query("SELECT MIN(nextRetryAt) FROM pending_webhooks WHERE status = 'PENDING'")
    suspend fun nextDeliveryAt(): Long?

    @Query("SELECT COALESCE(SUM(itemCount), 0) FROM pending_webhooks")
    fun pendingCount(): Flow<Int>

    @Query("SELECT error FROM pending_webhooks WHERE error IS NOT NULL ORDER BY CASE status WHEN 'FAILED_PAUSED' THEN 0 WHEN 'FAILED_AUTH' THEN 1 WHEN 'FAILED_PERMANENT' THEN 2 ELSE 3 END, id DESC LIMIT 1")
    suspend fun outstandingError(): String?

    @Query("UPDATE pending_webhooks SET status = :status, attemptCount = :attempts, error = :error, nextRetryAt = :nextRetryAt WHERE id = :id")
    suspend fun updateWebhook(id: Long, status: String, attempts: Int, error: String?, nextRetryAt: Long = 0)

    @Query("DELETE FROM pending_webhooks WHERE id = :id")
    suspend fun deleteWebhook(id: Long)

    @Query("DELETE FROM send_history WHERE id = :id")
    suspend fun deleteHistory(id: Long)

    @Query("""
        UPDATE pending_webhooks SET status = 'PENDING', attemptCount = 0, error = NULL, retryStartedAt = :now, nextRetryAt = 0
        WHERE (:id IS NULL OR id = :id)
    """)
    suspend fun retry(id: Long?, now: Long): Int

    @Query("UPDATE send_history SET status = 'PENDING', attemptCount = 0, error = NULL WHERE (:id IS NULL OR id = :id) AND id IN (SELECT id FROM pending_webhooks WHERE status = 'PENDING' AND retryStartedAt = :now)")
    suspend fun updateHistoryForRetry(id: Long?, now: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putHistory(entry: HistoryEntry)

    @Query("SELECT * FROM send_history ORDER BY receivedAt DESC, id DESC LIMIT 200")
    fun history(): Flow<List<HistoryEntry>>

    @Query("DELETE FROM send_history WHERE id NOT IN (SELECT id FROM send_history ORDER BY receivedAt DESC, id DESC LIMIT 200)")
    suspend fun trimHistory()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun ensureCounters(counters: Counters = Counters())

    @Query("SELECT * FROM counters WHERE id = 1")
    fun counters(): Flow<Counters?>

    @Query("UPDATE counters SET blocked = blocked + 1 WHERE id = 1")
    suspend fun countBlocked()

    @Query("UPDATE counters SET sent = sent + :count WHERE id = 1")
    suspend fun countSent(count: Int)

    @Query("UPDATE counters SET webhookStatus = :status WHERE id = 1")
    suspend fun updateWebhookStatus(status: String?)
}

@Database(entities = [DedupEntry::class, PendingWebhook::class, HistoryEntry::class, Counters::class,
    StagedExpense::class], version = 3)
internal abstract class ExpenseDatabase : RoomDatabase() {
    abstract fun expenseDao(): ExpenseDao

    companion object {
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS staged_expenses (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, itemId TEXT NOT NULL,
                        receivedAt INTEGER NOT NULL, sourceType TEXT NOT NULL, sourceLabel TEXT NOT NULL,
                        sender TEXT NOT NULL, title TEXT NOT NULL, direction TEXT NOT NULL,
                        amountCents INTEGER, merchant TEXT, paymentMethod TEXT, cardLast4 TEXT,
                        rawText TEXT NOT NULL, originalLength INTEGER NOT NULL, localTestOnly INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_staged_expenses_itemId ON staged_expenses(itemId)")
                db.execSQL("ALTER TABLE pending_webhooks ADD COLUMN itemCount INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE pending_webhooks ADD COLUMN nextRetryAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE send_history ADD COLUMN itemCount INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.query("PRAGMA secure_delete=ON").use { it.moveToFirst() }
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS pending_webhooks (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, receivedAt INTEGER NOT NULL,
                        sourceLabel TEXT NOT NULL, sourceName TEXT NOT NULL, originalLength INTEGER NOT NULL,
                        deliveryId TEXT NOT NULL, payloadBytes BLOB NOT NULL, retryStartedAt INTEGER NOT NULL,
                        status TEXT NOT NULL, attemptCount INTEGER NOT NULL, error TEXT, localTestOnly INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO sqlite_sequence(name, seq)
                    SELECT 'pending_webhooks', MAX(
                        COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'pending_emails'), 0),
                        COALESCE((SELECT MAX(id) FROM send_history), 0)
                    )
                """.trimIndent())
                db.execSQL("""
                    UPDATE send_history SET status = 'FAILED_PERMANENT', error = 'LEGACY_RETIRED'
                    WHERE id IN (SELECT id FROM pending_emails)
                """.trimIndent())
                db.execSQL("DROP TABLE pending_emails")
                db.execSQL("""
                    CREATE TABLE counters_v2 (
                        id INTEGER NOT NULL, sent INTEGER NOT NULL, blocked INTEGER NOT NULL,
                        webhookStatus TEXT, PRIMARY KEY(id)
                    )
                """.trimIndent())
                db.execSQL("INSERT INTO counters_v2(id, sent, blocked) SELECT id, sent, blocked FROM counters")
                db.execSQL("DROP TABLE counters")
                db.execSQL("ALTER TABLE counters_v2 RENAME TO counters")
            }
        }
    }
}
