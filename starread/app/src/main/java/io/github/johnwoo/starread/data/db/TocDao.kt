package io.github.johnwoo.starread.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import io.github.johnwoo.starread.data.entity.TocEntry
import kotlinx.coroutines.flow.Flow

@Dao
interface TocDao {

    @Query("SELECT * FROM toc_entries WHERE bookId = :bookId ORDER BY ord")
    fun observeForBook(bookId: Long): Flow<List<TocEntry>>

    @Query("SELECT * FROM toc_entries WHERE bookId = :bookId ORDER BY ord")
    suspend fun getForBook(bookId: Long): List<TocEntry>

    @Insert
    suspend fun insertAll(entries: List<TocEntry>)

    @Query("DELETE FROM toc_entries WHERE bookId = :bookId")
    suspend fun clearForBook(bookId: Long)
}