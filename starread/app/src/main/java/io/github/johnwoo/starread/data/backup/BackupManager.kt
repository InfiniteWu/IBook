package io.github.johnwoo.starread.data.backup

import androidx.room.withTransaction
import io.github.johnwoo.starread.data.db.BookDao
import io.github.johnwoo.starread.data.db.BookmarkDao
import io.github.johnwoo.starread.data.db.StarReadDatabase
import io.github.johnwoo.starread.data.db.TocDao
import io.github.johnwoo.starread.data.entity.Book
import io.github.johnwoo.starread.data.entity.Bookmark
import io.github.johnwoo.starread.data.entity.TocEntry
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 备份 JSON → 待插入行(与 DAO 解耦,便于纯 JVM 单测)。 */
internal data class RestoredToc(val title: String, val charOffset: Long, val ord: Int, val level: Int)

internal data class RestoredBookmark(val charOffset: Long, val percent: Float, val label: String?)

internal data class RestoredBook(
    val title: String,
    val format: String,
    val addedAt: Long,
    val lastReadAt: Long?,
    val lastCharOffset: Long,
    val progressPercent: Float,
    val toc: List<RestoredToc>,
    val bookmarks: List<RestoredBookmark>,
)

/**
 * 书架备份(DEVELOPMENT_PLAN M4):只含元数据(书名/格式/进度/目录/书签),
 * 不含 SAF URI —— URI 授权绑设备/用户,恢复后必然失效。
 * 恢复条目以 pending://<uuid> 占位并标记 uriValid=false,引导用户重新授权文件。
 */
@Singleton
class BackupManager @Inject constructor(
    private val bookDao: BookDao,
    private val tocDao: TocDao,
    private val bookmarkDao: BookmarkDao,
    private val database: StarReadDatabase,
) {

    suspend fun export(): String {
        val books = JSONArray()
        bookDao.getAll().forEach { b ->
            val o = JSONObject()
                .put("title", b.title)
                .put("format", b.format)
                .put("addedAt", b.addedAt)
                .put("lastCharOffset", b.lastCharOffset)
                .put("percent", b.progressPercent)
            if (b.lastReadAt != null) o.put("lastReadAt", b.lastReadAt)
            val toc = JSONArray()
            tocDao.getForBook(b.id).forEach { e ->
                toc.put(JSONObject().put("title", e.title).put("charOffset", e.charOffset).put("ord", e.ord).put("level", e.level))
            }
            o.put("toc", toc)
            val bms = JSONArray()
            bookmarkDao.getForBook(b.id).forEach { m ->
                bms.put(
                    JSONObject()
                        .put("charOffset", m.charOffset)
                        .put("percent", m.percent)
                        .put("label", m.label ?: ""),
                )
            }
            o.put("bookmarks", bms)
            books.put(o)
        }
        return JSONObject().put("version", 1).put("books", books).toString(2)
    }

    /** 返回恢复的书籍数。整包导入包在一个事务里:要么全部入库,要么全部不留。 */
    suspend fun import(json: String): Int {
        val booksData = parseBackup(json) // 解析在事务外(CPU 活不占写锁)
        return database.withTransaction {
            var restored = 0
            for (b in booksData) {
                val bookId = bookDao.insert(
                    Book(
                        uri = "pending://${UUID.randomUUID()}",
                        title = b.title,
                        format = b.format,
                        addedAt = b.addedAt,
                        lastReadAt = b.lastReadAt,
                        lastCharOffset = b.lastCharOffset,
                        progressPercent = b.progressPercent,
                        uriValid = false,
                    ),
                )
                if (bookId <= 0) continue
                if (b.toc.isNotEmpty()) {
                    tocDao.insertAll(
                        b.toc.map { t ->
                            TocEntry(
                                bookId = bookId,
                                title = t.title,
                                charOffset = t.charOffset,
                                ord = t.ord,
                                level = t.level,
                            )
                        },
                    )
                }
                if (b.bookmarks.isNotEmpty()) {
                    bookmarkDao.insertAll(
                        b.bookmarks.map { m ->
                            Bookmark(
                                bookId = bookId,
                                charOffset = m.charOffset,
                                percent = m.percent,
                                label = m.label,
                            )
                        },
                    )
                }
                restored++
            }
            restored
        }
    }
}

/**
 * 备份 JSON → 结构化数据(纯函数,无 DB 依赖)。
 * 数值字段全部钳制:偏移/进度是非法即无意义,时间戳未来值按当前时间处理。
 */
internal fun parseBackup(json: String): List<RestoredBook> {
    val root = JSONObject(json)
    require(root.optInt("version") == 1) { "备份版本不受支持" }
    val books = root.optJSONArray("books") ?: JSONArray()
    val now = System.currentTimeMillis()
    return (0 until books.length()).map { i ->
        val o = books.getJSONObject(i)
        val tocArr = o.optJSONArray("toc") ?: JSONArray()
        val bmArr = o.optJSONArray("bookmarks") ?: JSONArray()
        RestoredBook(
            title = o.optString("title").ifBlank { "未命名" },
            format = o.optString("format", "txt").ifBlank { "txt" },
            addedAt = o.optLong("addedAt", now).coerceAtMost(now),
            lastReadAt = o.optLong("lastReadAt", 0L).takeIf { it > 0 }?.coerceAtMost(now),
            lastCharOffset = o.optLong("lastCharOffset", 0L).coerceAtLeast(0L),
            progressPercent = o.optDouble("percent", 0.0).toFloat().coerceIn(0f, 1f),
            toc = (0 until tocArr.length()).map { k ->
                val t = tocArr.getJSONObject(k)
                RestoredToc(
                    title = t.optString("title"),
                    charOffset = t.optLong("charOffset", 0L).coerceAtLeast(0L),
                    ord = t.optInt("ord", k),
                    level = t.optInt("level", 0).coerceAtLeast(0),
                )
            },
            bookmarks = (0 until bmArr.length()).map { k ->
                val m = bmArr.getJSONObject(k)
                RestoredBookmark(
                    charOffset = m.optLong("charOffset", 0L).coerceAtLeast(0L),
                    percent = m.optDouble("percent", 0.0).toFloat().coerceIn(0f, 1f),
                    label = m.optString("label").ifBlank { null },
                )
            },
        )
    }
}