package io.github.johnwoo.starread.ui.reader

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * 固定三槽 Window Pager(改造方案 §5):[prev 0 | current 1 | next 2]。
 *
 * 与旧 ChapterPager 的本质区别:没有哨兵页、没有 pendingTarget 锁。
 * - 物理页恒为 3,页面身份由 [WindowSnapshot] 槽位 key 承载;
 * - 滑动落定只在目标槽 GestureReady 时提交翻页([onCommitNext]/[onCommitPrev]
 *   返回 true);未就绪则无动画弹回中槽——「未达 GestureReady 不提交翻页」;
 * - 提交后调度器重构窗口(version+1、rebasing),本组件无动画归位中槽
 *   ([onRebaseComplete] 通知调度器开放新手势),完成无缝 rebase 事务;
 * - 空槽/准备中槽渲染加载态,绝不用旧内容冒充。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WindowPager(
    snapshot: io.github.johnwoo.starread.reader.scheduler.WindowSnapshot,
    onCommitNext: () -> Boolean,
    onCommitPrev: () -> Boolean,
    onRebaseComplete: () -> Unit,
    pageCommands: Flow<Int> = emptyFlow(),
    modifier: Modifier = Modifier,
    content: @Composable (io.github.johnwoo.starread.reader.scheduler.WindowSlot?) -> Unit,
) {
    val pagerState = rememberPagerState(pageCount = { 3 }, initialPage = 1)
    val currentOnCommitNext by rememberUpdatedState(onCommitNext)
    val currentOnCommitPrev by rememberUpdatedState(onCommitPrev)
    val currentOnRebaseComplete by rememberUpdatedState(onRebaseComplete)

    // 槽位身份 → pager key:槽位换页(提交/重锚)时对应物理页重建,不残留旧内容。
    val slotAt = { index: Int ->
        when (index) {
            0 -> snapshot.prev
            1 -> snapshot.current
            else -> snapshot.next
        }
    }

    // rebase 事务:窗口版本变化(提交/重锚/内容切换)→ 无动画归位中槽,再开放手势。
    LaunchedEffect(snapshot.version) {
        if (pagerState.currentPage != 1) {
            pagerState.scrollToPage(1)
        }
        currentOnRebaseComplete()
    }

    // 耳机线控/音量键:直接提交翻页;未就绪不提交(无滑动动画,归位由 rebase 事务完成)。
    LaunchedEffect(pagerState, pageCommands) {
        pageCommands.collect { delta ->
            if (delta > 0) currentOnCommitNext() else currentOnCommitPrev()
        }
    }

    HorizontalPager(
        state = pagerState,
        modifier = modifier,
        // rebase 期间(无动画归位进行中)不接受新手势,避免半路状态错乱。
        userScrollEnabled = !snapshot.rebasing,
        key = { index -> slotAt(index)?.key?.toString() ?: "empty-$index" },
    ) { index ->
        val slot = slotAt(index)
        if (slot != null && slot.page != null) {
            content(slot)
        } else {
            // 空槽/准备中/失败:加载态占位(绝不用旧内容冒充;失败态暂同加载态,后续阶段细化重试)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
    }

    // 落定页处理:2/0 只在目标槽 GestureReady 时提交;否则弹回中槽。
    // 用 settledPage 而非 currentPage:程序化滚动途中的中间页不回写。
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            when (page) {
                2 -> if (!currentOnCommitNext()) pagerState.scrollToPage(1)
                0 -> if (!currentOnCommitPrev()) pagerState.scrollToPage(1)
                else -> Unit
            }
        }
    }
}