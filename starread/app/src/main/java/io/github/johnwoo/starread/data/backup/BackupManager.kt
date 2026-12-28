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

    /** 在单个数据库事务内取一致快照,避免备份期间阅读进度/目录变化导致跨时间点数据。 */
    suspend fun export(): String = database.withTransaction {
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
        JSONObject().put("version", 1).put("books", books).toString(2)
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
 * 条目数量、格式、字段长度与范围均校验/钳制;ord 由数组顺序规范化,杜绝重复。
 */
internal fun parseBackup(json: String): List<RestoredBook> {
    val root = JSONObject(json)
    require(root.optInt("version") == 1) { "备份版本不受支持" }
    val books = root.optJSONArray("books") ?: JSONArray()
    require(books.length() <= MAX_BACKUP_BOOKS) { "备份书籍数量超过上限 $MAX_BACKUP_BOOKS" }
    val now = System.currentTimeMillis()
    return (0 until books.length()).map { i ->
        val o = books.getJSONObject(i)
        val format = o.optString("format", "txt").lowercase().ifBlank { "txt" }
        require(format in setOf("txt", "epub")) { "备份包含不支持的格式: $format" }
        val tocArr = o.optJSONArray("toc") ?: JSONArray()
        val bmArr = o.optJSONArray("bookmarks") ?: JSONArray()
        require(tocArr.length() <= MAX_TOC_PER_BOOK) { "目录条目数量超过上限 $MAX_TOC_PER_BOOK" }
        require(bmArr.length() <= MAX_BOOKMARKS_PER_BOOK) { "书签数量超过上限 $MAX_BOOKMARKS_PER_BOOK" }
        RestoredBook(
            title = o.optString("title").ifBlank { "未命名" }.take(MAX_TEXT_FIELD),
            format = format,
            addedAt = o.optLong("addedAt", now).coerceAtMost(now),
            lastReadAt = o.optLong("lastReadAt", 0L).takeIf { it > 0 }?.coerceAtMost(now),
            // 全链路字符偏移为 Int,钳制防恢复后 toInt() 溢出
            lastCharOffset = o.optLong("lastCharOffset", 0L)
                .coerceIn(0L, Int.MAX_VALUE.toLong()),
            progressPercent = o.optDouble("percent", 0.0).toFloat().coerceIn(0f, 1f),
            toc = (0 until tocArr.length()).map { k ->
                val t = tocArr.getJSONObject(k)
                RestoredToc(
                    title = t.optString("title").take(MAX_TEXT_FIELD),
                    charOffset = t.optLong("charOffset", 0L).coerceIn(0L, Int.MAX_VALUE.toLong()),
                    ord = k, // 规范化为连续序号,避免重复 ord
                    level = t.optInt("level", 0).coerceIn(0, MAX_TOC_LEVEL),
                )
            },
            bookmarks = (0 until bmArr.length()).map { k ->
                val m = bmArr.getJSONObject(k)
                RestoredBookmark(
                    charOffset = m.optLong("charOffset", 0L).coerceIn(0L, Int.MAX_VALUE.toLong()),
                    percent = m.optDouble("percent", 0.0).toFloat().coerceIn(0f, 1f),
                    label = m.optString("label").ifBlank { null }?.take(MAX_TEXT_FIELD),
                )
            },
        )
    }
}

private const val MAX_BACKUP_BOOKS = 2_000
private const val MAX_TOC_PER_BOOK = 10_000
private const val MAX_BOOKMARKS_PER_BOOK = 5_000
private const val MAX_TOC_LEVEL = 16
private const val MAX_TEXT_FIELD = 300