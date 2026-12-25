package io.github.johnwoo.starread.pagination

/**
 * 用真实测量器生成章内分页断点。
 *
 * 与 [WindowPaginator] 的等宽切块不同,本规划器逐页询问
 * [TextMeasurer.endOffsetForPage]「从 from 起在 [heightBudgetPx] 预算内能排到哪」,
 * 行高、字体自然高度、首尾 padding 全部由测量引擎裁决,
 * 断点即所见——不存在「配置行高」与「实际渲染行高」的口径差。
 *
 * 产出为**章内相对**页起点(首元素恒为 0);调用方叠加章起点得全局偏移。
 */
object PagePlanner {

    /**
     * @return 章内页起点数组(升序,首元素 0)。空章返回 `[0]`,
     * 与 HorizontalPager pageCount ≥ 1 的约束保持一致。
     */
    fun planChapter(
        chapterText: String,
        widthPx: Float,
        heightBudgetPx: Float,
        style: TextMeasurer.Style,
        measurer: TextMeasurer,
    ): IntArray {
        require(heightBudgetPx > 0f) { "heightBudgetPx must be > 0" }
        require(widthPx > 0f) { "widthPx must be > 0" }
        if (chapterText.isEmpty()) return intArrayOf(0)
        val starts = mutableListOf(0)
        var from = 0
        while (from < chapterText.length) {
            val end = measurer.endOffsetForPage(chapterText, from, widthPx, heightBudgetPx, style)
            // 防御:测量器不前推(病态输入/实现缺陷)时按 1 字符步进,保证终止
            val next = if (end > from) end else from + 1
            if (next < chapterText.length) starts += next
            from = next
        }
        return starts.toIntArray()
    }
}