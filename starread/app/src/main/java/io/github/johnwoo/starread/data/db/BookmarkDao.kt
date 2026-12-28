package io.github.johnwoo.starread.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import io.github.johnwoo.starread.data.entity.Bookmark
import kotlinx.coroutines.flow.Flow

@Dao
interface BookmarkDao {

    @Query("SELECT * FROM bookmarks WHERE bookId = :bookId ORDER BY charOffset")
    fun observeForBook(bookId: Long): Flow<List<Bookmark>>

    @Query("SELECT * FROM bookmarks WHERE bookId = :bookId ORDER BY charOffset")
    suspend fun getForBook(bookId: Long): List<Bookmark>

    @Query("SELECT COUNT(*) FROM bookmarks WHERE bookId = :bookId")
    suspend fun countForBook(bookId: Long): Int

    @Insert
    suspend fun insert(bookmark: Bookmark): Long

    @Insert
    suspend fun insertAll(entries: List<Bookmark>)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("UPDATE bookmarks SET charOffset = :charOffset, percent = :percent WHERE id = :id")
    suspend fun updateOffset(id: Long, charOffset: Long, percent: Float)
}