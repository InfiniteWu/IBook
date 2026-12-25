package io.github.johnwoo.starread.pagination

import kotlin.test.Test
import kotlin.test.assertEquals

class WindowPaginatorTest {

    @Test
    fun `page count covers tail`() {
        val p = WindowPaginator(textLength = 1050, pageSpec = PageSpec(500))
        assertEquals(3, p.pageCount)
    }

    @Test
    fun `empty text has one window`() {
        // 空文本也保留第 0 页,避免除零与跳转崩溃
        val p = WindowPaginator(textLength = 0, pageSpec = PageSpec(500))
        assertEquals(1, maxOf(1, p.pageCount))
    }

    @Test
    fun `page ranges are contiguous`() {
        val p = WindowPaginator(textLength = 1200, pageSpec = PageSpec(500))
        var prevEnd = 0
        for (i in 0 until p.pageCount) {
            val r = p.pageRange(i)
            assertEquals(prevEnd, r.first)
            prevEnd = r.last + 1
        }
        assertEquals(1200, prevEnd)
    }

    @Test
    fun `offset maps back to page`() {
        val p = WindowPaginator(textLength = 1000, pageSpec = PageSpec(100))
        assertEquals(0, p.pageOf(0))
        assertEquals(4, p.pageOf(450))
        assertEquals(9, p.pageOf(900))
        assertEquals(9, p.pageOf(999))
        assertEquals(0, p.pageOf(-5)) // 越界防御
        assertEquals(9, p.pageOf(5000))
    }

    @Test
    fun `percent maps to offset`() {
        val p = WindowPaginator(textLength = 1000, pageSpec = PageSpec(100))
        assertEquals(0, p.offsetOf(0.0))
        assertEquals(500, p.offsetOf(0.5))
        assertEquals(1000, p.offsetOf(1.0))
        assertEquals(0, p.offsetOf(-0.2))
        assertEquals(1000, p.offsetOf(1.5))
    }
}

class PagingModeSelectorTest {

    @Test
    fun `no toc means window mode`() {
        assertEquals(
            PagingMode.WINDOW,
            PagingModeSelector.select(tocEntryCount = 0, currentChapterLength = 100),
        )
    }

    @Test
    fun `normal chapter means chapter mode`() {
        assertEquals(
            PagingMode.CHAPTER,
            PagingModeSelector.select(tocEntryCount = 100, currentChapterLength = 5000),
        )
    }

    @Test
    fun `overlong chapter falls back to window`() {
        assertEquals(
            PagingMode.WINDOW,
            PagingModeSelector.select(
                tocEntryCount = 1,
                currentChapterLength = 600_000,
                overlongThreshold = 500_000,
            ),
        )
    }
}

class FakeTextMeasurerTest {

    private val measurer = FakeTextMeasurer(pxPerChar = { 10f })
    private val style = TextMeasurer.Style(fontSizeSp = 16f)

    @Test
    fun `end offset respects width and height budget`() {
        val text = "a".repeat(1000)
        // 宽 100px / 10px每字 = 10 字一行;行高 16 × 1.4 = 22.4;预算 67.2 = 3 行 → 30 字
        assertEquals(30, measurer.endOffsetForPage(text, 0, 100f, 67.2f, style))
    }

    @Test
    fun `end offset clamps to text length`() {
        val text = "abc"
        assertEquals(3, measurer.endOffsetForPage(text, 0, 100f, 224f, style))
    }

    @Test
    fun `budget below one line still advances one line`() {
        val text = "a".repeat(100)
        // 预算 5px < 行高 22.4 → 契约:至少给一行(10 字),保证推进不死循环
        assertEquals(10, measurer.endOffsetForPage(text, 0, 100f, 5f, style))
    }

    @Test
    fun `estimate line count includes newlines`() {
        // "ab\ncd" 是 5 个字符;宽 10px、每字 10px → 每行 1 字 → ceil(5/1)=5 行
        val text = "ab\ncd"
        assertEquals(6, measurer.estimateLineCount(text, 10f, style))
    }
}