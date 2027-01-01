package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.data.entity.TocEntry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 章定位语义测试(流式分页改造后):页解算已迁移到 `:pagination`(StreamingChapterPaginator),
 * 本层只负责 偏移 → 章 / 章区间 的换算。坐标系契约与 TextLoader 一致(全局 UTF-16 偏移)。
 */
class ReaderPositioningTest {

    private fun chapters(vararg starts: Long) =
        starts.mapIndexed { i, s -> ChapterPos("章$i", s) }

    @Test
    fun `offset resolves to containing chapter`() {
        // 三章:0 / 1000 / 2500
        val p = ReaderPositioning(chapters(0, 1000, 2500), textLength = 3000)
        assertEquals(0, p.chapterIndexFor(0))
        assertEquals(0, p.chapterIndexFor(999))
        assertEquals(1, p.chapterIndexFor(1000))
        assertEquals(1, p.chapterIndexFor(2499))
        assertEquals(2, p.chapterIndexFor(2500))
        assertEquals(2, p.chapterIndexFor(2999))
    }

    @Test
    fun `chapter boundaries are half-open and skip duplicate starts`() {
        val p = ReaderPositioning(chapters(0, 1000, 2500), textLength = 3000)
        assertEquals(0, p.chapterStart(0).toInt())
        assertEquals(1000, p.chapterEnd(0)) // 下一个严格更大 start
        assertEquals(1000, p.chapterStart(1).toInt())
        assertEquals(2500, p.chapterEnd(1))
        assertEquals(2500, p.chapterStart(2).toInt())
        assertEquals(3000, p.chapterEnd(2)) // 末章到全文长度
    }

    @Test
    fun `duplicate offsets resolve to earliest entry (TOC sub-entry deadlock)`() {
        // EPUB 章节级 nav 常见:「第二章」与「2.1 回到第二章开头」指向同一文件(同偏移)。
        // 若解析取最后一条,相邻章导航会卡死:第二章→上一章→又解析回同一条。
        // 约定:平偏移取先出现(层级浅)的条目。
        val p = ReaderPositioning(
            listOf(ChapterPos("第一章", 0), ChapterPos("第二章", 500), ChapterPos("2.1", 500)),
            textLength = 900,
        )
        assertEquals(1, p.chapterIndexFor(500)) // 平偏移取先出现条目
        // 第二章区间吞并平偏移子条目:500..900(否则区间被压成 0,文字变孤儿)
        assertEquals(500, p.chapterStart(1).toInt())
        assertEquals(900, p.chapterEnd(1))
        assertEquals(0, p.chapterIndexFor(0))
    }

    @Test
    fun `first chapter absorbs front matter so paging is never trapped in stub`() {
        // 回归:EPUB 首章目录偏移 77(前置题名页),旧版合成 77 字「正文开头」1 页短章,
        // 严格章内翻页时用户困在第一页无法进入第一章
        val entries = listOf(
            TocEntry(bookId = 1, title = "第1章", charOffset = 77, ord = 0),
            TocEntry(bookId = 1, title = "第2章", charOffset = 2341, ord = 1),
        )
        val chapters = buildReaderChapters(entries)
        assertEquals(2, chapters.size)
        assertEquals("第1章", chapters[0].title)
        assertEquals(0L, chapters[0].start) // 首章归零:前置内容并入第一章
        assertEquals(2341L, chapters[1].start)
        val p = ReaderPositioning(chapters, 5000)
        assertEquals(0, p.chapterIndexFor(0))
        assertEquals(0, p.chapterIndexFor(76))
        assertEquals(0, p.chapterIndexFor(77)) // 首章归零:77 仍属第 0 章
        assertEquals(0, p.chapterIndexFor(2340))
        assertEquals(1, p.chapterIndexFor(2341))
        assertEquals(2341, p.chapterEnd(0))
    }

    @Test
    fun `empty toc yields virtual opening chapter`() {
        val chapters = buildReaderChapters(emptyList())
        assertEquals(1, chapters.size)
        assertEquals("正文开头", chapters[0].title)
        assertEquals(0L, chapters[0].start)
        assertEquals(true, chapters[0].synthesized)
    }

    @Test
    fun `real toc entries are not synthesized`() {
        val entries = listOf(TocEntry(bookId = 1, title = "第1章", charOffset = 0, ord = 0))
        val chapters = buildReaderChapters(entries)
        assertEquals(false, chapters[0].synthesized)
    }

    @Test
    fun `out of range offsets resolve to boundary chapters`() {
        val p = ReaderPositioning(chapters(0, 500), textLength = 1000)
        assertEquals(0, p.chapterIndexFor(-5))
        assertEquals(1, p.chapterIndexFor(99999))
    }
}