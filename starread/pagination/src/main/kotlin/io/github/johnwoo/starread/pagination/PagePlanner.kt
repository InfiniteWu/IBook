package io.github.johnwoo.starread.pagination

/**
 * 用真实测量器生成章内分页断点。
 *
 * 与 [WindowPaginator] 的等宽切块不同,本规划器逐页询问
 * [TextMeasurer.endOffsetForLines]「从 from 起排 [maxLines] 行能到哪」,
 * 因此中英文混排、标点避头尾、fontScale 都由测量引擎负责,断点即所见。
 *
 * 产出为**章内相对**页起点(首元素恒为 0);调用方叠加章起点得全局偏移。
 */
object PagePlanner {

    /**
     * @return 章内页起点数组(升序,首元素 0)。空章返回 `[0]`,
     * 与 HorizontalPager  pageCount ≥ 1 的约束保持一致。
     */
    fun planChapter(
        chapterText: String,
        widthPx: Float,
        maxLines: Int,
        style: TextMeasurer.Style,
        measurer: TextMeasurer,
    ): IntArray {
        require(maxLines >= 1) { "maxLines must be >= 1" }
        require(widthPx > 0f) { "widthPx must be > 0" }
        if (chapterText.isEmpty()) return intArrayOf(0)
        val starts = mutableListOf(0)
        var from = 0
        while (from < chapterText.length) {
            val end = measurer.endOffsetForLines(chapterText, from, widthPx, maxLines, style)
            // 防御:测量器不前推(病态输入/实现缺陷)时按 1 字符步进,保证终止
            val next = if (end > from) end else from + 1
            if (next < chapterText.length) starts += next
            from = next
        }
        return starts.toIntArray()
    }
}