package io.github.johnwoo.starread.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import io.github.johnwoo.starread.data.entity.Book
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {

    /** 最近阅读优先(默认)。 */
    @Query("SELECT * FROM books ORDER BY lastReadAt IS NULL, lastReadAt DESC, addedAt DESC")
    fun observeAll(): Flow<List<Book>>

    /** 按添加时间。 */
    @Query("SELECT * FROM books ORDER BY addedAt DESC")
    fun observeByAdded(): Flow<List<Book>>

    /** 按书名。 */
    @Query("SELECT * FROM books ORDER BY title COLLATE NOCASE ASC")
    fun observeByTitle(): Flow<List<Book>>

    @Query("UPDATE books SET title = :title WHERE id = :id")
    suspend fun rename(id: Long, title: String)

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun getById(id: Long): Book?

    @Query("SELECT * FROM books WHERE uri = :uri LIMIT 1")
    suspend fun getByUri(uri: String): Book?

    @Query("SELECT * FROM books WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<Book>

    @Query("SELECT * FROM books")
    suspend fun getAll(): List<Book>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(book: Book): Long

    @Update
    suspend fun update(book: Book)

    @Query("DELETE FROM books WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM books WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    /** 阅读进度双写:字符偏移 + 百分比。 */
    @Query(
        """UPDATE books
           SET lastCharOffset = :charOffset, progressPercent = :percent, lastReadAt = :ts
           WHERE id = :id""",
    )
    suspend fun updateProgress(id: Long, charOffset: Long, percent: Float, ts: Long = System.currentTimeMillis())

    @Query("UPDATE books SET uri = :uri, uriValid = :valid WHERE id = :id")
    suspend fun reauthorize(id: Long, uri: String, valid: Boolean = true)

    @Query("UPDATE books SET coverPath = :path WHERE id = :id")
    suspend fun setCover(id: Long, path: String)

    /** uri 有 UNIQUE 约束(导入去重靠它):重授权前查是否有其他书目占用同一 uri。 */
    @Query("SELECT COUNT(*) FROM books WHERE uri = :uri AND id != :id")
    suspend fun countByUriExcluding(uri: String, id: Long): Int

    @Query("UPDATE books SET uriValid = :valid WHERE id = :id")
    suspend fun setUriValid(id: Long, valid: Boolean)

    /** 重授权合并:把旧书的书签/目录整体迁移到目标书(由 FK CASCADE 清理旧书余项)。 */
    @Query("UPDATE bookmarks SET bookId = :toId WHERE bookId = :fromId")
    suspend fun moveBookmarks(fromId: Long, toId: Long)

    @Query("UPDATE toc_entries SET bookId = :toId WHERE bookId = :fromId")
    suspend fun moveToc(fromId: Long, toId: Long)

    @Query("UPDATE books SET smartFormat = :enabled WHERE id = :id")
    suspend fun setSmartFormat(id: Long, enabled: Boolean)
}