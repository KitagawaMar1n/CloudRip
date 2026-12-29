package marin.cloudrip.core.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** 解析历史 / 书签（Room 表 history，主键为链接） */
@Entity(tableName = "history")
data class HistoryEntity(
    @PrimaryKey val url: String,
    val title: String,
    val platform: String,
    val time: Long,
    val bookmarked: Boolean,
)

@Dao
interface HistoryDao {
    @Query("SELECT * FROM history ORDER BY time DESC")
    suspend fun all(): List<HistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(list: List<HistoryEntity>)

    @Query("DELETE FROM history")
    suspend fun clearAll()

    /** 整体替换（保持与旧 JSON 存储一致的「先清后写」语义） */
    @Transaction
    suspend fun replaceAll(list: List<HistoryEntity>) {
        clearAll()
        if (list.isNotEmpty()) upsertAll(list)
    }
}

/** 下载任务（Room 表 download_tasks，headers/segments 以 JSON 字符串保存） */
@Entity(tableName = "download_tasks")
data class DownloadTaskEntity(
    @PrimaryKey val id: String,
    val url: String,
    val fileName: String,
    val totalBytes: Long,
    val supportsRange: Boolean,
    val headersJson: String,
    val status: String,
    val downloaded: Long,
    val segmentsJson: String,
    val error: String?,
    val savedPath: String?,
    val createdAt: Long,
    val groupId: String,
    val groupName: String,
    val hls: Boolean,
    val mergeAudioUrl: String,
    val engineId: String,
    val magnet: Boolean,
    val cleanupFid: String,
)

@Dao
interface DownloadTaskDao {
    @Query("SELECT * FROM download_tasks ORDER BY createdAt ASC")
    suspend fun all(): List<DownloadTaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(list: List<DownloadTaskEntity>)

    @Query("DELETE FROM download_tasks")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(list: List<DownloadTaskEntity>) {
        clearAll()
        if (list.isNotEmpty()) upsertAll(list)
    }
}

@Database(entities = [HistoryEntity::class, DownloadTaskEntity::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao
    abstract fun downloadTaskDao(): DownloadTaskDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /** v1 → v2：新增 download_tasks 表（批45） */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `download_tasks` (" +
                        "`id` TEXT NOT NULL, `url` TEXT NOT NULL, `fileName` TEXT NOT NULL, " +
                        "`totalBytes` INTEGER NOT NULL, `supportsRange` INTEGER NOT NULL, " +
                        "`headersJson` TEXT NOT NULL, `status` TEXT NOT NULL, `downloaded` INTEGER NOT NULL, " +
                        "`segmentsJson` TEXT NOT NULL, `error` TEXT, `savedPath` TEXT, " +
                        "`createdAt` INTEGER NOT NULL, `groupId` TEXT NOT NULL, `groupName` TEXT NOT NULL, " +
                        "`hls` INTEGER NOT NULL, `mergeAudioUrl` TEXT NOT NULL, `engineId` TEXT NOT NULL, " +
                        "`magnet` INTEGER NOT NULL, `cleanupFid` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "cloudrip.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
