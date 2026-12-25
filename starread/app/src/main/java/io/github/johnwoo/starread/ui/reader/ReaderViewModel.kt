package io.github.johnwoo.starread.ui.reader

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.johnwoo.starread.data.db.BookDao
import io.github.johnwoo.starread.data.db.BookmarkDao
import io.github.johnwoo.starread.data.db.TocDao
import io.github.johnwoo.starread.data.epub.EpubParser
import io.github.johnwoo.starread.data.entity.Bookmark
import io.github.johnwoo.starread.data.entity.TocEntry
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
    /** 当前章页数(0 = 分页参数未就绪,UI 应显示加载态)。 */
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
    private val textLoader: TextLoader,
    private val tocGenerator: TocGenerator,
    private val settingsRepository: SettingsRepository,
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

    /**
     * 阅读页智能排版开关入口(M2:单书实时切换):
     * 更新全局口径(影响后续导入)+ 立即对当前书生效。
     */
    fun onSmartFormatToggled(enabled: Boolean) {
        setSmartFormat(enabled)
        switchSmartFormat(enabled)
    }

    /** 书目定位列表(含虚拟"正文开头"章:无目录或首章不在 0 时,0 → 首章自成一篇)。 */
    private fun buildChapters(entries: List<TocEntry>): List<ChapterPos> = buildList {
        if (entries.isEmpty() || entries.first().charOffset > 0) {
            add(ChapterPos("正文开头", 0))
        }
        entries.forEach { add(ChapterPos(it.title, it.charOffset, it.level)) }
    }

    /**
     * 单书排版切换落地:重排文本 → 新生儿理坐标系目录 → 锚点法映射阅读位置与书签。
     * 失败时恢复可交互状态并提示,不破坏原书籍数据。
     */
    private fun switchSmartFormat(enabled: Boolean) {
        viewModelScope.launch {
            val book = bookDao.getById(bookId) ?: return@launch
            if (book.smartFormat == enabled) return@launch
            val oldText = text
            val oldLen = oldText.length
            _state.update { it.copy(loading = true, error = null) }
            try {
                if (book.format == "epub") {
                    // EPUB 不经排版管线,仅记录书目口径
                    bookDao.setSmartFormat(bookId, enabled)
                    _state.update { it.copy(loading = false) }
                    return@launch
                }
                val newText = textLoader.load(android.net.Uri.parse(book.uri), enabled).text
                val mapper = FormatOffsetMapper(oldText.toString(), newText.toString())
                val s = _state.value
                val oldOffset = if (s.pageCount > 0 && s.textLength > 0) {
                    pageStart(s.chapterIndex, s.pageIndex).coerceIn(0, oldLen)
                } else {
                    (s.percent * oldLen).toInt().coerceIn(0, oldLen)
                }
                // 目录:在新坐标系下整体重建
                tocDao.clearForBook(bookId)
                tocDao.insertAll(
                    tocGenerator.generate(newText.toString()).mapIndexed { i, c ->
                        TocEntry(bookId = bookId, title = c.title, charOffset = c.charOffset, ord = i)
                    },
                )
                // 书签:锚点逐个找回,找不到按百分比兜底,并同步修正百分比
                bookmarkDao.getForBook(bookId).forEach { bm ->
                    val mapped = (mapper.mapOffset(bm.charOffset.toInt())
                        ?: (bm.percent * newText.length).toInt()).coerceIn(0, newText.length)
                    bookmarkDao.updateOffset(
                        id = bm.id,
                        charOffset = mapped.toLong(),
                        percent = if (newText.isNotEmpty()) mapped.toFloat() / newText.length else 0f,
                    )
                }
                bookDao.setSmartFormat(bookId, enabled)
                text = newText
                val chapterList = buildChapters(tocDao.getForBook(bookId))
                positioning = ReaderPositioning(chapterList, newText.length)
                val newOffset = (mapper.mapOffset(oldOffset)
                    ?: if (oldLen > 0) (oldOffset.toDouble() / oldLen * newText.length).toInt() else 0
                    ).coerceIn(0, newText.length)
                _state.update {
                    it.copy(loading = false, textLength = newText.length, chapters = chapterList)
                }
                jumpTo(newOffset)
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

    private var lastProgressSaveAt = 0L
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)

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
     * UI 注入:版式参数变化 → 章节分页计划全部作废、按新参数重算,
     * 阅读位置以「当前页起点」为锚保持不变(与旧 setCharsPerPage 同语义)。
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
            m == null || meas == null -> { path = "pending"; intArrayOf(start) } // 参数未就绪:占位单页,就绪后会重算
            // 超长章(伪一章)不做全文测量:退回等宽估算,避免主线程长卡顿
            len > MAX_MEASURED_CHARS -> { path = "uniform"; uniformStarts(start, len, m) }
            else -> {
                path = "measured"
                val rel = io.github.johnwoo.starread.pagination.PagePlanner.planChapter(
                    text.subSequence(start, end).toString(),
                    m.widthPx,
                    // 高度预算(px):行高/字体自然高度/首尾 padding 全由排版引擎裁决,
                    // 与渲染容器可用高度同口径,不再有「行数 × 配置行高」折算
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
     *
     * 已知的不精确(故只作怪物文件的兜底,常规书一律走测量路径):
     * 段落换行与避头禁则会让实际行数多于估算,页可能溢出。乘 0.95
     * 行尾浪费裕量降低概率(非保证);页底宁可略空不可切字。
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

    /** 跳转到全局字符偏移(目录跳转/书签/进度恢复共用)。 */
    fun jumpTo(offset: Int) {
        val pos = positioning
        val m = metrics
        if (pos == null || m == null || pos.textLength <= 0) {
            // 加载/版式未就绪(首帧前):暂存,待参数到达后消费,不得丢弃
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
        persistProgress(charOffset)
    }

    /** 跨章衔接:跳到上一章/下一章开头(滑动到章边界时由 UI 调用)。 */
    fun jumpToAdjacentChapter(delta: Int) {
        val s = _state.value
        val target = s.chapterIndex + delta
        if (target !in s.chapters.indices) return
        jumpTo(chapterStart(target).toInt())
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
        if (s.pageCount <= 0) return emptyList()
        val start = pageStart(s.chapterIndex, page).coerceIn(0, text.length)
        val end = if (page + 1 < (plans[s.chapterIndex]?.pageCount ?: 0)) {
            (plans[s.chapterIndex]?.starts?.getOrNull(page + 1) ?: text.length).coerceIn(0, text.length)
        } else {
            minOf(
                positioning?.chapterEnd(s.chapterIndex)?.toInt() ?: text.length,
                text.length,
            )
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

    fun search(query: String, limit: Int = 200) {
        viewModelScope.launch {
            // 全书 indexOf 是 CPU 密集活,放 Default 池,大文件不卡主线程
            val hits = withContext(Dispatchers.Default) {
                val found = mutableListOf<SearchHit>()
                if (query.isNotBlank()) {
                    var from = 0
                    while (found.size < limit) {
                        val hay = text.toString()
                        val at = hay.indexOf(query, from, ignoreCase = true)
                        if (at < 0) break
                        val ctxStart = maxOf(0, at - 20)
                        val ctxEnd = minOf(hay.length, at + query.length + 20)
                        found += SearchHit(at, hay.substring(ctxStart, ctxEnd).replace("\n", " "))
                        from = at + query.length
                    }
                }
                found
            }
            _state.update { it.copy(searchResults = hits) }
        }
    }

    /** 节流写库:≥1.5s 才落一次,离开页面时由 clear() 兜底强写。 */
    private fun persistProgress(charOffset: Int) {
        val now = System.currentTimeMillis()
        if (now - lastProgressSaveAt < 1_500) return
        lastProgressSaveAt = now
        viewModelScope.launch {
            bookDao.updateProgress(
                id = bookId,
                charOffset = charOffset.toLong(),
                percent = _state.value.percent,
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        val s = _state.value
        if (bookId > 0 && s.pageCount > 0 && s.textLength > 0) {
            val charOffset = pageStart(s.chapterIndex, s.pageIndex)
            cleanupScope.launch {
                bookDao.updateProgress(bookId, charOffset.toLong(), s.percent)
            }
        }
    }
}