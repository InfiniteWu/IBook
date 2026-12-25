package io.github.johnwoo.starread.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** 目录条目:智能分章生成或手动增改,SSOT 在数据库。 */
@Entity(
    tableName = "toc_entries",
    foreignKeys = [
        ForeignKey(
            entity = Book::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("bookId")],
)
data class TocEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val title: String,
    /** 解码后字符偏移(与分页/字号解耦,见 TOC 算法契约)。 */
    val charOffset: Long,
    /** 展示顺序;手动编辑后可重排。 */
    val ord: Int,
    /** 目录层级(0=顶层);EPUB 嵌套目录保留,TXT 智能分章恒为 0。 */
    val level: Int = 0,
)