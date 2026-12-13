package com.example.docreader.data.room

import android.content.Context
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
    val updatedAt: Long
)

@Dao
interface ReadingProgressDao {
    @Query("SELECT * FROM reading_progress WHERE uri = :uri LIMIT 1")
    suspend fun get(uri: String): ReadingProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReadingProgressEntity)
}

/** Remembers the last page read in each document. */
class ReadingProgressRepository(context: Context) {
    private val dao = AppDatabase.getDatabase(context).readingProgressDao()

    suspend fun lastPage(uri: String): Int = dao.get(uri)?.page ?: 0

    /** Saves in the background; safe to call while a screen is closing. */
    fun save(uri: String, page: Int) {
        scope.launch { dao.upsert(ReadingProgressEntity(uri, page, System.currentTimeMillis())) }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
