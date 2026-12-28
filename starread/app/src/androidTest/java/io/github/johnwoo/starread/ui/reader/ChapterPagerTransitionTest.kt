package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.TestComposeActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 跨章 Pager 状态转换回归:页数收缩(如 12 页→1 页)时,PagerState 会把滞留的旧尾哨兵
 * 钳到新尾哨兵;过渡目标锁必须丢弃这个中间 settledPage,不得把短章连续跳过。
 */
@RunWith(AndroidJUnit4::class)
class ChapterPagerTransitionTest {

    @get:Rule
    val rule = createAndroidComposeRule<TestComposeActivity>()

    /** 与 ReaderViewModel.goToAdjacentPage 同语义的轻量状态机,驱动真实 [ChapterPager]。 */
    private class Harness(private val pageCounts: IntArray) {
        var chapter by mutableIntStateOf(0)
        var page by mutableIntStateOf(0)
        var pageCount by mutableIntStateOf(pageCounts[0])
        val visited = mutableListOf(0)
        val events = mutableListOf<String>()

        fun onPageSelected(p: Int) {
            page = p
            events += "page=$p"
        }

        fun prev(): Boolean {
            events += "prev"
            return switch(-1)
        }

        fun next(): Boolean {
            events += "next"
            return switch(1)
        }

        private fun switch(delta: Int): Boolean {
            val target = chapter + delta
            if (target !in pageCounts.indices) return false
            chapter = target
            pageCount = pageCounts[target]
            page = if (delta > 0) 0 else pageCounts[target] - 1
            visited += target
            return true
        }

        fun jump(ch: Int, p: Int) {
            chapter = ch
            pageCount = pageCounts[ch]
            page = p
            events += "jump=$ch,$p"
        }
    }

    private fun launch(h: Harness) {
        rule.setContent {
            ChapterPager(
                chapterIndex = h.chapter,
                pageIndex = h.page,
                pageCount = h.pageCount,
                onPageSelected = { h.onPageSelected(it) },
                onPrevChapter = { h.prev() },
                onNextChapter = { h.next() },
                modifier = Modifier.fillMaxSize().testTag("pager"),
            ) { pagerPage ->
                Text(
                    text = "C${h.chapter}-P$pagerPage",
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    private fun swipeNext() {
        rule.onNodeWithTag("pager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
    }

    private fun swipePrev() {
        rule.onNodeWithTag("pager").performTouchInput { swipeRight() }
        rule.waitForIdle()
    }

    /** 等待 VM 状态收敛(scrollView 回位 + settledPage 回传是异步的,断言前必须等待)。 */
    private fun awaitState(h: Harness, chapter: Int, page: Int) {
        repeat(50) {
            val (c, p) = rule.runOnUiThread { h.chapter to h.page }
            if (c == chapter && p == page) return
            Thread.sleep(50)
        }
        assertEquals(chapter, h.chapter)
        assertEquals(page, h.page)
    }

    @Test
    fun twelveToOneToEightDoesNotSkipShortChapter() {
        val h = Harness(intArrayOf(12, 1, 8))
        launch(h)
        // 重复 5 次:从第一章末页滑向仅 1 页的第二章,页数 14→3 的钳位不得再次触发下一章
        repeat(5) {
            rule.runOnUiThread { h.jump(0, 11) }
            rule.waitForIdle()
            swipeNext()
            awaitState(h, 1, 0)
        }
        swipeNext()
        awaitState(h, 2, 0)
    }

    @Test
    fun onePageChaptersAdvanceContinuously() {
        val h = Harness(intArrayOf(1, 1, 1))
        launch(h)
        swipeNext()
        awaitState(h, 1, 0)
        swipeNext()
        awaitState(h, 2, 0)
        assertEquals(listOf(0, 1, 2), h.visited)
    }

    @Test
    fun reverseFromOnePageChapterReturnsToPrevLastPage() {
        val h = Harness(intArrayOf(8, 1))
        launch(h)
        rule.runOnUiThread { h.jump(0, 7) }
        rule.waitForIdle()
        swipeNext()
        awaitState(h, 1, 0)
        swipePrev()
        awaitState(h, 0, 7)
    }

    @Test
    fun rapidlyCrossingTwoShortChaptersEntersEachOnce() {
        val h = Harness(intArrayOf(3, 1, 1, 5))
        launch(h)
        rule.runOnUiThread { h.jump(0, 2) }
        rule.waitForIdle()
        swipeNext()
        awaitState(h, 1, 0)
        swipeNext()
        awaitState(h, 2, 0)
        assertEquals(listOf(0, 1, 2), h.visited)
    }

    @Test
    fun boundarySwipesStayOnRealPage() {
        val h = Harness(intArrayOf(1, 1))
        launch(h)
        rule.waitForIdle()
        swipePrev()
        awaitState(h, 0, 0)
        rule.onNodeWithText("C0-P1").assertExists() // 哨兵弹回章内首页

        rule.runOnUiThread { h.jump(1, 0) }
        rule.waitForIdle()
        swipeNext()
        awaitState(h, 1, 0)
        rule.onNodeWithText("C1-P1").assertExists()
    }

    @Test
    fun pageTurnDuringTocJumpDoesNotOverrideDestination() {
        val h = Harness(intArrayOf(12, 1, 8))
        launch(h)
        // 目录跳到短章:先等重定位完成(真实用户不可能与目录点击同帧滑动),再翻页
        rule.runOnUiThread { h.jump(1, 0) }
        rule.waitForIdle()
        awaitState(h, 1, 0)
        // 落位后翻页:应进入下一章,而不是被目录定位吞掉
        swipeNext()
        awaitState(h, 2, 0)
    }

    @Test
    fun simultaneousTocJumpAndSwipeNeverCorruptsState() {
        val h = Harness(intArrayOf(12, 1, 8))
        launch(h)
        repeat(5) {
            // 同帧竞态:目录跳转与翻页手势同时发生,不等重定位收敛。
            // 手势可能被重定位动画吸收,也可能在落位后立即生效——两种都合法,
            // 但不变量必须成立:落点只能是短章本身或其后一章,且页码合法,不得跳过短章。
            rule.runOnUiThread { h.jump(1, 0) }
            rule.onNodeWithTag("pager").performTouchInput { swipeLeft() }
            rule.waitForIdle()
            val (c, p) = rule.runOnUiThread { h.chapter to h.page }
            assertTrue("落点章非法: $c", c in 1..2)
            assertEquals("落点页非法: $p", 0, p)
            // 复位,准备下一轮
            rule.runOnUiThread { h.jump(0, 0) }
            rule.waitForIdle()
            awaitState(h, 0, 0)
        }
    }
}
