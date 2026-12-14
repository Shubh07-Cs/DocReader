package com.example.docreader.data.room

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** A bookmarked page inside a document. */
@Entity(tableName = "page_bookmarks", primaryKeys = ["uri", "page"])
data class PageBookmarkEntity(
    val uri: String,
    val page: Int,
    val createdAt: Long
)

@Dao
interface PageBookmarkDao {
    @Query("SELECT page FROM page_bookmarks WHERE uri = :uri ORDER BY page")
    suspend fun pages(uri: String): List<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun add(entity: PageBookmarkEntity)

    @Query("DELETE FROM page_bookmarks WHERE uri = :uri AND page = :page")
    suspend fun remove(uri: String, page: Int)
}

class PageBookmarkRepository(context: Context) {
    private val dao = AppDatabase.getDatabase(context).pageBookmarkDao()

    suspend fun pages(uri: String): List<Int> = dao.pages(uri)
    suspend fun add(uri: String, page: Int) = dao.add(PageBookmarkEntity(uri, page, System.currentTimeMillis()))
    suspend fun remove(uri: String, page: Int) = dao.remove(uri, page)
}
