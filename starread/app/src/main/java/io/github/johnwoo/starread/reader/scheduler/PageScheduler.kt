package io.github.johnwoo.starread.reader.scheduler

import io.github.johnwoo.starread.pagination.BlockLayoutCache
import io.github.johnwoo.starread.pagination.PageCache
import io.github.johnwoo.starread.pagination.PageContent
import io.github.johnwoo.starread.pagination.PageKey
import io.github.johnwoo.starread.pagination.PageLayoutConfig
import io.github.johnwoo.starread.pagination.PageResult
import io.github.johnwoo.starread.pagination.PageState
import io.github.johnwoo.starread.pagination.PaginationCursor
import io.github.johnwoo.starread.pagination.StreamingChapterPaginator
import io.github.johnwoo.starread.reader.content.ReaderContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 页面调度器(改造方案 §4):页面就绪状态机、三槽窗口维护、预取、
 * generation 隔离、in-flight 合并、有界缓存钉选。**不决定页面边界**——
 * 边界一律由 [StreamingChapterPaginator] 正向算法产出。
 *
 * 线程模型:
 * - 窗口提交/取消只在 Main(viewModelScope)发生;
 * - 章内容构建(字符串/图片头 IO)在 Default;
 * - 分页测量(Compose TextMeasurer)在 Main.immediate(与渲染同线程,
 *   沿用旧系统已验证的线程口径);
 * - 所有异步任务捕获 generation,提交前校验,旧任务结果不落缓存不更新 UI。
 */
class PageScheduler(private val scope: CoroutineScope) {

    // ---------- 依赖注入(VM 持有;书籍切换/排版切换时更换) ----------

    private var contentProvider: () -> ReaderContent? = { null }
    private var config: PageLayoutConfig? = null
    private var measurer: io.github.johnwoo.starread.pagination.LayoutMeasurer? = null

    // ---------- 分页核心与缓存 ----------

    private val paginator = StreamingChapterPaginator()
    private val blockLayouts = BlockLayoutCache(capacity = 1024)
    private val pageCache = PageCache(capacity = 16)

    private val _window = MutableStateFlow(WindowSnapshot())
    val window: StateFlow<WindowSnapshot> = _window.asStateFlow()

    private var generation = 0
    private val activeJobs = mutableListOf<Job>()
    private val inFlight = mutableMapOf<String, Job>()
    private val pinnedKeys = mutableSetOf<PageKey>()

    enum class SlotPos { PREV, CURRENT, NEXT }

    /** 页面解算规格(全部走同一正向算法,无反向排版)。 */
    private sealed interface PageSpec {
        val ci: Int
        val tag: String
        /** 章首重放定位:包含 offset 的规范页。 */
        data class Containing(override val ci: Int, val offset: Int) : PageSpec {
            override val tag = "C$ci@$offset"
        }
        /** 章首页(跨章 next / 目录跳转落点)。 */
        data class FirstOf(override val ci: Int) : PageSpec {
            override val tag = "F$ci"
        }
        /** 上一章末页(跨章 prev)。 */
        data class LastOf(override val ci: Int) : PageSpec {
            override val tag = "L$ci"
        }
        /** 同章后继:起点为 [pageStart] 的页的下一页。 */
        data class AfterOf(override val ci: Int, val pageStart: Int) : PageSpec {
            override val tag = "A$ci@$pageStart"
        }
    }

    fun setDependencies(content: () -> ReaderContent?) {
        contentProvider = content
    }

    /**
     * 排版配置/测量器更新(注入或变化):generation++,按当前阅读位置重锚。
     * 调用方负责在指纹未变时避免重复调用(VM 侧比对)。
     */
    fun updateLayout(newConfig: PageLayoutConfig, newMeasurer: io.github.johnwoo.starread.pagination.LayoutMeasurer) {
        config = newConfig
        measurer = newMeasurer
        val anchor = _window.value.currentStartOffset
        if (anchor != null) reanchor(anchor)
    }

    /** 书籍内容更换(smartFormat 切换/重载):清缓存 + 重锚。 */
    fun resetForNewContent(newContent: ReaderContent) {
        generation++
        cancelAll()
        pageCache.clear()
        blockLayouts.clear()
        pinnedKeys.clear()
        setDependencies { newContent }
        _window.update { it.copy(prev = null, current = null, next = null, version = it.version + 1, rebasing = true) }
        // 重锚偏移由调用方随后通过 reanchor(offset) 指定;此处仅清空窗口
    }

    /** 重锚:窗口中心 = 包含 [offset] 的规范页(目录/书签/搜索/百分比/进度恢复共用)。 */
    fun reanchor(offset: Int) {
        val gen = ++generation
        cancelAll()
        _window.update { it.copy(prev = null, current = null, next = null, version = it.version + 1, rebasing = true) }
        val job = scope.launch { prepareWindow(gen, offset) }
        job.invokeOnCompletion { activeJobs.remove(job) }
        activeJobs += job
    }

    /** 向后翻页提交(prev 方向)。目标未 GestureReady 或书首 → false(不提交)。 */
    fun goPrev(): Boolean {
        val s = _window.value
        val cur = s.current ?: return false
        val prv = s.prev ?: return false
        if (!cur.gestureReady || !prv.gestureReady) return false
        val curPage = cur.page ?: return false
        val prvPage = prv.page ?: return false
        val gen = generation
        _window.update {
            it.copy(next = cur, current = prv, prev = null, version = it.version + 1, rebasing = true)
        }
        syncPins()
        // 新 prev = prvPage 的前驱(同章或上一章末页)
        val content = contentProvider()
        if (content != null) {
            predecessorSpec(content, prvPage)?.let { launchPrepare(gen, SlotPos.PREV, it) }
        }
        return true
    }

    /** 向前翻页提交(next 方向)。目标未 GestureReady 或书末 → false(不提交)。 */
    fun goNext(): Boolean {
        val s = _window.value
        val cur = s.current ?: return false
        val nxt = s.next ?: return false
        if (!cur.gestureReady || !nxt.gestureReady) return false
        val curPage = cur.page ?: return false
        val nxtPage = nxt.page ?: return false
        val gen = generation
        _window.update {
            it.copy(prev = cur, current = nxt, next = null, version = it.version + 1, rebasing = true)
        }
        syncPins()
        // 新 next = nxtPage 的后继(同章或下一章首页);书末则为 null(空槽)
        val content = contentProvider()
        if (content != null) {
            successorSpec(content, nxtPage)?.let { launchPrepare(gen, SlotPos.NEXT, it) }
        }
        return true
    }

    /** Pager 完成无动画归位(rebase 事务结束):开放新手势。 */
    fun markRebaseComplete() {
        _window.update { it.copy(rebasing = false) }
    }

    // ---------- 窗口构建 ----------

    private suspend fun prepareWindow(gen: Int, offset: Int) {
        val content = contentProvider() ?: return
        if (config == null || measurer == null) return
        val ci = content.chapterIndexFor(offset)
        val page = computePage(content, PageSpec.Containing(ci, offset)) ?: return
        if (gen != generation) return
        pageCache.put(page)
        updateWindow { it.copy(current = WindowSlot(page.key, PageState.GestureReady(page))) }
        syncPins()
        // 邻居预取:next 高优先级,prev 次之(缓存优先,缺失才重放)
        successorSpec(content, page)?.let { launchPrepare(gen, SlotPos.NEXT, it) }
        predecessorSpec(content, page)?.let { launchPrepare(gen, SlotPos.PREV, it) }
    }

    /**
     * 启动一个页面准备任务。[slot] 非空时写入对应槽位(先置占位,完成时替换);
     * 为 null 时仅预热页面缓存(下下页低优先级预取)。同 gen 同规格任务合并。
     *
     * [prefetch] 只有槽位任务才继续预取后继(窗口 = 当前/前/后 + 最多下下页一页);
     * 缓存预热任务不再预取,防止沿章链式预计算整章。
     */
    private fun launchPrepare(gen: Int, slot: SlotPos?, spec: PageSpec, prefetch: Boolean = slot != null) {
        val flightKey = "$gen|${slot ?: "cache"}|${spec.tag}"
        if (inFlight.containsKey(flightKey)) return
        if (slot != null) {
            updateWindow { w ->
                val placeholder = WindowSlot(null, PageState.LoadingContent)
                when (slot) {
                    SlotPos.PREV -> w.copy(prev = placeholder)
                    SlotPos.CURRENT -> w.copy(current = placeholder)
                    SlotPos.NEXT -> w.copy(next = placeholder)
                }
            }
        }
        val launchVersion = _window.value.version
        val job = scope.launch {
            try {
                val content = contentProvider() ?: return@launch
                val page = computePage(content, spec) ?: return@launch
                if (gen != generation) return@launch
                pageCache.put(page)
                if (slot != null) {
                    updateWindow { w ->
                        // 窗口已再次提交/重建:丢弃本次结果(旧 generation 之外的晚到任务)
                        if (w.version != launchVersion) return@updateWindow w
                        val ready = WindowSlot(page.key, PageState.GestureReady(page))
                        when (slot) {
                            SlotPos.PREV -> w.copy(prev = ready)
                            SlotPos.CURRENT -> w.copy(current = ready)
                            SlotPos.NEXT -> w.copy(next = ready)
                        }
                    }
                    syncPins()
                }
                // 下下页低优先级预取(仅缓存;章末/书末自然停止;不链式)
                if (prefetch) {
                    successorSpec(content, page)?.let { succ ->
                        launchPrepare(gen, null, succ, prefetch = false)
                    }
                }
            } finally {
                inFlight.remove(flightKey)
            }
        }
        inFlight[flightKey] = job
        activeJobs += job
        job.invokeOnCompletion { activeJobs.remove(job) }
    }

    // ---------- 页面解算(全部复用正向算法) ----------

    private suspend fun computePage(content: ReaderContent, spec: PageSpec): PageContent? {
        val cfg = config ?: return null
        val meas = measurer ?: return null
        val rev = content.bookRevision
        val ch = withContext(Dispatchers.Default) { content.chapter(spec.ci) }
        if (ch.chapterIndex != spec.ci) return null
        return withContext(Dispatchers.Main.immediate) {
            when (spec) {
                is PageSpec.Containing ->
                    paginator.pageContaining(rev, ch, spec.offset, cfg, meas, blockLayouts)
                is PageSpec.FirstOf ->
                    (paginator.nextPage(rev, ch, paginator.startCursor(), cfg, meas, blockLayouts)
                        as? PageResult.Success)?.page
                is PageSpec.LastOf ->
                    paginator.lastPageOfChapter(rev, ch, cfg, meas, blockLayouts)
                is PageSpec.AfterOf -> {
                    // 章首重放到起点页,再正向生成一页(游标衔接,不重排)
                    var cursor = paginator.startCursor()
                    var result: PageContent? = null
                    var found = false
                    while (!found) {
                        val r = paginator.nextPage(rev, ch, cursor, cfg, meas, blockLayouts)
                            as? PageResult.Success ?: break
                        if (r.page.startCharOffset == spec.pageStart) {
                            result = (paginator.nextPage(rev, ch, r.nextCursor, cfg, meas, blockLayouts)
                                as? PageResult.Success)?.page
                            found = true
                        }
                        cursor = r.nextCursor
                    }
                    result
                }
            }
        }
    }

    /** 页的后继规格:同章下一页 → 下一章首页 → null(书末)。 */
    private fun successorSpec(content: ReaderContent, page: PageContent): PageSpec? {
        val ch = content.chapter(page.chapterIndex)
        return if (page.endCharOffset < ch.endCharOffset) {
            PageSpec.AfterOf(page.chapterIndex, page.startCharOffset)
        } else if (page.chapterIndex + 1 < content.chapterCount) {
            PageSpec.FirstOf(page.chapterIndex + 1)
        } else {
            null
        }
    }

    /** 页的前驱规格:同章上一页 → 上一章末页 → null(书首)。 */
    private fun predecessorSpec(content: ReaderContent, page: PageContent): PageSpec? {
        val chStart = content.chapterStart(page.chapterIndex)
        return if (page.startCharOffset > chStart) {
            PageSpec.Containing(page.chapterIndex, page.startCharOffset - 1)
        } else if (page.chapterIndex - 1 >= 0) {
            PageSpec.LastOf(page.chapterIndex - 1)
        } else {
            null
        }
    }

    // ---------- 工具 ----------

    private inline fun updateWindow(block: (WindowSnapshot) -> WindowSnapshot) {
        _window.update(block)
    }

    /** 钉选同步:窗口三槽高优先级保留,窗口外钉选撤销。 */
    private fun syncPins() {
        val w = _window.value
        val desired = listOfNotNull(w.prev?.key, w.current?.key, w.next?.key).toSet()
        for (k in pinnedKeys - desired) pageCache.unpin(k)
        for (k in desired - pinnedKeys) pageCache.pin(k)
        pinnedKeys.clear()
        pinnedKeys += desired
    }

    private fun cancelAll() {
        activeJobs.forEach { it.cancel() }
        activeJobs.clear()
        inFlight.clear()
    }
}