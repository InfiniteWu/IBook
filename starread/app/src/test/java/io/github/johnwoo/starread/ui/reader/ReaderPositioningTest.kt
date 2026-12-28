package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.data.entity.TocEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPositioningTest {

    private fun chapters(vararg starts: Long) =
        starts.mapIndexed { i, s -> ChapterPos("章$i", s) }

    @Test
    fun `position in middle chapter resolves correctly`() {
        // 三章:0 / 1000 / 2500,每页 100 字
        val p = ReaderPositioning(chapters(0, 1000, 2500), textLength = 3000)
        val pos = p.positionFor(offset = 1234, charsPerPage = 100)!!
        assertEquals(1, pos.chapterIndex)
        assertEquals(2, pos.pageIndex) // (1234-1000)/100 = 2
        assertEquals(1200, pos.charOffset)
        assertEquals(1200f / 3000f, pos.percent)
    }

    @Test
    fun `saved progress offset survives re-positioning (progress restore regression)`() {
        // 回归:旧版在 charsPerPage=0 时把恢复进度冲成 0。
        // 新约定:位置解算必须能在任意时刻由偏移还原(章,页,偏移),不依赖先后顺序。
        val p = ReaderPositioning(chapters(0, 800, 2000), textLength = 2600)
        val saved = 1500
        val pos = p.positionFor(saved, charsPerPage = 120)!!
        // 从解算结果反推锚点,再解算一次,应落在同一章同一页
        val anchor = p.anchorOf(pos.chapterIndex, pos.pageIndex, 120)
        assertEquals(pos.charOffset, anchor)
        val again = p.positionFor(anchor, charsPerPage = 120)!!
        assertEquals(pos, again)
    }

    @Test
    fun `first chapter absorbs front matter so paging is never trapped in one-page stub`() {
        // 回归:EPUB 首章目录偏移 77(前置题名页),旧版合成 77 字「正文开头」1 页短章,
        // 严格章内翻页时用户困在第一页无法进入第一章
        val entries = listOf(
            TocEntry(bookId = 1, title = "第1章", charOffset = 77, ord = 0),
            TocEntry(bookId = 1, title = "第2章", charOffset = 2341, ord = 1),
        )
        val chapters = buildReaderChapters(entries)
        assertEquals(2, chapters.size)
        assertEquals("第1章", chapters[0].title)
        assertEquals(0L, chapters[0].start)
        assertEquals(2341L, chapters[1].start)
        val p = ReaderPositioning(chapters, 5000)
        assertTrue(p.pagesInChapter(0, charsPerPage = 200) >= 10)
        assertEquals(0, p.positionFor(0, 200)!!.chapterIndex)
    }

    @Test
    fun `empty toc yields virtual opening chapter`() {
        val chapters = buildReaderChapters(emptyList())
        assertEquals(1, chapters.size)
        assertEquals("正文开头", chapters[0].title)
        assertEquals(0L, chapters[0].start)
    }

    @Test
    fun `empty chapter still has one page`() {
        // 平偏移条目(空章/章节级 nav 子条目)区间归并:同起点算同一区间,
        // 区间末尾取下一个更大起点或全文长度,不产生 0 页章
        val p = ReaderPositioning(chapters(0, 500, 500), textLength = 1000)
        assertEquals(5, p.pagesInChapter(2, charsPerPage = 100))
        val pos = p.positionFor(600, charsPerPage = 100)!!
        assertEquals(1, pos.chapterIndex) // 平偏移取先出现条目
        assertEquals(1, pos.pageIndex) // (600-500)/100
    }

    @Test
    fun `offset out of range is clamped`() {
        val p = ReaderPositioning(chapters(0, 500), textLength = 1000)
        val first = p.positionFor(-5, charsPerPage = 100)!!
        assertEquals(0, first.chapterIndex)
        assertEquals(0, first.charOffset)
        val last = p.positionFor(99999, charsPerPage = 100)!!
        assertEquals(1, last.chapterIndex)
        assertEquals(900, last.charOffset) // 最后一章的最后一页起点
        assertTrue(last.percent < 1f)
    }

    @Test
    fun `degenerate inputs return null instead of wrong position`() {
        val p = ReaderPositioning(chapters(0), textLength = 0)
        assertNull(p.positionFor(0, charsPerPage = 100))
        val q = ReaderPositioning(chapters(0), textLength = 100)
        assertNull(q.positionFor(0, charsPerPage = 0))
    }

    @Test
    fun `anchor survives page size change within chapter`() {
        // 字号变化 → charsPerPage 改变:锚点应保持在同一字符附近(同章内)
        val p = ReaderPositioning(chapters(0, 1000, 3000), textLength = 4000)
        val pos = p.positionFor(1500, charsPerPage = 100)!!
        val anchor = p.anchorOf(pos.chapterIndex, pos.pageIndex, 100)
        assertEquals(1500, anchor)
        // 新页大小下重新解算:仍在第 1 章,偏移不早于锚点所在页起点
        val re = p.positionFor(anchor, charsPerPage = 150)!!
        assertEquals(1, re.chapterIndex)
        assertTrue(re.charOffset >= anchor - 150)
    }

    @Test
    fun `anchor clamps to text length`() {
        val p = ReaderPositioning(chapters(0, 100), textLength = 100)
        assertEquals(100, p.anchorOf(chapterIndex = 99, pageIndex = 99, charsPerPage = 500))
    }

    @Test
    fun `virtual first chapter when toc starts late`() {
        // 目录首章不在 0:VM 会插入「正文开头」;解算应把 0..首章前归第 0 章
        val p = ReaderPositioning(
            listOf(ChapterPos("正文开头", 0), ChapterPos("第一章", 300)),
            textLength = 1000,
        )
        assertEquals(0, p.positionFor(150, charsPerPage = 100)!!.chapterIndex)
        assertEquals(1, p.positionFor(350, charsPerPage = 100)!!.chapterIndex)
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
        assertEquals(1, p.positionFor(500, charsPerPage = 100)!!.chapterIndex)
        // 从「第二章」退回一章应真正落到第一章,而不是原地打转
        assertEquals(0, p.chapterIndexFor(0))
        assertEquals(200, p.positionFor(200, charsPerPage = 100)!!.charOffset)
    }
}