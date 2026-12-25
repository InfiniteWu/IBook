package io.github.johnwoo.starread.pagination

/**
 * 章节分页模式选择器(ChapterMode / WindowMode 双模架构)。
 *
 * 判据(v2.1):
 * - 目录存在且当前章长度在阈值内 → ChapterMode(章界驱动)
 * - 目录缺失/为空,或单章超长 → WindowMode(固定窗口驱动)
 * 阈值走构造注入,便于测试。
 */
enum class PagingMode { CHAPTER, WINDOW }

data class ChapterBoundary(val charOffset: Long, val title: String)

object PagingModeSelector {

    /** 单章字符数超过该值即认为"伪一章",切 WindowMode。默认 50 万字符。 */
    const val DEFAULT_OVERLONG_THRESHOLD = 500_000

    fun select(
        tocEntryCount: Int,
        currentChapterLength: Long,
        overlongThreshold: Int = DEFAULT_OVERLONG_THRESHOLD,
    ): PagingMode {
        if (tocEntryCount <= 0) return PagingMode.WINDOW
        return if (currentChapterLength > overlongThreshold) PagingMode.WINDOW else PagingMode.CHAPTER
    }
}