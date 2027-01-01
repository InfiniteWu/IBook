package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.data.entity.TocEntry

/**
 * 章节位置(含无目录合成「正文开头」)。纯数据,定位解算与 UI 共用。
 *
 * [synthesized] = true 表示无目录时合成的虚拟章(标题非真实文本内容),
 * 内容层据此跳过「章标题块」升级。
 */
data class ChapterPos(val title: String, val start: Long, val level: Int = 0, val synthesized: Boolean = false)

/**
 * DB 目录 → 阅读章节列表。
 *
 * 无目录时合成「正文开头」(0 起);有目录时首章起点归零,把前置题名/版权页并入首章,
 * 避免出现只有一页的「正文开头」短章(2026-12-28 真机事故)。
 * 跨章翻页由 ReaderViewModel 的前后哨兵页协调按需加载相邻章,不预计算其他章页数。
 */
internal fun buildReaderChapters(entries: List<TocEntry>): List<ChapterPos> = buildList {
    if (entries.isEmpty()) {
        add(ChapterPos("正文开头", 0, synthesized = true))
        return@buildList
    }
    entries.forEachIndexed { i, e ->
        add(ChapterPos(e.title, if (i == 0) 0L else e.charOffset, e.level))
    }
}

/**
 * 阅读定位解算:章节 / 页 / 字符偏移 / 百分比之间的换算。
 *
 * 纯 JVM 类(无 Android 依赖),单测直接覆盖边界;
 * [ReaderViewModel] 只做状态胶水,不再手算偏移。
 *
 * 坐标系约定与 TextLoader 一致:全链路以归一化后的全局字符偏移为准。
 */
class ReaderPositioning(
    val chapters: List<ChapterPos>,
    val textLength: Int,
) {

    /**
     * 偏移 → 所在章:取 start ≤ offset 中 **start 最大** 的条目;
     * 平偏移(EPUB 章节级 nav 常见:「第二章」与「2.1 回到第二章开头」同文件)
     * 取**先出现**者——若取最后一条,相邻章导航会在两条目间死循环
     * (第二章→上一章→又解析回同一条)。
     */
    fun chapterIndexFor(offset: Int): Int {
        if (chapters.isEmpty()) return 0
        var best = -1
        for (i in chapters.indices) {
            val s = chapters[i].start
            if (s > offset) break // chapters 按 start 升序
            if (best == -1 || s > chapters[best].start) best = i
        }
        return if (best == -1) 0 else best
    }

    fun chapterStart(index: Int): Long = chapters.getOrNull(index)?.start ?: 0L

    /**
     * 章末(不含):下一个**严格更大**的 start,或全文长度;不早于本章起点。
     * 跳过平偏移条目(章节级 nav 的「第二章/2.1 同文件」),否则重复偏移会把
     * 本章区间压成 0,平偏移区间的文字变成没人认领的孤儿。
     */
    fun chapterEnd(index: Int): Int {
        val myStart = chapterStart(index)
        val next = chapters.firstOrNull { it.start > myStart }?.start ?: textLength.toLong()
        return maxOf(myStart.toInt(), next.toInt())
    }
}