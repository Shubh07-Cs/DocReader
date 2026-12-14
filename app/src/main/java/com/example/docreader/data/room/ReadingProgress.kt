package com.example.docreader.data.room

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@Entity(tableName = "reading_progress")
data class ReadingProgressEntity(
    @PrimaryKey val uri: String,
    val page: Int,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "0") val total: Int = 0
)

@Dao
interface ReadingProgressDao {
    @Query("SELECT * FROM reading_progress WHERE uri = :uri LIMIT 1")
    suspend fun get(uri: String): ReadingProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReadingProgressEntity)

    @Query("SELECT * FROM reading_progress ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<ReadingProgressEntity>
}

/** Remembers the last page read in each document. */
class ReadingProgressRepository(context: Context) {
    private val dao = AppDatabase.getDatabase(context).readingProgressDao()

    suspend fun lastPage(uri: String): Int = dao.get(uri)?.page ?: 0

    /** Saves in the background; safe to call while a screen is closing. [total] < 0 keeps the known page count. */
    fun save(uri: String, page: Int, total: Int = -1) {
        scope.launch {
            val old = dao.get(uri)
            dao.upsert(ReadingProgressEntity(uri, page, System.currentTimeMillis(), if (total >= 0) total else old?.total ?: 0))
        }
    }

    /** Marks a document as just opened (for Recent and Continue reading), keeping its page. */
    fun touch(uri: String) {
        scope.launch {
            val old = dao.get(uri)
            dao.upsert(ReadingProgressEntity(uri, old?.page ?: 0, System.currentTimeMillis(), old?.total ?: 0))
        }
    }

    suspend fun recent(limit: Int = 200): List<ReadingProgressEntity> = dao.recent(limit)

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
