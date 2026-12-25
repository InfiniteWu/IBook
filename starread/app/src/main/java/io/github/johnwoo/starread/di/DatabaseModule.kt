package io.github.johnwoo.starread.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.johnwoo.starread.data.db.BookDao
import io.github.johnwoo.starread.data.db.BookmarkDao
import io.github.johnwoo.starread.data.db.StarReadDatabase
import io.github.johnwoo.starread.data.db.TocDao
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): StarReadDatabase =
        Room.databaseBuilder(context, StarReadDatabase::class.java, "starread.db")
            .addMigrations(
                StarReadDatabase.MIGRATION_1_2,
                StarReadDatabase.MIGRATION_2_3,
                StarReadDatabase.MIGRATION_3_4,
                StarReadDatabase.MIGRATION_4_5,
                StarReadDatabase.MIGRATION_5_6,
            )
            .addCallback(
                object : androidx.room.RoomDatabase.Callback() {
                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        // 实体声明了 CASCADE,但 SQLite 外键约束需显式开启
                        db.execSQL("PRAGMA foreign_keys=ON")
                    }
                },
            )
            .build()

    @Provides
    fun provideBookDao(db: StarReadDatabase): BookDao = db.bookDao()

    @Provides
    fun provideTocDao(db: StarReadDatabase): TocDao = db.tocDao()

    @Provides
    fun provideBookmarkDao(db: StarReadDatabase): BookmarkDao = db.bookmarkDao()
}