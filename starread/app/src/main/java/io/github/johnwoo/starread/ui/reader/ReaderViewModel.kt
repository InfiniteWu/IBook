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
    /** 每页字符数,由 UI 依据窗口尺寸/字号注入。 */
    val charsPerPage: Int = 0,
    val chapters: List<ChapterPos> = emptyList(),
    val chapterIndex: Int = 0,
    val pageIndex: Int = 0,
    val percent: Float = 0f,
    val bookmarks: List<Bookmark> = emptyList(),
    val searchResults: List<SearchHit> = emptyList(),
)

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
                val mapper = FormatOffsetMapper(oldText, newText)
                val s = _state.value
                val oldOffset = if (s.charsPerPage > 0 && s.textLength > 0) {
                    (chapterStart(s.chapterIndex).toInt() + s.pageIndex * s.charsPerPage).coerceIn(0, oldLen)
                } else {
                    (s.percent * oldLen).toInt().coerceIn(0, oldLen)
                }
                // 目录:在新坐标系下整体重建
                tocDao.clearForBook(bookId)
                tocDao.insertAll(
                    tocGenerator.generate(newText).mapIndexed { i, c ->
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
    private var text: String = ""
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
                    epub.text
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

    /** UI 注入:窗口尺寸变化/字号变化 → 重新分页,保持当前字符位置。 */
    fun setCharsPerPage(charsPerPage: Int) {
        if (charsPerPage <= 0) return
        val s = _state.value
        if (s.charsPerPage == charsPerPage) return
        // 优先消费暂存的恢复位置;否则以当前页起点为锚(旧页宽换算字符偏移)
        val pending = pendingJumpOffset
        pendingJumpOffset = null
        val anchor = pending
            ?: positioning?.anchorOf(s.chapterIndex, s.pageIndex, s.charsPerPage)
            ?: 0
        _state.update { it.copy(charsPerPage = charsPerPage) }
        jumpTo(anchor)
    }

    private fun chapterStart(index: Int): Long = positioning?.chapterStart(index) ?: 0L

    /** 跳转到全局字符偏移(目录跳转/书签/进度恢复共用)。 */
    fun jumpTo(offset: Int) {
        val s = _state.value
        val pos = positioning?.positionFor(offset, s.charsPerPage)
        if (pos == null) {
            // 分页参数未就绪(首帧前):暂存,待 setCharsPerPage 消费,不得丢弃
            pendingJumpOffset = offset
            return
        }
        pendingJumpOffset = null
        _state.update {
            it.copy(
                chapterIndex = pos.chapterIndex,
                pageIndex = pos.pageIndex,
                percent = pos.percent,
            )
        }
        persistProgress(pos.charOffset)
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
        val charOffset = chapterStart(s.chapterIndex).toInt() + page * s.charsPerPage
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
        if (s.charsPerPage <= 0) return emptyList()
        val start = (chapterStart(s.chapterIndex).toInt() + page * s.charsPerPage)
            .coerceIn(0, text.length)
        val end = (start + s.charsPerPage).coerceIn(0, text.length)
        val slice = text.substring(start, end)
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
        if (s.charsPerPage <= 0) return
        val charOffset = chapterStart(s.chapterIndex).toInt() + s.pageIndex * s.charsPerPage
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
                        val at = text.indexOf(query, from, ignoreCase = true)
                        if (at < 0) break
                        val ctxStart = maxOf(0, at - 20)
                        val ctxEnd = minOf(text.length, at + query.length + 20)
                        found += SearchHit(at, text.substring(ctxStart, ctxEnd).replace("\n", " "))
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
        if (bookId > 0 && s.charsPerPage > 0 && s.textLength > 0) {
            val charOffset = chapterStart(s.chapterIndex).toInt() + s.pageIndex * s.charsPerPage
            cleanupScope.launch {
                bookDao.updateProgress(bookId, charOffset.toLong(), s.percent)
            }
        }
    }
}