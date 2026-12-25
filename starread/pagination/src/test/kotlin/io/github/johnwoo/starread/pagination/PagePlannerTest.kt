package io.github.johnwoo.starread.pagination

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PagePlannerTest {

    // FakeTextMeasurer: pxPerChar=1 → 16sp 字号每行 10 字符(widthPx=160)
    private val measurer = FakeTextMeasurer()
    private val style = TextMeasurer.Style(fontSizeSp = 16f)

    @Test
    fun `splits chapter into fixed-capacity pages`() {
        val text = "字".repeat(45)
        val starts = PagePlanner.planChapter(text, widthPx = 160f, maxLines = 2, style = style, measurer = measurer)
        // 每页 10 字/行 × 2 行 = 20 字
        assertContentEquals(intArrayOf(0, 20, 40), starts)
    }

    @Test
    fun `exact multiple produces no trailing empty page`() {
        val text = "字".repeat(40)
        val starts = PagePlanner.planChapter(text, widthPx = 160f, maxLines = 2, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0, 20), starts)
    }

    @Test
    fun `empty chapter yields single page`() {
        val starts = PagePlanner.planChapter("", widthPx = 160f, maxLines = 2, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0), starts)
    }

    @Test
    fun `short chapter yields single page`() {
        val starts = PagePlanner.planChapter("字".repeat(7), widthPx = 160f, maxLines = 2, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0), starts)
    }

    @Test
    fun `non-advancing measurer still terminates`() {
        // 病态测量器:永远返回起点 → 规划器必须按 1 字符步进兜底,不得死循环
        val stuck = object : TextMeasurer {
            override fun lineHeight(style: TextMeasurer.Style): Float = 0f
            override fun endOffsetForLines(text: String, fromChar: Int, widthPx: Float, maxLines: Int, style: TextMeasurer.Style): Int = fromChar
            override fun estimateLineCount(text: String, widthPx: Float, style: TextMeasurer.Style): Int = 1
        }
        val starts = PagePlanner.planChapter("abcde", widthPx = 160f, maxLines = 2, style = style, measurer = stuck)
        assertContentEquals(intArrayOf(0, 1, 2, 3, 4), starts)
    }

    @Test
    fun `last page can be partial`() {
        val text = "字".repeat(21) // 20 + 1
        val starts = PagePlanner.planChapter(text, widthPx = 160f, maxLines = 2, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0, 20), starts)
    }
}