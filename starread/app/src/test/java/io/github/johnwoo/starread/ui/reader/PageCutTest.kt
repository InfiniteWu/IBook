package io.github.johnwoo.starread.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PageCut] 断行判据回归:2026-12-25 Note 8 真机「页底最后一行被切字」——
 * 旧判据 `lineBottom <= budget` 零容差压线,预算与绘制区一旦有微小脱节
 * (inset 漂移/光栅化越界),压线行就被拦腰截断。新判据留出底部安全边距。
 */
class PageCutTest {

    private fun bottoms(vararg v: Float): (Int) -> Float = { v[it] }

    @Test
    fun allLinesFitReturnsLastIndex() {
        val cut = PageCut.lastFittingLine(3, bottoms(10f, 20f, 30f), budgetPx = 1000f)
        assertEquals(2, cut)
    }

    @Test
    fun cutsAtFirstOverflow() {
        // 预算 25 → limit = 25-4 = 21:行1(20)进,行2(30)出
        val cut = PageCut.lastFittingLine(3, bottoms(10f, 20f, 30f), budgetPx = 25f)
        assertEquals(1, cut)
    }

    @Test
    fun marginalLineWithinGuardIsExcluded() {
        // 行1 bottom=23:旧判据(≤25)会收进本页 → 真机上被切字;
        // 新判据 limit=21 排除之,返回 0(首行兜底推进)。
        val cut = PageCut.lastFittingLine(2, bottoms(10f, 23f), budgetPx = 25f)
        assertEquals(0, cut)
    }

    @Test
    fun guardBoundaryIsInclusiveAtLimitAndExclusiveBeyond() {
        val budget = 100f
        val limit = budget - PageCut.BOTTOM_GUARD_PX // 96
        // 恰好压 limit:收进
        assertEquals(1, PageCut.lastFittingLine(2, bottoms(10f, limit), budget))
        // 超出 limit 半步:排除
        assertEquals(0, PageCut.lastFittingLine(2, bottoms(10f, limit + 0.5f), budget))
    }

    @Test
    fun firstLineNotFittingStillReturnsZeroForForwardProgress() {
        // 预算放不下首行也返回 0(调用方 PagePlanner 有防御分支保证推进,不死循环)
        val cut = PageCut.lastFittingLine(2, bottoms(50f, 80f), budgetPx = 10f)
        assertEquals(0, cut)
    }
}