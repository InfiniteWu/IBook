package io.github.johnwoo.starread.ui.reader

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.room.withTransaction
import io.github.johnwoo.starread.data.db.BookDao
import io.github.johnwoo.starread.data.db.BookmarkDao
import io.github.johnwoo.starread.data.db.StarReadDatabase
import io.github.johnwoo.starread.data.db.TocDao
import io.github.johnwoo.starread.data.epub.EpubParser
import io.github.johnwoo.starread.data.entity.Bookmark
import io.github.johnwoo.starread.data.entity.TocEntry
import io.github.johnwoo.starread.data.progress.ReadingProgressSaver
import io.github.johnwoo.starread.data.settings.SettingsRepository
import io.github.johnwoo.starread.data.settings.ThemeMode
import io.github.johnwoo.starread.data.text.FormatOffsetMapper
import io.github.johnwoo.starread.data.text.SingleChunkTextContent
import io.github.johnwoo.starread.data.text.TextContent
import io.github.johnwoo.starread.data.text.TextLoader
import io.github.johnwoo.starread.data.text.TocGenerator
import io.github.johnwoo.starread.data.text.uriStableName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException
import javax.inject.Inject

data class SearchHit(val offset: Int, val context: String)

/** 页内渲染段:文本或 EPUB 插图(路径缺失时渲染为占位文字)。 */
data class ReaderSegment(val isImage: Boolean, val content: String)

data class ReaderUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val title: String = "",
    val textLength: Int = 0,
    /** 当前章页数(0 = 分页参数未就绪,UI 应显示加载态);Pager 另有前后哨兵页。 */
    val pageCount: Int = 0,
    val chapters: List<ChapterPos> = emptyList(),
    val chapterIndex: Int = 0,
    val pageIndex: Int = 0,
    val percent: Float = 0f,
    val bookmarks: List<Bookmark> = emptyList(),
    val searchResults: List<SearchHit> = emptyList(),
)

/**
 * 分页版式:由 UI 在布局测量后注入(px 口径,已含系统 fontScale)。
 * 变化即触发全部分章计划失效重算。
 */
data class PageMetrics(
    val widthPx: Float,
    val heightPx: Float,
    /** 单字实际像素宽(已含 fontScale,UI 侧经 Density 换算)。等宽回退用。 */
    val fontSizePx: Float,
    /** 单行实际像素高(fontSize × lineHeight × fontScale)。行数预算 = heightPx / lineHeightPx。 */
    val lineHeightPx: Float,
    val fontSizeSp: Float,
    val lineHeightMultiplier: Float,
) {
    /** 每页行数:整除截断(天然留 <1 行余量),至少 2 行。 */
    val linesPerPage: Int get() = (heightPx / lineHeightPx).toInt().coerceAtLeast(2)
}

@HiltViewModel
class ReaderViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    savedStateHandle: SavedStateHandle,
    private val bookDao: BookDao,
    private val tocDao: TocDao,
    private val bookmarkDao: BookmarkDao,
    private val database: StarReadDatabase,
    private val textLoader: TextLoader,
    private val tocGenerator: TocGenerator,
    private val settingsRepository: SettingsRepository,
    private val progressSaver: ReadingProgressSaver,
) : ViewModel() {

    val settings: StateFlow<io.github.johnwoo.starread.data.settings.AppSettings> =
        settingsRepository.settings.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            io.github.johnwoo.starread.data.settings.AppSettings(),
        )

    // ---------- 单次阅读时长(仅内存:前台累计,退出本书即汇总清零;不落库、不采集) ----------

    private var sessionElapsedMs = 0L
    private var sessionStartElapsed = -1L
    private val _sessionSeconds = MutableStateFlow(0L)
    val sessionSeconds: StateFlow<Long> = _sessionSeconds.asStateFlow()

    /** 阅读页可见时开表。 */
    fun startSession() {
        if (bookId <= 0 || sessionStartElapsed >= 0) return
        sessionStartElapsed = android.os.SystemClock.elapsedRealtime()
    }

    /** 停表(熄屏/切后台/离页),累计有效时长。 */
    fun pauseSession() {
        if (sessionStartElapsed < 0) return
        sessionElapsedMs += android.os.SystemClock.elapsedRealtime() - sessionStartElapsed
        sessionStartElapsed = -1L
        _sessionSeconds.value = sessionElapsedMs / 1000
    }

    /** 结束本次阅读,返回本次秒数并清零。 */
    fun finishSession(): Long {
        pauseSession()
        val seconds = sessionElapsedMs / 1000
        sessionElapsedMs = 0L
        sessionStartElapsed = -1L
        _sessionSeconds.value = 0L
        return seconds
    }

    init {
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                val start = sessionStartElapsed
                if (start >= 0) {
                    _sessionSeconds.value =
                        (sessionElapsedMs + android.os.SystemClock.elapsedRealtime() - start) / 1_000
                }
            }
        }
    }

    fun setFontSize(sp: Int) {
        viewModelScope.launch { settingsRepository.setFontSize(sp) }
    }

    fun setLineHeight(multiplier: Float) {
        viewModelScope.launch { settingsRepository.setLineHeight(multiplier) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setBrightness(value: Float) {
        viewModelScope.launch { settingsRepository.setBrightness(value) }
    }

    fun setPaperTint(tint: io.github.johnwoo.starread.data.settings.PaperTint) {
        viewModelScope.launch { settingsRepository.setPaperTint(tint) }
    }

    fun setSmartFormat(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setSmartFormat(enabled) }
    }

    /** 阅读页智能排版开关入口:全局口径与当前书在同一次成功切换后一并落地。 */
    fun onSmartFormatToggled(enabled: Boolean) = switchSmartFormat(enabled)

    /** 书目定位列表(无目录合成「正文开头」;有目录首章归零,避免 1 页前置短章卡住翻页)。 */
    private fun buildChapters(entries: List<TocEntry>): List<ChapterPos> = buildReaderChapters(entries)

    /** 事务外预计算好的新坐标系数据。 */
    private data class PreparedSwitch(
        val newText: TextContent,
        val toc: List<TocEntry>,
        /** (bookmarkId, 新字符偏移);百分比在事务内按新文本长度统一重算。 */
        val bookmarks: List<Pair<Long, Int>>,
        val newOffset: Int,
    )

    /**
     * 单书排版切换落地:重排文本 → 新坐标系目录 → 锚点法映射阅读位置与书签。
     *
     * 两阶段加固:
     * 1) 事务外完成全部 IO/CPU 重计算(离开 Main,避免拖动设置时卡顿);
     * 2) 单个 Room 事务落地目录/书签/书目 smartFormat;
     * 3) 只有事务成功后才更新全局口径与内存状态。
     * 中途异常或取消时数据库只保留旧版本或完整新版本,全局口径不提前漂移。
     */
    private fun switchSmartFormat(enabled: Boolean) {
        viewModelScope.launch {
            val book = bookDao.getById(bookId) ?: return@launch
            if (book.smartFormat == enabled) {
                settingsRepository.setSmartFormat(enabled)
                return@launch
            }
            val oldText = text
            val oldLen = oldText.length
            _state.update { it.copy(loading = true, error = null) }
            try {
                if (book.format == "epub") {
                    // EPUB 不经排版管线,仅记录书目口径与全局口径
                    withContext(Dispatchers.IO) {
                        database.withTransaction { bookDao.setSmartFormat(bookId, enabled) }
                    }
                    settingsRepository.setSmartFormat(enabled)
                    _state.update { it.copy(loading = false) }
                    return@launch
                }
                val s = _state.value
                val oldOffset = if (s.pageCount > 0 && s.textLength > 0) {
                    pageStart(s.chapterIndex, s.pageIndex).coerceIn(0, oldLen)
                } else {
                    (s.percent * oldLen).toInt().coerceIn(0, oldLen)
                }
                val prepared = withContext(Dispatchers.Default) {
                    val newText = textLoader.load(android.net.Uri.parse(book.uri), enabled).text
                    val mapper = FormatOffsetMapper(oldText.toString(), newText.toString())
                    val newToc = tocGenerator.generate(newText.toString()).mapIndexed { i, c ->
                        TocEntry(bookId = bookId, title = c.title, charOffset = c.charOffset, ord = i)
                    }
                    // 书签:锚点逐个找回,找不到按百分比兜底
                    val mappedBookmarks = bookmarkDao.getForBook(bookId).map { bm ->
                        val mapped = (mapper.mapOffset(bm.charOffset.toInt())
                            ?: (bm.percent * newText.length).toInt()).coerceIn(0, newText.length)
                        bm.id to mapped
                    }
                    val newOffset = (mapper.mapOffset(oldOffset)
                        ?: if (oldLen > 0) (oldOffset.toDouble() / oldLen * newText.length).toInt() else 0
                        ).coerceIn(0, newText.length)
                    PreparedSwitch(newText, newToc, mappedBookmarks, newOffset)
                }
                withContext(Dispatchers.IO) {
                    database.withTransaction {
                        tocDao.clearForBook(bookId)
                        tocDao.insertAll(prepared.toc)
                        prepared.bookmarks.forEach { (id, mapped) ->
                            bookmarkDao.updateOffset(
                                id = id,
                                charOffset = mapped.toLong(),
                                percent = if (prepared.newText.isNotEmpty()) {
                                    mapped.toFloat() / prepared.newText.length
                                } else 0f,
                            )
                        }
                        bookDao.setSmartFormat(bookId, enabled)
                    }
                }
                // 事务成功后再改全局口径:避免本书切换失败时全局设置先行漂移
                settingsRepository.setSmartFormat(enabled)
                text = prepared.newText
                val chapterList = buildChapters(tocDao.getForBook(bookId))
                positioning = ReaderPositioning(chapterList, prepared.newText.length)
                _state.update {
                    it.copy(loading = false, textLength = prepared.newText.length, chapters = chapterList)
                }
                jumpTo(prepared.newOffset)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "切换排版失败") }
            }
        }
    }

    fun setRestMinutes(minutes: Int) {
        viewModelScope.launch { settingsRepository.setRestMinutes(minutes) }
    }

    // ---------- 耳机线控翻页 ----------

    private val _pageCommands = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 4)

    /** +1 下一页 / -1 上一页(线控按钮注入)。 */
    val pageCommands: kotlinx.coroutines.flow.Flow<Int> = _pageCommands

    fun sendPageCommand(delta: Int) {
        _pageCommands.tryEmit(delta)
    }

    private var bookId: Long = -1L
    private var text: TextContent = SingleChunkTextContent("")

    /** 分页版式(UI 注入);null = 尚未测量。 */
    private var metrics: PageMetrics? = null

    /** 真实文本测量器;null = 等宽估算回退。 */
    private var measurer: ComposeTextMeasurer? = null

    /** 章索引 → 分页计划(metrics/measurer 变化即清空)。 */
    private val plans = mutableMapOf<Int, PlannedChapter>()
    /** EPUB 插图目录(null = TXT 或无图)。 */
    private var imageDir: File? = null

    /** EPUB 插图索引:占位符 N → 落盘文件(load 时一次构建,组合期零磁盘 IO)。 */
    private var imageIndex: Map<Int, File> = emptyMap()

    /** 章节/页/偏移解算器(load 完成后非空)。 */
    private var positioning: ReaderPositioning? = null

    /**
     * 待消费的跳转偏移:分页参数(charsPerPage)尚未就绪时暂存目标位置,
     * 首次 setCharsPerPage 时消费。修复「重开书回到第 0 页」:
     * 旧实现在 charsPerPage=0 时直接丢弃恢复进度。
     */
    private var pendingJumpOffset: Int? = null

    /** 全文搜索任务:新查询取消旧任务,避免过期结果覆盖新结果。 */
    private var searchJob: Job? = null

    private companion object {
        /** 参与全文测量规划的章长度上限;超限退回等宽估算,防超长章主线程卡顿。 */
        /**
         * 全文测量的章节长度上限。
         *
         * 2026-12-25 Note 8 事故:62,938 字的无章节 TXT 落入等宽回退,
         * 该路径假设「每行塞满全角字符」,无视段落行尾浪费与避头禁则
         * (「」？,。会把整行挤短),实际行数超预算 → 页底截断。
         * 测量路径(逐页真实排版)代价 ~1ms/页,25 万字 ~400 页一次性
         * 尚可接受;等宽回退只留给真正的怪物文件。
         */
        const val MAX_MEASURED_CHARS = 250_000
    }

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    init {
        bookId = savedStateHandle.get<Long>("bookId") ?: -1L
        load()
    }

    private fun load() {
        viewModelScope.launch {
            val book = bookDao.getById(bookId)
            if (book == null) {
                _state.update { it.copy(loading = false, error = "书籍不存在") }
                return@launch
            }
            try {
                text = if (book.format == "epub") {
                    val epub = textLoader.loadEpub(android.net.Uri.parse(book.uri))
                    imageDir = epub.imageDir
                    imageIndex = buildImageIndex(epub.imageDir)
                    SingleChunkTextContent(epub.text)
                } else {
                    textLoader.load(android.net.Uri.parse(book.uri), book.smartFormat).text
                }
                val entries = tocDao.getForBook(bookId)
                val chapters = buildChapters(entries)
                positioning = ReaderPositioning(chapters, text.length)
                _state.update {
                    it.copy(
                        loading = false,
                        title = book.title,
                        textLength = text.length,
                        chapters = chapters,
                    )
                }
                observeBookmarks(bookId)
                // 恢复进度:charsPerPage 未就绪时由 jumpTo 暂存到 pendingJumpOffset
                jumpTo(book.lastCharOffset.toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 授权被系统回收时立即落 uriValid=false,返回书架即出现「!」重授权入口
                if (e is SecurityException || e.message?.contains("文件授权已失效") == true) {
                    runCatching { bookDao.setUriValid(bookId, false) }
                }
                _state.update { it.copy(loading = false, error = e.message ?: "加载失败") }
            }
        }
    }

    /** EPUB 插图索引:img_NNN.ext → File。目录缺失/为空时返回空 Map。 */
    private fun buildImageIndex(dir: File?): Map<Int, File> {
        dir ?: return emptyMap()
        val files = dir.listFiles() ?: return emptyMap()
        val map = HashMap<Int, File>(files.size)
        val pattern = Regex("img_(\\d+)\\.[A-Za-z0-9]+")
        for (f in files) {
            pattern.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()?.let { map[it] = f }
        }
        return map
    }

    private fun observeBookmarks(bookId: Long) {
        viewModelScope.launch {
            bookmarkDao.observeForBook(bookId).collect { list ->
                _state.update { it.copy(bookmarks = list) }
            }
        }
    }

    /**
     * UI 注入:版式参数变化 → 仅当前章分页计划作废,按当前页起点锚定重算。
     */
    fun setPageMetrics(metrics: PageMetrics) {
        if (metrics == this.metrics) return
        val s = _state.value
        android.util.Log.d(
            "StarRead",
            "setPageMetrics: h ${this.metrics?.heightPx} -> ${metrics.heightPx} " +
                "(w ${this.metrics?.widthPx} -> ${metrics.widthPx}) " +
                "font ${this.metrics?.fontSizeSp} -> ${metrics.fontSizeSp} " +
                "at chapter=${s.chapterIndex} page=${s.pageIndex}",
        )
        val anchor = pendingJumpOffset
            ?: plans[s.chapterIndex]?.starts?.getOrNull(s.pageIndex)
        this.metrics = metrics
        plans.clear()
        if (positioning == null) return
        if (anchor != null) jumpTo(anchor) else updatePageCount()
    }

    /** Composition 侧注入真实测量器(rememberTextMeasurer 适配)。未注入时退化为等宽估算。 */
    fun attachMeasurer(measurer: ComposeTextMeasurer) {
        if (this.measurer === measurer) return
        this.measurer = measurer
        plans.clear()
        if (positioning == null) return
        val pending = pendingJumpOffset
        if (pending != null) jumpTo(pending) else updatePageCount()
    }

    private fun updatePageCount() {
        if (positioning == null) return
        _state.update { it.copy(pageCount = ensurePlan(it.chapterIndex).pageCount) }
    }

    /** 一章的分页计划:绝对页起点(升序,首个 = 章起点)。 */
    private data class PlannedChapter(val pageCount: Int, val starts: IntArray) {

        /** offset 所在页:最后一个 start ≤ offset 的页。 */
        fun pageIndexOf(offset: Int): Int {
            var lo = 0
            var hi = starts.size - 1
            var best = 0
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                if (starts[mid] <= offset) {
                    best = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return best
        }
    }

    private fun ensurePlan(chapterIndex: Int): PlannedChapter {
        plans[chapterIndex]?.let { return it }
        val positioning = positioning
            ?: return PlannedChapter(1, intArrayOf(0))
        val start = positioning.chapterStart(chapterIndex).toInt()
        val end = positioning.chapterEnd(chapterIndex)
        val len = (end - start).coerceAtLeast(0)
        val m = metrics
        val meas = measurer
        val path: String
        val starts: IntArray = when {
            len == 0 -> { path = "empty"; intArrayOf(start) }
            m == null || meas == null -> { path = "pending"; intArrayOf(start) }
            len > MAX_MEASURED_CHARS -> { path = "uniform"; uniformStarts(start, len, m) }
            else -> {
                path = "measured"
                val rel = io.github.johnwoo.starread.pagination.PagePlanner.planChapter(
                    text.subSequence(start, end).toString(),
                    m.widthPx,
                    m.heightPx,
                    io.github.johnwoo.starread.pagination.TextMeasurer.Style(
                        fontSizeSp = m.fontSizeSp,
                        lineHeightMultiplier = m.lineHeightMultiplier,
                    ),
                    meas,
                )
                IntArray(rel.size) { start + rel[it] }
            }
        }
        android.util.Log.d(
            "StarRead",
            "plan ch=$chapterIndex path=$path len=$len budget=${m?.widthPx}x${m?.heightPx} " +
                "-> pages=${starts.size}",
        )
        val plan = PlannedChapter(starts.size, starts)
        plans[chapterIndex] = plan
        return plan
    }

    /**
     * 等宽回退:charsPerLine × linesPerPage(与旧 ReaderScreen 公式一致)。
     * 只作怪物文件兜底;常规章一律走真实测量路径。
     */
    private fun uniformStarts(start: Int, len: Int, m: PageMetrics): IntArray {
        val charsPerLine = (m.widthPx / m.fontSizePx).toInt().coerceAtLeast(1)
        val charsPerPage = (charsPerLine * m.linesPerPage * 0.95f).toInt().coerceAtLeast(1)
        val pages = (len + charsPerPage - 1) / charsPerPage
        return IntArray(pages) { start + it * charsPerPage }
    }

    /** 章内某页的起点偏移;计划缺失时回退章起点。 */
    private fun pageStart(chapter: Int, page: Int): Int =
        plans[chapter]?.starts?.getOrNull(page) ?: chapterStart(chapter).toInt()

    private fun chapterStart(index: Int): Long = positioning?.chapterStart(index) ?: 0L

    /** 跳转到全局字符偏移(目录跳转/书签/进度恢复共用),落位到所在章的页。 */
    fun jumpTo(offset: Int) {
        val pos = positioning
        val m = metrics
        if (pos == null || m == null || pos.textLength <= 0) {
            pendingJumpOffset = offset
            return
        }
        val safe = offset.coerceIn(0, pos.textLength - 1)
        val chapterIndex = pos.chapterIndexFor(safe)
        val plan = ensurePlan(chapterIndex)
        val pageIndex = plan.pageIndexOf(safe)
        val charOffset = plan.starts[pageIndex]
        pendingJumpOffset = null
        _state.update {
            it.copy(
                chapterIndex = chapterIndex,
                pageIndex = pageIndex,
                percent = charOffset.toFloat() / pos.textLength,
                pageCount = plan.pageCount,
            )
        }
        persistProgress(charOffset, force = true)
    }

    /**
     * Pager 落位回调(含前后哨兵页):
     * - 哨兵以外的页:当前章内翻页;
     * - 尾部哨兵:下一章存在则按需加载并落其首页,否则留在末页;
     * - 头部哨兵:上一章存在则加载并落其末页,否则留在首页。
     * 语义恒为「翻到下一页/上一页」,不跳过本章任何页面,也不把横滑劫持为跳章。
     */
    fun onPagerPageSelected(pagerPage: Int) {
        val s = _state.value
        val n = s.pageCount
        when {
            n <= 0 -> return
            pagerPage in 1..n -> onPageSelected(pagerPage - 1)
            pagerPage == n + 1 -> goToAdjacentPage(1)
            pagerPage == 0 -> goToAdjacentPage(-1)
        }
    }

    /** 跨章衔接:只按需测量目标章一章,不预计算其他章页数;返回是否成功切章。 */
    internal fun goToAdjacentPage(delta: Int): Boolean {
        val pos = positioning ?: return false
        val target = _state.value.chapterIndex + delta
        if (target !in 0 until pos.chapters.size) return false
        val plan = ensurePlan(target)
        val page = if (delta > 0) 0 else (plan.pageCount - 1).coerceAtLeast(0)
        val charOffset = plan.starts[page]
        pendingJumpOffset = null
        _state.update {
            it.copy(
                chapterIndex = target,
                pageIndex = page,
                pageCount = plan.pageCount,
                percent = if (it.textLength > 0) charOffset.toFloat() / it.textLength else 0f,
            )
        }
        persistProgress(charOffset, force = true)
        return true
    }

    fun onPageSelected(page: Int) {
        val s = _state.value
        if (page == s.pageIndex) return
        _state.update { it.copy(pageIndex = page) }
        val charOffset = pageStart(s.chapterIndex, page)
        _state.update {
            it.copy(percent = if (s.textLength > 0) charOffset.toFloat() / s.textLength else 0f)
        }
        persistProgress(charOffset)
    }

    /**
     * 当前页渲染分段:EPUB 的 \uE000N\uE001 图像占位符拆为 IMAGE 段,
     * content = 图片文件绝对路径(未落盘时为 "missing:N" 由 UI 显示占位)。
     *
     * [s] 必须由调用方传入**可观察的** UiState:pager 内容槽不订阅
     * _state.value(非 snapshot 读取),故状态以参数显式传入,确保
     * charsPerPage/章节变化时内容槽能正确重组。
     */
    fun segmentsFor(s: ReaderUiState, page: Int): List<ReaderSegment> {
        val n = s.pageCount
        if (n <= 0) return emptyList()
        // 前后哨兵页分别复用本章首/末页内容,滑动跨章时不露白
        val interior = when {
            page <= 0 -> 0
            page > n -> n - 1
            else -> page - 1
        }
        val start = pageStart(s.chapterIndex, interior).coerceIn(0, text.length)
        val end = if (interior + 1 < n) {
            pageStart(s.chapterIndex, interior + 1).coerceIn(0, text.length)
        } else {
            minOf(positioning?.chapterEnd(s.chapterIndex)?.toInt() ?: text.length, text.length)
        }
        if (end <= start) return emptyList()
        val slice = text.subSequence(start, end).toString()
        if (imageDir == null) {
            // TXT:占位符即使意外出现也按文本渲染
            return listOf(ReaderSegment(false, slice))
        }
        val segments = mutableListOf<ReaderSegment>()
        val buf = StringBuilder()
        var i = 0
        while (i < slice.length) {
            if (slice[i] == EpubParser.IMG_OPEN) {
                val j = slice.indexOf(EpubParser.IMG_CLOSE, i + 1)
                val rawIdx = if (j > 0) slice.substring(i + 1, j) else null
                val idx = rawIdx?.toIntOrNull()
                if (buf.isNotEmpty()) {
                    segments += ReaderSegment(false, buf.toString())
                    buf.clear()
                }
                segments += ReaderSegment(
                    true,
                    idx?.let { imageIndex[it]?.absolutePath } ?: "missing:${rawIdx ?: "?"}",
                )
                i = if (j > 0) j + 1 else i + 1
            } else {
                buf.append(slice[i])
                i++
            }
        }
        if (buf.isNotEmpty()) segments += ReaderSegment(false, buf.toString())
        return segments
    }

    /** 兼容入口:UI 之外(调试/测试)按当前状态取分段。 */
    fun pageSegments(page: Int): List<ReaderSegment> = segmentsFor(_state.value, page)

    fun goToPercent(percent: Float) {
        val offset = (percent * _state.value.textLength).toInt()
        jumpTo(offset)
    }

    fun addBookmark() {
        val s = _state.value
        if (s.pageCount <= 0) return
        val charOffset = pageStart(s.chapterIndex, s.pageIndex)
        viewModelScope.launch {
            bookmarkDao.insert(
                Bookmark(
                    bookId = bookId,
                    charOffset = charOffset.toLong(),
                    percent = s.percent,
                    label = "书签 @ ${(s.percent * 100).toInt()}%",
                ),
            )
        }
    }

    fun deleteBookmark(id: Long) {
        viewModelScope.launch { bookmarkDao.deleteById(id) }
    }

    /** 全文搜索:取消旧任务 + 全文快照一次拷贝,避免连续输入时旧结果覆盖新结果。 */
    fun search(query: String, limit: Int = 200) {
        searchJob?.cancel()
        if (query.isBlank()) {
            _state.update { it.copy(searchResults = emptyList()) }
            return
        }
        val hay = text.toString() // SingleChunkTextContent 直接返回底层 String,零额外拷贝
        val job = viewModelScope.launch {
            // 全书 indexOf 是 CPU 密集活,放 Default 池,大文件不卡主线程
            val hits = withContext(Dispatchers.Default) {
                val found = mutableListOf<SearchHit>()
                var from = 0
                while (found.size < limit) {
                    val at = hay.indexOf(query, from, ignoreCase = true)
                    if (at < 0) break
                    val ctxStart = maxOf(0, at - 20)
                    val ctxEnd = minOf(hay.length, at + query.length + 20)
                    found += SearchHit(at, hay.substring(ctxStart, ctxEnd).replace("\n", " "))
                    from = at + query.length
                }
                found
            }
            _state.update { it.copy(searchResults = hits) }
        }
        searchJob = job
    }

    /** 进度写库:普通翻页节流;跳转/后台/退页强制立即写;由 Application 级 Saver 串行落库。 */
    private fun persistProgress(charOffset: Int, force: Boolean = false) {
        progressSaver.save(bookId, charOffset, _state.value.percent, force)
    }

    /** 离开页面/切后台时强制保存当前页进度。 */
    fun flushProgress() {
        val s = _state.value
        if (bookId > 0 && s.pageCount > 0 && s.textLength > 0) {
            persistProgress(pageStart(s.chapterIndex, s.pageIndex), force = true)
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        flushProgress()
        super.onCleared()
    }
}