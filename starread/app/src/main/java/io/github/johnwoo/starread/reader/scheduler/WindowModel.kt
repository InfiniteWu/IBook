package io.github.johnwoo.starread.reader.scheduler

import io.github.johnwoo.starread.pagination.PageContent
import io.github.johnwoo.starread.pagination.PageKey
import io.github.johnwoo.starread.pagination.PageState

/**
 * 窗口槽位(改造方案 §5.1):物理槽位(0=prev / 1=current / 2=next)与
 * 逻辑页面身份([PageKey])分离。[key] 为 null = 页面尚未解算出来
 * (重锚/预取进行中);渲染层对空槽显示加载态,绝不用旧内容冒充。
 */
data class WindowSlot(
    val key: PageKey?,
    val state: PageState,
) {
    /** 可渲染页面(LayoutReady 起即可画骨架;GestureReady 才允许作为手势目标)。 */
    val page: PageContent?
        get() = when (val s = state) {
            is PageState.GestureReady -> s.page
            is PageState.LayoutReady -> s.page
            else -> null
        }

    /** 手势准入:只有 GestureReady 的槽位可以作为翻页目标。 */
    val gestureReady: Boolean get() = state is PageState.GestureReady

    /** 准备中(用于加载态渲染)。 */
    val preparing: Boolean
        get() = state == PageState.Missing ||
            state == PageState.LoadingContent ||
            state == PageState.PreparingLayout
}

/**
 * 三槽窗口快照。[version] 每次提交/重建递增——Pager 据它做无动画
 * `scrollToPage(1)` 归位(rebase 事务);[rebasing] 期间不接受新翻页。
 */
data class WindowSnapshot(
    val prev: WindowSlot? = null,
    val current: WindowSlot? = null,
    val next: WindowSlot? = null,
    val version: Int = 0,
    val rebasing: Boolean = false,
) {
    /** 当前页起点的法定全局字符偏移(进度/书签/持久化用);未就绪为 null。 */
    val currentStartOffset: Int? get() = current?.page?.startCharOffset

    /** 向前(next 方向)是否允许滑动:next 为空(书末)或已 GestureReady。 */
    val nextAllowed: Boolean get() = next == null || next.gestureReady

    /** 向后(prev 方向)是否允许滑动:prev 为空(书首)或已 GestureReady。 */
    val prevAllowed: Boolean get() = prev == null || prev.gestureReady
}