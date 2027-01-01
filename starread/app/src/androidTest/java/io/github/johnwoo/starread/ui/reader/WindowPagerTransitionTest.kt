package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.TestComposeActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.johnwoo.starread.pagination.PageContent
import io.github.johnwoo.starread.pagination.PageKey
import io.github.johnwoo.starread.pagination.PageStart
import io.github.johnwoo.starread.pagination.PageState
import io.github.johnwoo.starread.reader.scheduler.WindowSlot
import io.github.johnwoo.starread.reader.scheduler.WindowSnapshot
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 固定三槽 WindowPager 状态转换回归(替代旧 ChapterPager 哨兵测试):
 * - 手势落定在 GestureReady 槽 → 提交翻页 → 无动画 rebase 归位中槽;
 * - 落定在未就绪槽(预取中/书首书末空槽)→ 不提交,弹回中槽,当前页不变;
 * - 窗口重建(目录跳转/重锚)→ 中槽呈现新 current,不残留旧内容;
 * - 线控指令走同一提交闸门(未就绪不提交)。
 */
@RunWith(AndroidJUnit4::class)
class WindowPagerTransitionTest {

    @get:Rule
    val rule = createAndroidComposeRule<TestComposeActivity>()

    private fun page(id: Int): PageContent = PageContent(
        key = PageKey("rev", "fp", 0, PageStart(0, id)),
        chapterIndex = 0,
        pageIndex = 0,
        startCharOffset = id,
        endCharOffset = id + 100,
        fragments = emptyList(),
    )

    private fun readySlot(id: Int) =
        WindowSlot(page(id).key, PageState.GestureReady(page(id)))

    private fun loadingSlot() = WindowSlot(null, PageState.LoadingContent)

    /** 轻量调度器替身:只维护三槽窗口与提交闸门,驱动真实 [WindowPager]。 */
    private class Harness(initial: WindowSnapshot) {
        var snapshot by mutableStateOf(initial)
            private set
        val events = mutableListOf<String>()
        val commands = MutableSharedFlow<Int>(extraBufferCapacity = 4)

        fun commitNext(): Boolean {
            events += "attempt:next"
            val s = snapshot
            val nxt = s.next ?: return false
            if (!nxt.gestureReady) return false
            snapshot = s.copy(
                prev = s.current,
                current = nxt,
                next = null,
                version = s.version + 1,
                rebasing = true,
            )
            events += "commit:next"
            return true
        }

        fun commitPrev(): Boolean {
            events += "attempt:prev"
            val s = snapshot
            val prv = s.prev ?: return false
            if (!prv.gestureReady) return false
            snapshot = s.copy(
                prev = null,
                current = prv,
                next = s.current,
                version = s.version + 1,
                rebasing = true,
            )
            events += "commit:prev"
            return true
        }

        fun completeRebase() {
            snapshot = snapshot.copy(rebasing = false)
        }

        /** 模拟目录跳转/重锚:整窗重建。 */
        fun reanchor(prev: WindowSlot?, cur: WindowSlot, next: WindowSlot?) {
            snapshot = snapshot.copy(
                prev = prev,
                current = cur,
                next = next,
                version = snapshot.version + 1,
                rebasing = true,
            )
        }

        fun currentId(): Int? = run {
            val p = snapshot.current?.page
            p?.startCharOffset
        }
    }

    private fun launch(h: Harness) {
        rule.setContent {
            WindowPager(
                snapshot = h.snapshot,
                onCommitNext = { h.commitNext() },
                onCommitPrev = { h.commitPrev() },
                onRebaseComplete = { h.completeRebase() },
                pageCommands = h.commands,
                modifier = Modifier.fillMaxSize().testTag("pager"),
            ) { slot ->
                val page = slot?.page
                if (page != null) {
                    Text(
                        text = "P${page.startCharOffset}",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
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

    /** 等待窗口收敛到期望的 current 页(committed + rebase 是异步链)。 */
    private fun awaitCurrent(h: Harness, expectedId: Int) {
        repeat(100) {
            val cur = rule.runOnUiThread { h.currentId() }
            if (cur == expectedId) return
            Thread.sleep(20)
        }
        assertEquals(expectedId, rule.runOnUiThread { h.currentId() })
    }

    @Test
    fun swipeToReadyNextCommitsAndRebasesToCenter() {
        val h = Harness(
            WindowSnapshot(prev = null, current = readySlot(0), next = readySlot(10)),
        )
        launch(h)
        rule.onNodeWithText("P0").assertIsDisplayed()
        swipeNext()
        awaitCurrent(h, 10)
        // rebase 完成后中槽是新 current,旧 current 退到 prev 槽
        rule.onNodeWithText("P10").assertIsDisplayed()
        assertTrue(h.events.contains("commit:next"))
    }

    @Test
    fun swipeToUnreadyNextBouncesBackWithoutCommit() {
        val h = Harness(
            WindowSnapshot(prev = null, current = readySlot(0), next = loadingSlot()),
        )
        launch(h)
        rule.onNodeWithText("P0").assertIsDisplayed()
        swipeNext()
        // 提交闸门拒绝:当前页不变,只有 attempt 没有 commit
        awaitCurrent(h, 0)
        assertEquals(listOf("attempt:next"), h.events)
        rule.onNodeWithText("P0").assertIsDisplayed()
    }

    @Test
    fun swipeAtBookStartBouncesBack() {
        // 书首:prev 槽结构性为空(无上一页)
        val h = Harness(
            WindowSnapshot(prev = null, current = readySlot(0), next = readySlot(10)),
        )
        launch(h)
        swipePrev()
        awaitCurrent(h, 0)
        assertTrue(h.events.contains("attempt:prev"))
        assertTrue(!h.events.contains("commit:prev"))
        rule.onNodeWithText("P0").assertIsDisplayed()
    }

    @Test
    fun volumeCommandsGoThroughSameGate() {
        val h = Harness(
            WindowSnapshot(prev = null, current = readySlot(0), next = readySlot(10)),
        )
        launch(h)
        rule.runOnUiThread { h.commands.tryEmit(1) }
        awaitCurrent(h, 10)
        // 提交后 prev 槽 = 旧 current(GestureReady),向后指令可提交
        rule.runOnUiThread { h.commands.tryEmit(-1) }
        awaitCurrent(h, 0)
        assertTrue(h.events.contains("commit:next"))
        assertTrue(h.events.contains("commit:prev"))
    }

    @Test
    fun reanchorDuringEdgeLandsOnNewCurrentWithoutStaleContent() {
        val h = Harness(
            WindowSnapshot(prev = null, current = readySlot(0), next = readySlot(10)),
        )
        launch(h)
        rule.onNodeWithText("P0").assertIsDisplayed()
        // 模拟目录跳转:整窗重建到远离的页面(等价旧「页数收缩钳位」场景)
        rule.runOnUiThread { h.reanchor(readySlot(90), readySlot(99), null) }
        rule.waitForIdle()
        awaitCurrent(h, 99)
        rule.onNodeWithText("P99").assertIsDisplayed()
        // 旧内容不得残留在中槽
        rule.onNodeWithText("P0").assertDoesNotExist()
    }
}