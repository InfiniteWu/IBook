package io.github.johnwoo.starread.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.johnwoo.starread.data.entity.Book
import io.github.johnwoo.starread.data.entity.Bookmark
import io.github.johnwoo.starread.data.entity.TocEntry

@Database(
    entities = [Book::class, Bookmark::class, TocEntry::class],
    version = 6,
    exportSchema = true,
)
abstract class StarReadDatabase : RoomDatabase() {
    abstract fun bookDao(): BookDao
    abstract fun tocDao(): TocDao
    abstract fun bookmarkDao(): BookmarkDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE books ADD COLUMN coverPath TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE toc_entries ADD COLUMN level INTEGER NOT NULL DEFAULT 0")
            }
        }

        // v4 曾短暂引入按日阅读统计表;v5 推翻,改为单次阅读时长(仅内存,不落库)
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS reading_logs (" +
                        "bookId INTEGER NOT NULL, day INTEGER NOT NULL, seconds INTEGER NOT NULL, " +
                        "PRIMARY KEY(bookId, day), " +
                        "FOREIGN KEY(bookId) REFERENCES books(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_reading_logs_bookId ON reading_logs (bookId)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS reading_logs")
            }
        }

        // v6:书籍记录导入时的智能排版快照。全局开关切换不再改变旧书坐标系
        // (旧行为:阅读器实时读全局设置 → 切换后所有旧书偏移错位)。
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE books ADD COLUMN smartFormat INTEGER NOT NULL DEFAULT 1",
                )
            }
        }
    }
}
