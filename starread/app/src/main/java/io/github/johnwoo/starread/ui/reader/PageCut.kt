package io.github.johnwoo.starread.ui.reader

/**
 * 分页断点的「最后一行放得下吗」判据(纯函数,无平台依赖,可单测)。
 *
 * 背景(2026-12-25 Note 8 真机 bug):旧判据 `lineBottom <= heightBudget`
 * 零容差压线——预算与真实绘制区之间只要有一次亚行级脱节(系统栏 inset
 * 漂移、光栅化对行底的取整差),压线行就会被拦腰截断,页面底部出现半行字。
 * 现判据整体下移 [BOTTOM_GUARD_PX] 的安全边距:行底必须留有余量才收进本页。
 */
internal object PageCut {

    /**
     * 底部安全边距(px)。取 4:远大于行底取整差(实测 ~1-2px),
     * 又远小于一行高(~70px),视觉上不可感知。
     */
    const val BOTTOM_GUARD_PX = 4f

    /**
     * @param lineCount 布局总行数
     * @param lineBottomAt 第 i 行的行底 y(相对文本顶),i ∈ [0, lineCount)
     * @param budgetPx 本页高度预算
     * @return 最后一条完整落入预算的行号;首行都放不下时返回 0
     * (调用方 [io.github.johnwoo.starread.pagination.PagePlanner] 有前推防御,
     * 返回 0 保证按首行步进、不死循环)。
     */
    fun lastFittingLine(lineCount: Int, lineBottomAt: (Int) -> Float, budgetPx: Float): Int {
        val limit = budgetPx - BOTTOM_GUARD_PX
        var cut = 0
        for (i in 0 until lineCount) {
            if (lineBottomAt(i) <= limit) cut = i else break
        }
        return cut
    }
}