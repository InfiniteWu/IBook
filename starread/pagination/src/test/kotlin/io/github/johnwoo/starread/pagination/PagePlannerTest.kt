package io.github.johnwoo.starread.pagination

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PagePlannerTest {

    // FakeTextMeasurer 默认 pxPerChar={it}:16sp 字号每字符 16px,widthPx=160 → 每行 10 字;
    // 行高 = 16 × 1.4 = 22.4px,两行预算 = 44.8px
    private val measurer = FakeTextMeasurer()
    private val style = TextMeasurer.Style(fontSizeSp = 16f)
    private val twoLines = 44.8f

    @Test
    fun `splits chapter into fixed-capacity pages`() {
        val text = "字".repeat(45)
        val starts = PagePlanner.planChapter(text, widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = measurer)
        // 每页 10 字/行 × 2 行 = 20 字
        assertContentEquals(intArrayOf(0, 20, 40), starts)
    }

    @Test
    fun `exact multiple produces no trailing empty page`() {
        val text = "字".repeat(40)
        val starts = PagePlanner.planChapter(text, widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0, 20), starts)
    }

    @Test
    fun `empty chapter yields single page`() {
        val starts = PagePlanner.planChapter("", widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0), starts)
    }

    @Test
    fun `short chapter yields single page`() {
        val starts = PagePlanner.planChapter("字".repeat(7), widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0), starts)
    }

    @Test
    fun `budget between k and k plus one lines uses k lines`() {
        // 预算 2.5 行(56px):第 3 行放不下 → 仍按 2 行切
        val text = "字".repeat(25)
        val starts = PagePlanner.planChapter(text, widthPx = 160f, heightBudgetPx = 56f, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0, 20), starts)
    }

    @Test
    fun `breakpoint stops before newline`() {
        // 每行 5 字(widthPx=80)、预算恰 1 行:断点应停在换行符之前,本页不含 '\n'
        val text = "字字字字字\n字字字字字"
        val starts = PagePlanner.planChapter(text, widthPx = 80f, heightBudgetPx = 22.4f, style = style, measurer = measurer)
        assertEquals(5, starts[1])
        assertEquals('字', text[starts[1] - 1])
    }

    @Test
    fun `non-advancing measurer still terminates`() {
        // 病态测量器:永远返回起点 → 规划器必须按 1 字符步进兜底,不得死循环
        val stuck = object : TextMeasurer {
            override fun lineHeight(style: TextMeasurer.Style): Float = 0f
            override fun endOffsetForPage(text: String, fromChar: Int, widthPx: Float, heightBudgetPx: Float, style: TextMeasurer.Style): Int = fromChar
            override fun estimateLineCount(text: String, widthPx: Float, style: TextMeasurer.Style): Int = 1
        }
        val starts = PagePlanner.planChapter("abcde", widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = stuck)
        assertContentEquals(intArrayOf(0, 1, 2, 3, 4), starts)
    }

    @Test
    fun `last page can be partial`() {
        val text = "字".repeat(21) // 20 + 1
        val starts = PagePlanner.planChapter(text, widthPx = 160f, heightBudgetPx = twoLines, style = style, measurer = measurer)
        assertContentEquals(intArrayOf(0, 20), starts)
    }
}