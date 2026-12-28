package io.github.johnwoo.starread.ui.reader

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * 章内分页 + 前后哨兵页的跨章导航协调层。
 *
 * 页布局:[前哨兵 0][章内页 1..pageCount][后哨兵 pageCount+1]
 * - 翻页恒进下一页:章内页正常前进,落到后哨兵才请求下一章(按需测量一章),
 *   不跳过本章任何页面,也不把横滑劫持为「跳章」;
 * - [pendingTarget] 过渡目标锁:VM 切章导致 pageCount 收缩时,PagerState 会把滞留的
 *   旧哨兵钳到新页范围的哨兵上;此时只接受程序化目标页,忽略钳位产生的中间 settledPage,
 *   避免把短章误判为「又滑过一页」而连续跳章。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChapterPager(
    chapterIndex: Int,
    pageIndex: Int,
    pageCount: Int,
    onPageSelected: (Int) -> Unit,
    /** 返回 true 表示确实切到了相邻章;false 表示已在全书首/末章。 */
    onPrevChapter: () -> Boolean,
    onNextChapter: () -> Boolean,
    modifier: Modifier = Modifier,
    pageCommands: Flow<Int> = emptyFlow(),
    content: @Composable (pagerPage: Int) -> Unit,
) {
    val pagerPageCount = (pageCount + 2).coerceAtLeast(2)
    val pagerState = rememberPagerState(pageCount = { pagerPageCount })
    // 锁必须跨重组存活:目标页要撑过 pagerState 重定位的整个异步过程,
    // 漏掉 remember 会让每次重组都重置为 -1,锁形同虚设
    var pendingTarget by remember { mutableIntStateOf(-1) }

    // LaunchedEffect(pagerState) 不会随参数重启;用 rememberUpdatedState 让收集器
    // 始终读到最新的页数与回调,避免跨章后仍按旧章 pageCount 判定哨兵/内页。
    val currentChapterIndex by rememberUpdatedState(chapterIndex)
    val currentPageIndex by rememberUpdatedState(pageIndex)
    val currentPageCount by rememberUpdatedState(pageCount)
    val currentPagerPageCount by rememberUpdatedState(pagerPageCount)
    val onPageSelectedState by rememberUpdatedState(onPageSelected)
    val onPrevChapterState by rememberUpdatedState(onPrevChapter)
    val onNextChapterState by rememberUpdatedState(onNextChapter)

    // VM → pager:目录/书签跳转或跨章协调后,先记下唯一合法落位再重定位
    LaunchedEffect(currentChapterIndex, currentPageIndex) {
        val target = (currentPageIndex + 1).coerceIn(1, (pagerState.pageCount - 1).coerceAtLeast(1))
        pendingTarget = target
        if (pagerState.currentPage != target) {
            pagerState.scrollToPage(target)
        } else {
            pendingTarget = -1
        }
    }

    // 耳机线控 → pager(到达哨兵页同样走跨章协调)
    LaunchedEffect(pagerState) {
        pageCommands.collect { delta ->
            val target = (pagerState.currentPage + delta)
                .coerceIn(0, (pagerState.pageCount - 1).coerceAtLeast(0))
            if (target != pagerState.currentPage) pagerState.scrollToPage(target)
        }
    }

    HorizontalPager(
        state = pagerState,
        modifier = modifier,
        userScrollEnabled = pageCount > 0,
    ) { page ->
        content(page)
    }

    // pager → VM:settledPage 而非 currentPage,避免程序化滚动途中的中间页回写
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val count = currentPageCount
            val pagerPages = currentPagerPageCount
            val lock = pendingTarget
            if (lock >= 0) {
                val effective = lock.coerceIn(0, (pagerState.pageCount - 1).coerceAtLeast(0))
                // 页数收缩把旧哨兵钳到新哨兵时,page != effective,直接丢弃
                if (page != effective) return@collect
                pendingTarget = -1
            }
            val switched = when {
                page in 1..count -> {
                    onPageSelectedState(page - 1)
                    false
                }
                page == count + 1 -> onNextChapterState()
                page == 0 -> onPrevChapterState()
                else -> false
            }
            // 全书首/末页没有相邻章:从哨兵弹回章内真实页,避免多出一张重复翻页
            if (!switched && (page == 0 || page == pagerPages - 1)) {
                val back = if (page == 0) 1 else pagerPages - 2
                pendingTarget = back
                pagerState.scrollToPage(back)
            }
        }
    }
}
