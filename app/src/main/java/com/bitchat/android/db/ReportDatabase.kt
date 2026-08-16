package com.bitchat.android.db

import android.content.Context
import androidx.room.*

@Entity(tableName = "report_queue")
data class ReportQueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "offender_ble_pubkey") val offenderBlePubkey: String,
    @ColumnInfo(name = "encrypted_payload") val encryptedPayload: String,
    @ColumnInfo(name = "ed25519_signature") val ed25519Signature: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "status") val status: String = "PENDING"
)

@Dao
interface ReportDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReport(report: ReportQueueEntity): Long

    @Query("SELECT * FROM report_queue WHERE status = 'PENDING'")
    suspend fun getPendingReports(): List<ReportQueueEntity>

    @Query("UPDATE report_queue SET status = 'SUBMITTED' WHERE id = :id")
    suspend fun markAsSubmitted(id: Long)

    @Query("DELETE FROM report_queue WHERE status = 'SUBMITTED'")
    suspend fun clearSubmittedReports()
}

@Database(entities = [ReportQueueEntity::class], version = 1, exportSchema = false)
abstract class ReportDatabase : RoomDatabase() {
    abstract fun reportDao(): ReportDao

    companion object {
        @Volatile
        private var INSTANCE: ReportDatabase? = null

        fun getInstance(context: Context): ReportDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    ReportDatabase::class.java,
                    "bitchat_reports.db"
                ).build()
                INSTANCE = instance
                instance
            }
        }
    }
}
