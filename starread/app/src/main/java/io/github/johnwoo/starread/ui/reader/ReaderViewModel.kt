package io.github.johnwoo.starread.ui.reader

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.text.TextMeasurer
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
import io.github.johnwoo.starread.data.entity.Bookmark
import io.github.johnwoo.starread.data.entity.TocEntry
import io.github.johnwoo.starread.data.progress.ReadingProgressSaver
import io.github.johnwoo.starread.data.settings.SettingsRepository
import io.github.johnwoo.starread.data.settings.ThemeMode
import io.github.johnwoo.starread.data.text.FormatOffsetMapper
import io.github.johnwoo.starread.data.text.TextLoader
import io.github.johnwoo.starread.data.text.TocGenerator
import io.github.johnwoo.starread.pagination.PageLayoutConfig
import io.github.johnwoo.starread.pagination.TextLayoutConfig
import io.github.johnwoo.starread.pagination.TextBlock
import io.github.johnwoo.starread.reader.content.ReaderContent
import io.github.johnwoo.starread.reader.scheduler.PageScheduler
import io.github.johnwoo.starread.reader.scheduler.WindowSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException
import javax.inject.Inject

data class SearchHit(val offset: Int, val context: String)

data class ReaderUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val title: String = "",
    val textLength: Int = 0,
    val chapters: List<ChapterPos> = emptyList(),
    /** 当前页所在章(窗口 current 变化时更新;TOC「当前」标记/底栏章题用)。 */
    val chapterIndex: Int = 0,
    val percent: Float = 0f,
    val bookmarks: List<Bookmark> = emptyList(),
    val searchResults: List<SearchHit> = emptyList(),
)

/**
 * 分页版式参数:由 UI 在布局测量后注入(px 口径,已含系统 fontScale)。
 * 变化即触发窗口重锚(按当前页起点,旧 generation 任务全部作废)。
 */
data class ReaderLayoutMetrics(
    val widthPx: Float,
    val heightPx: Float,
    /** 单字实际像素宽(已含 fontScale;textLayoutFingerprint 要素)。 */
    val fontSizePx: Float,
    val fontSizeSp: Float,
    val lineHeightMultiplier: Float,
    /** 图片上下留白(px,每侧):分页预留与渲染 padding 必须同值。 */
    val imagePaddingPx: Float,
    /**
     * 段落间距(px,同页相邻块之间)。块模型剔除片段尾换行(幻影行治理)后,
     * 段间空行不再由文本换行渲染,改由此间距承担;取值 = 一个行高
     * (fontSizePx × lineHeightMultiplier),与旧版「段间一个空行」视觉一致。
     * 分页预留(ChapterPaginator)与渲染(PageView Spacer)必须同值同口径。
     */
    val paragraphSpacingPx: Float,
)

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
        val newText: String,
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
     * 3) 只有事务成功后才更新全局口径、内容层与内存状态,并按新偏移重锚窗口。
     * 中途异常或取消时数据库只保留旧版本或完整新版本,全局口径不提前漂移。
     */
    private fun switchSmartFormat(enabled: Boolean) {
        viewModelScope.launch {
            val book = bookDao.getById(bookId) ?: return@launch
            if (book.smartFormat == enabled) {
                settingsRepository.setSmartFormat(enabled)
                return@launch
            }
            val oldText = fullText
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
                val anchorOffset = scheduler.window.value.currentStartOffset
                val oldOffset = if (anchorOffset != null && oldLen > 0) {
                    anchorOffset.coerceIn(0, oldLen)
                } else {
                    (s.percent * oldLen).toInt().coerceIn(0, oldLen)
                }
                val prepared = withContext(Dispatchers.Default) {
                    val newText = textLoader.load(android.net.Uri.parse(book.uri), enabled).text.toString()
                    val mapper = FormatOffsetMapper(oldText, newText)
                    val newToc = tocGenerator.generate(newText).mapIndexed { i, c ->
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
                fullText = prepared.newText
                val chapterList = buildChapters(tocDao.getForBook(bookId))
                content = buildContent(book, chapterList, prepared.newText)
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

    private val _pageCommands = MutableSharedFlow<Int>(extraBufferCapacity = 4)

    /** +1 下一页 / -1 上一页(线控按钮注入)。 */
    val pageCommands: kotlinx.coroutines.flow.Flow<Int> = _pageCommands

    fun sendPageCommand(delta: Int) {
        _pageCommands.tryEmit(delta)
    }

    // ---------- 内容 / 分页 ----------

    private var bookId: Long = -1L
    private var fullText: String = ""

    /** 内容层(归一化文本 + 目录 + 图片占位符 → ChapterContent);load 完成后非空。 */
    private var content: ReaderContent? = null

    /** EPUB 插图索引:占位符 N → 落盘文件(load 时一次构建)。 */
    private var imageIndex: Map<Int, File> = emptyMap()

    /** 分页调度器:三槽窗口 + 页面准备流水线(改造方案 §4)。 */
    private val scheduler = PageScheduler(viewModelScope)

    /** 三槽窗口快照(UI 直接消费;翻页提交/重锚/预取都经由它)。 */
    val window: StateFlow<WindowSnapshot> = scheduler.window

    /** 已注入的排版配置(null = 版式未就绪,窗口不启动)。 */
    private var layoutCfg: PageLayoutConfig? = null
    private var layoutMeasurer: ComposeLayoutMeasurer? = null
    private var metrics: ReaderLayoutMetrics? = null

    /** Compose 真实测量引擎(Composition 注入);null 时窗口不启动。 */
    private var textMeasurer: TextMeasurer? = null

    /** 待消费的重锚偏移:版式未就绪时暂存目标位置,首次布局注入时消费。 */
    private var pendingAnchorOffset: Int? = null

    /** 初始锚 = 上次持久化进度(load 时读入;版式就绪前的跳转/恢复都落它)。 */
    private var initialAnchor: Int = 0

    /** 下一次进度落库是否强制(跳转/重锚置位;普通翻页节流)。 */
    private var persistForce = false

    /** 全文搜索任务:新查询取消旧任务,避免过期结果覆盖新结果。 */
    private var searchJob: Job? = null

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    init {
        bookId = savedStateHandle.get<Long>("bookId") ?: -1L
        load()
        observeWindow()
    }

    /**
     * 窗口 → 状态/进度同步:current 页变化即更新章索引与百分比并落库。
     * 重锚/翻页提交/预取完成都只改槽位,唯 current 的页身份变化才触发本流。
     */
    private fun observeWindow() {
        viewModelScope.launch {
            scheduler.window
                .distinctUntilChangedBy { it.current?.page?.startCharOffset }
                .collect { snap ->
                    val page = snap.current?.page ?: return@collect
                    val c = content ?: return@collect
                    val ci = c.chapterIndexFor(page.startCharOffset)
                    val pct = if (_state.value.textLength > 0) {
                        page.startCharOffset.toFloat() / _state.value.textLength
                    } else 0f
                    _state.update { it.copy(chapterIndex = ci, percent = pct) }
                    persistProgress(page.startCharOffset, persistForce)
                    persistForce = false
                }
        }
    }

    private fun load() {
        viewModelScope.launch {
            val book = bookDao.getById(bookId)
            if (book == null) {
                _state.update { it.copy(loading = false, error = "书籍不存在") }
                return@launch
            }
            try {
                if (book.format == "epub") {
                    val epub = textLoader.loadEpub(android.net.Uri.parse(book.uri))
                    imageIndex = buildImageIndex(epub.imageDir)
                    fullText = epub.text.toString()
                } else {
                    fullText = textLoader.load(android.net.Uri.parse(book.uri), book.smartFormat).text.toString()
                }
                val entries = tocDao.getForBook(bookId)
                val chapters = buildChapters(entries)
                content = buildContent(book, chapters, fullText)
                initialAnchor = book.lastCharOffset.toInt().coerceIn(0, fullText.length.coerceAtLeast(1))
                _state.update {
                    it.copy(
                        loading = false,
                        title = book.title,
                        textLength = fullText.length,
                        chapters = chapters,
                    )
                }
                observeBookmarks(bookId)
                // 恢复进度:版式未就绪时由 jumpTo 暂存到 pendingAnchorOffset
                jumpTo(book.lastCharOffset.toInt())
                // 关键:UI 的 setLayoutMetrics/attachTextMeasurer 常在 load 完成前执行,
                // 彼时 content == null 导致 applyLayout 提前返回;此处内容就绪后必须补调,
                // 否则版式与测量器再无触发点 → 窗口永不启动、永久 spinner。
                applyLayout()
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

    /** 内容层构建:bookRevision 参与 PageKey/缓存键,内容版本变化即全部失效。 */
    private fun buildContent(book: io.github.johnwoo.starread.data.entity.Book, chapters: List<ChapterPos>, text: String): ReaderContent {
        val positioning = ReaderPositioning(chapters, text.length)
        val rev = if (book.format == "epub") {
            "epub|$bookId|${text.length}|${text.hashCode()}"
        } else {
            "txt|$bookId|${book.smartFormat}|${text.length}|${text.hashCode()}"
        }
        return ReaderContent(
            bookRevision = rev,
            fullText = text,
            positioning = positioning,
            imageSource = { idx -> imageIndex[idx]?.absolutePath },
            imageDimensions = { idx -> readImageDims(idx) },
        )
    }

    /** 图片头读取(inJustDecodeBounds,不解码像素);在调度器的 Default 线程调用。 */
    private fun readImageDims(idx: Int): Pair<Int, Int>? {
        val f = imageIndex[idx] ?: return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return runCatching {
            BitmapFactory.decodeFile(f.absolutePath, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }.getOrNull()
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

    /** Composition 注入真实测量引擎(rememberTextMeasurer)。与版式参数齐备后启动窗口。 */
    fun attachTextMeasurer(measurer: TextMeasurer) {
        if (textMeasurer === measurer) return
        textMeasurer = measurer
        applyLayout()
    }

    /** UI 注入版式参数:首次 → 启动窗口(按 pending/初始锚重锚);变化 → 按当前页起点重锚。 */
    fun setLayoutMetrics(metrics: ReaderLayoutMetrics) {
        if (metrics == this.metrics) return
        this.metrics = metrics
        applyLayout()
    }

    /**
     * 布局要素齐备 → 构建配置并交给调度器。
     * 首次:窗口为空,按 pendingAnchor(或初始进度锚)重锚;
     * 后续(字号/行距/宽度变化):updateLayout 按当前页起点重锚,旧 generation 任务作废。
     */
    private fun applyLayout() {
        val c = content ?: return
        val tm = textMeasurer ?: return
        val m = metrics ?: return
        val cfg = PageLayoutConfig(
            widthPx = m.widthPx,
            heightPx = m.heightPx,
            text = TextLayoutConfig(
                widthPx = m.widthPx,
                fontSizeSp = m.fontSizeSp,
                lineHeightMultiplier = m.lineHeightMultiplier,
                fingerprint = "w${m.widthPx}fp${m.fontSizePx}fs${m.fontSizeSp}lh${m.lineHeightMultiplier}v1",
            ),
            fingerprint =
                "h${m.heightPx}g$BOTTOM_GUARD_PX i${m.imagePaddingPx} p${m.paragraphSpacingPx}v1",
            paragraphSpacingPx = m.paragraphSpacingPx,
            bottomGuardPx = BOTTOM_GUARD_PX,
            imagePaddingPx = m.imagePaddingPx,
        )
        val first = layoutCfg == null
        layoutCfg = cfg
        layoutMeasurer = ComposeLayoutMeasurer(tm)
        scheduler.setDependencies { content }
        // 必须先注入 config/measurer:首次分支此前只调 setDependencies + reanchor,
        // 调度器的 config/measurer 一直为 null → prepareWindow 提前返回 → 永久 spinner。
        // updateLayout 在窗口尚无 current 时只注入依赖、不重锚,故首次安全。
        scheduler.updateLayout(cfg, layoutMeasurer!!)
        if (first) {
            val anchor = pendingAnchorOffset
                ?: scheduler.window.value.currentStartOffset
                ?: initialAnchor
            pendingAnchorOffset = null
            scheduler.reanchor(anchor)
        }
    }

    private companion object {
        /** 底部安全边距(px):沿用 PageCut.BOTTOM_GUARD_PX,防压线截行(改造方案迁移)。 */
        const val BOTTOM_GUARD_PX = 4f
    }

    /** 跳转到全局字符偏移(目录跳转/书签/搜索/百分比/进度恢复共用),重锚窗口。 */
    fun jumpTo(offset: Int) {
        val len = fullText.length
        if (len <= 0) return
        val safe = offset.coerceIn(0, len - 1)
        persistForce = true
        if (layoutCfg != null) {
            pendingAnchorOffset = null
            scheduler.reanchor(safe)
        } else {
            pendingAnchorOffset = safe
        }
    }

    fun goToPercent(percent: Float) {
        jumpTo((_state.value.textLength * percent).toInt())
    }

    // ---------- 翻页提交(WindowPager 手势落定/线控调用) ----------

    /** 向前翻页提交:目标槽未 GestureReady 或书末 → false(不提交,Pager 弹回)。 */
    fun commitNextPage(): Boolean = scheduler.goNext()

    /** 向后翻页提交:目标槽未 GestureReady 或书首 → false(不提交,Pager 弹回)。 */
    fun commitPrevPage(): Boolean = scheduler.goPrev()

    /** Pager 完成无动画归位:开放新手势(rebase 事务结束)。 */
    fun markRebaseComplete() = scheduler.markRebaseComplete()

    // ---------- 渲染辅助(窗口槽位消费) ----------

    /** 片段 → 文本块内容(渲染 Text 切片用);章内容未构建/块缺失返回 null。 */
    fun blockTextFor(chapterIndex: Int, blockIndex: Int): String? {
        val ch = content?.peekChapter(chapterIndex) ?: return null
        val block = ch.blocks.getOrNull(blockIndex) as? TextBlock ?: return null
        return block.text
    }

    /** 片段 → 图片落盘路径;null = 资源缺失(UI 渲染占位文字)。 */
    fun imageSourceFor(chapterIndex: Int, blockIndex: Int): String? {
        val ch = content?.peekChapter(chapterIndex) ?: return null
        val block = ch.blocks.getOrNull(blockIndex) as? io.github.johnwoo.starread.pagination.ImageBlock
            ?: return null
        return block.source
    }

    fun addBookmark() {
        val charOffset = scheduler.window.value.currentStartOffset ?: return
        val s = _state.value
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
        val hay = fullText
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
        if (bookId <= 0) return
        progressSaver.save(bookId, charOffset, _state.value.percent, force)
    }

    /** 离开页面/切后台时强制保存当前页进度。 */
    fun flushProgress() {
        val charOffset = scheduler.window.value.currentStartOffset
        if (bookId > 0 && charOffset != null) {
            persistProgress(charOffset, force = true)
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        flushProgress()
        super.onCleared()
    }
}