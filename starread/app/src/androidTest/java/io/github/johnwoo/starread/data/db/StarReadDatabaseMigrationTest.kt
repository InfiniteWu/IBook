package io.github.johnwoo.starread.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 历史版本升级链 1→2→3→4→5→6 的数据保真、外键级联与唯一约束回归。
 *
 * 直接以真实 Android SQLite 打开旧版建表并执行各 Migration.migrate(),
 * 不依赖 room-testing 的 schema JSON 反序列化(避开 AGP9 Kotlin 2.4 与
 * kotlinx-serialization 1.7/1.8 的二进制不兼容)。
 */
@RunWith(AndroidJUnit4::class)
class StarReadDatabaseMigrationTest {

    private val allMigrations = listOf(
        StarReadDatabase.MIGRATION_1_2,
        StarReadDatabase.MIGRATION_2_3,
        StarReadDatabase.MIGRATION_3_4,
        StarReadDatabase.MIGRATION_4_5,
        StarReadDatabase.MIGRATION_5_6,
    )

    private fun openAtVersion(version: Int, create: (SupportSQLiteDatabase) -> Unit): SupportSQLiteDatabase {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(DB_NAME)
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(DB_NAME)
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) = create(db)
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    private fun migrateFrom(db: SupportSQLiteDatabase, fromVersion: Int) {
        allMigrations.filter { it.endVersion > fromVersion }.forEach { it.migrate(db) }
    }

    private fun createV1(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE books (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, uri TEXT NOT NULL, title TEXT NOT NULL, " +
                "format TEXT NOT NULL, addedAt INTEGER NOT NULL, lastReadAt INTEGER, " +
                "lastCharOffset INTEGER NOT NULL, progressPercent REAL NOT NULL, uriValid INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE bookmarks (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, bookId INTEGER NOT NULL, " +
                "charOffset INTEGER NOT NULL, percent REAL NOT NULL, label TEXT, createdAt INTEGER NOT NULL, " +
                "FOREIGN KEY(bookId) REFERENCES books(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
        db.execSQL(
            "CREATE TABLE toc_entries (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, bookId INTEGER NOT NULL, title TEXT NOT NULL, " +
                "charOffset INTEGER NOT NULL, ord INTEGER NOT NULL, " +
                "FOREIGN KEY(bookId) REFERENCES books(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
        db.execSQL("CREATE UNIQUE INDEX index_books_uri ON books (uri)")
        db.execSQL(
            "INSERT INTO books (id, uri, title, format, addedAt, lastReadAt, lastCharOffset, progressPercent, uriValid) " +
                "VALUES (1, 'content://book/a.txt', 'A', 'txt', 1000, 2000, 345, 0.25, 1)",
        )
        db.execSQL("INSERT INTO bookmarks (bookId, charOffset, percent, label, createdAt) VALUES (1, 120, 0.1, 'b1', 1500)")
        db.execSQL("INSERT INTO toc_entries (bookId, title, charOffset, ord) VALUES (1, '第一章', 0, 0)")
    }

    private fun createV3OrV4(db: SupportSQLiteDatabase, v4: Boolean) {
        createV1(db)
        db.execSQL("ALTER TABLE books ADD COLUMN coverPath TEXT")
        db.execSQL("ALTER TABLE toc_entries ADD COLUMN level INTEGER NOT NULL DEFAULT 0")
        if (v4) {
            // v4 曾短暂引入按日统计表,v5 推翻
            db.execSQL(
                "CREATE TABLE reading_logs (bookId INTEGER NOT NULL, day INTEGER NOT NULL, seconds INTEGER NOT NULL, " +
                    "PRIMARY KEY(bookId, day), FOREIGN KEY(bookId) REFERENCES books(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            )
        }
        db.execSQL("UPDATE books SET coverPath='/covers/1.jpg' WHERE id=1")
        db.execSQL("UPDATE toc_entries SET level=2 WHERE bookId=1")
    }

    @Test
    fun migrate1To6PreservesCoreData() {
        val db = openAtVersion(1) { createV1(it) }
        try {
            migrateFrom(db, 1)
            db.query("SELECT title, format, lastCharOffset, progressPercent, coverPath, smartFormat FROM books WHERE id=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals("A", it.getString(0))
                assertEquals("txt", it.getString(1))
                assertEquals(345L, it.getLong(2))
                assertEquals(0.25f, it.getFloat(3))
                assertEquals(true, it.isNull(4)) // v1→v2 新增 coverPath
                assertEquals(1, it.getInt(5))     // v5→v6 新增 smartFormat 默认 1
            }
            db.query("SELECT title, charOffset, ord, level FROM toc_entries WHERE bookId=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals("第一章", it.getString(0))
                assertEquals(0, it.getInt(3)) // v2→v3 新增 level 默认 0
            }
            db.query("SELECT label, charOffset FROM bookmarks WHERE bookId=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals("b1", it.getString(0))
                assertEquals(120L, it.getLong(1))
            }
            assertEquals(0, countRows(db, "sqlite_master", "type='table' AND name='reading_logs'"))
            assertConstraints(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate3To6KeepsLevelCoverAndBookmarks() {
        val db = openAtVersion(3) { createV3OrV4(it, v4 = false) }
        try {
            migrateFrom(db, 3)
            db.query("SELECT coverPath, smartFormat FROM books WHERE id=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals("/covers/1.jpg", it.getString(0))
                assertEquals(1, it.getInt(1))
            }
            db.query("SELECT level FROM toc_entries WHERE bookId=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
            assertConstraints(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrate4To6DropsReadingLogsAndAddsSmartFormat() {
        val db = openAtVersion(4) { createV3OrV4(it, v4 = true) }
        try {
            assertEquals(1, countRows(db, "sqlite_master", "type='table' AND name='reading_logs'"))
            migrateFrom(db, 4)
            assertEquals(0, countRows(db, "sqlite_master", "type='table' AND name='reading_logs'"))
            db.query("SELECT lastCharOffset, smartFormat FROM books WHERE id=1").use {
                assertEquals(true, it.moveToFirst())
                assertEquals(345L, it.getLong(0))
                assertEquals(1, it.getInt(1))
            }
            assertConstraints(db)
        } finally {
            db.close()
        }
    }

    /** 验证迁移后 books.uri 唯一约束与子表 FK CASCADE 生效。 */
    private fun assertConstraints(db: SupportSQLiteDatabase) {
        db.execSQL("PRAGMA foreign_keys=ON")
        val dupRejected = runCatching {
            db.execSQL(
                "INSERT INTO books (uri, title, format, addedAt, lastCharOffset, progressPercent, uriValid, smartFormat) " +
                    "VALUES ('content://book/a.txt', 'dup', 'txt', 1000, 0, 0, 1, 1)",
            )
        }.isFailure
        assertEquals(true, dupRejected)
        db.execSQL("DELETE FROM books WHERE id=1")
        assertEquals(0, countRows(db, "toc_entries", "bookId=1"))
        assertEquals(0, countRows(db, "bookmarks", "bookId=1"))
    }

    private fun countRows(db: SupportSQLiteDatabase, table: String, where: String): Int =
        db.query("SELECT COUNT(*) FROM $table WHERE $where").use {
            it.moveToFirst()
            it.getInt(0)
        }

    private companion object {
        const val DB_NAME = "migration_test.db"
    }
}
