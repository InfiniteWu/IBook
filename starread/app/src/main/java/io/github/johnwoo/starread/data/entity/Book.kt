package io.github.johnwoo.starread.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 书籍。URI 为 SAF document URI;授权可能被系统回收,[uriValid] 懒校验更新。
 * 进度双写:lastCharOffset(精确恢复)+ progressPercent(展示)。
 */
@Entity(
    tableName = "books",
    indices = [Index(value = ["uri"], unique = true)],
)
data class Book(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uri: String,
    val title: String,
    /** txt / epub… */
    val format: String,
    val addedAt: Long = System.currentTimeMillis(),
    val lastReadAt: Long? = null,
    val lastCharOffset: Long = 0,
    val progressPercent: Float = 0f,
    val uriValid: Boolean = true,
    /** 导入时的智能排版快照:坐标系一经建立不再受全局开关影响(见 Migration 5→6)。 */
    val smartFormat: Boolean = true,
    /** 封面图本地路径(filesDir/covers/<id>.jpg,EPUB 提取);null = 无封面。 */
    val coverPath: String? = null,
)