package io.github.johnwoo.starread.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.johnwoo.starread.data.settings.AppSettings
import io.github.johnwoo.starread.data.settings.ThemeMode
import androidx.compose.ui.text.rememberTextMeasurer

private const val H_PADDING_DP = 24f

// 顶栏/底栏为 overlay 悬浮层,不参与布局;其高度在运行时实测(见 ReaderScreen 的
// onGloballyPositioned),不做任何写死的 dp 预留——设备密度、系统字体缩放、
// 栏内容变化都会被自动适配。工具栏隐藏时保留其预留,翻页计划不随显隐漂移。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    onBack: () -> Unit,
    viewModel: ReaderViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val sessionSeconds by viewModel.sessionSeconds.collectAsStateWithLifecycle()

    // 返回键 = 弹出本次阅读时长汇总,确认后回书架
    var showSessionSummary by remember { mutableStateOf(false) }
    var summarySeconds by remember { mutableLongStateOf(0L) }
    val exitReader = {
        summarySeconds = viewModel.finishSession()
        showSessionSummary = true
    }
    androidx.activity.compose.BackHandler(enabled = !showSessionSummary, onBack = exitReader)

    // 亮度:窗口级 alpha,仅阅读页生效;默认 -1f 跟随系统,离开时恢复系统
    val activity = androidx.activity.compose.LocalActivity.current
    DisposableEffect(activity) {
        onDispose {
            activity?.window?.let { w ->
                w.attributes = w.attributes.apply { screenBrightness = -1f }
            }
        }
    }
    LaunchedEffect(activity, settings.brightness) {
        activity?.window?.let { w ->
            w.attributes = w.attributes.apply { screenBrightness = settings.brightness }
        }
    }

    // 单次阅读计时:可见开表 / 不可见(熄屏、切后台、离页)停表
    val statsLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(statsLifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> viewModel.startSession()
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> viewModel.pauseSession()
                else -> Unit
            }
        }
        statsLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            statsLifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.pauseSession()
        }
    }

    // 耳机线控:阅读页持有活跃 MediaSession(上一曲/下一曲/耳机单键 → 翻页)
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val mediaSession = remember {
        android.support.v4.media.session.MediaSessionCompat(appContext, "StarReadReader").apply {
            setCallback(object : android.support.v4.media.session.MediaSessionCompat.Callback() {
                override fun onSkipToNext() = viewModel.sendPageCommand(1)
                override fun onSkipToPrevious() = viewModel.sendPageCommand(-1)
                override fun onPlay() = viewModel.sendPageCommand(1)
            })
            // 置为"活跃+播放中",否则系统不会把媒体按键路由到本会话
            setPlaybackState(
                android.support.v4.media.session.PlaybackStateCompat.Builder()
                    .setState(android.support.v4.media.session.PlaybackStateCompat.STATE_PLAYING, 0, 1f)
                    .setActions(
                        android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY.or(
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_PAUSE,
                        ).or(android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY_PAUSE)
                            .or(android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_NEXT)
                            .or(android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS),
                    )
                    .build(),
            )
            isActive = true
            io.github.johnwoo.starread.remote.MediaButtonHolder.session = this
        }
    }
    DisposableEffect(mediaSession) {
        onDispose {
            io.github.johnwoo.starread.remote.MediaButtonHolder.session = null
            mediaSession.isActive = false
            mediaSession.release()
        }
    }

    var sheet by remember { mutableStateOf<ReaderSheet?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // 沉浸阅读:工具栏默认隐藏,单击正文中央区域切换显隐
    var chromeVisible by remember { mutableStateOf(false) }

    // 休息提醒:前台累计阅读时长,达阈值弹提醒;离开超 2 分钟视为已休息,计数清零
    // (rememberSaveable:旋转/重建不清零计数、不丢弹窗状态)
    var restElapsedMs by rememberSaveable { mutableLongStateOf(0L) }
    var showRestDialog by rememberSaveable { mutableStateOf(false) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var lastStoppedAt = 0L
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> lastStoppedAt = System.currentTimeMillis()
                androidx.lifecycle.Lifecycle.Event.ON_START ->
                    if (lastStoppedAt > 0 && System.currentTimeMillis() - lastStoppedAt > 120_000) {
                        restElapsedMs = 0L
                    }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(lifecycleOwner, settings.restMinutes) {
        val minutes = settings.restMinutes
        if (minutes <= 0) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                if (!showRestDialog) restElapsedMs += 1_000L
                if (restElapsedMs >= minutes * 60_000L) showRestDialog = true
            }
        }
    }
    if (showRestDialog && settings.restMinutes > 0) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showRestDialog = false; restElapsedMs = 0L },
            title = { Text("该休息一下了") },
            text = { Text("已连续阅读 ${settings.restMinutes} 分钟,望向远处让眼睛放松一下吧。") },
            confirmButton = {
                TextButton(onClick = { showRestDialog = false; restElapsedMs = 0L }) { Text("继续阅读") }
            },
        )
    }

    if (state.loading) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator()
        }
        return
    }
    if (state.error != null) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Text(state.error ?: "")
        }
        return
    }

    val pageCount = state.pageCount
    // 提升到此处以便正文手势检测器引用(章边界翻页)
    val pagerState = rememberPagerState(pageCount = { pageCount })

    // 纸质底色(护眼):米黄/豆绿;FOLLOW 跟随系统主题
    // CARP-Contrast:豆绿由灰绿 #DCE7D2 调淡为柔薄荷 #EDF4E6,拉远与字色的硬对比
    val paperBg = when (settings.paperTint) {
        io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> Color(0xFFF5EFDF)
        io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> Color(0xFFEDF4E6)
        io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> null
    }
    val paperFg = when (settings.paperTint) {
        io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> Color(0xFF403A2F)
        io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> Color(0xFF3C4936)
        io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> LocalContentColor.current
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .then(paperBg?.let { Modifier.background(it) } ?: Modifier)
            .safeDrawingPadding(),
    ) {
        // 版式度量:px + 字号/行距注入 VM,由真实测量引擎生成分页断点
        val density = LocalDensity.current
        // 悬浮顶栏/底栏实测高度(px)。预留**仅在工具栏可见期间生效**:
        // 隐藏即全额归还正文——旧实现隐藏后仍保留实测预留,导致正文上下
        // 挂两条隐形预留带(2026-12-25 Note 8「底部空白高度≈菜单高度」bug)。
        // 可见性切换会触发重排,以当前页起点为锚(VM setPageMetrics 保证)。
        var topBarPx by remember { mutableIntStateOf(0) }
        var bottomBarPx by remember { mutableIntStateOf(0) }
        val reserveTopPx = if (chromeVisible) topBarPx else 0
        val reserveBottomPx = if (chromeVisible) bottomBarPx else 0
        val usableWidthPx = with(density) { (maxWidth - (H_PADDING_DP * 2).dp).toPx() }
        val usableHeightPx = with(density) { maxHeight.toPx() } - reserveTopPx - reserveBottomPx
        val pageMetrics = remember(usableWidthPx, usableHeightPx, settings, density.fontScale) {
            PageMetrics(
                widthPx = usableWidthPx,
                heightPx = usableHeightPx,
                // sp→px 由 Density 换算(自动含系统 fontScale)
                fontSizePx = with(density) { settings.fontSizeSp.sp.toPx() },
                lineHeightPx = with(density) { (settings.fontSizeSp * settings.lineHeight).sp.toPx() },
                fontSizeSp = settings.fontSizeSp.toFloat(),
                lineHeightMultiplier = settings.lineHeight,
            )
        }
        LaunchedEffect(pageMetrics) { viewModel.setPageMetrics(pageMetrics) }

        // 真实测量引擎(Compose TextMeasurer):未注入前 VM 以等宽估算回退,不白屏
        val textMeasurer = rememberTextMeasurer()
        LaunchedEffect(textMeasurer, density) {
            viewModel.attachMeasurer(ComposeTextMeasurer(textMeasurer, density))
        }

        // 分页未就绪(pageCount=0)时先显示加载指示,让 pager 首次组合即有页可渲。
        if (state.pageCount <= 0) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator()
            }
            return@BoxWithConstraints
        }

        Box(Modifier.fillMaxSize()) {
            // 顶栏:overlay 悬浮层(不参与布局);高度实测回填 topBarPx 作为正文预留
            AnimatedVisibility(
                visible = chromeVisible,
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .onGloballyPositioned { topBarPx = it.size.height },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = exitReader) { Text("←", style = MaterialTheme.typography.titleLarge, color = paperFg) }
                    Text(
                        state.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = paperFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text("${(state.percent * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = paperFg)
                }
            }

            Box(
                Modifier
                    .fillMaxSize()
                    // 被动监听手势(不消费事件,pager 滑动不受影响):
                    // ① 按下未拖动抬起 = 切换工具栏显隐(边缘 20% 不响应)
                    // ② 横向大距离滑动到章边界 = 上一章/下一章
                    .pointerInput(pageCount) {
                        val slop = viewConfiguration.touchSlop
                        val chapterEdgePx = 200f
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var dragged = false
                            var endX = down.position.x
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.first()
                                endX = change.position.x
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (dx * dx + dy * dy > slop * slop) dragged = true
                                if (!change.pressed) break
                            }
                            val netX = endX - down.position.x
                            when {
                                !dragged &&
                                    down.position.x in size.width * 0.2f..size.width * 0.8f ->
                                    chromeVisible = !chromeVisible
                                dragged && netX < -chapterEdgePx &&
                                    pagerState.currentPage >= pageCount - 1 ->
                                    viewModel.jumpToAdjacentChapter(1)
                                dragged && netX > chapterEdgePx &&
                                    pagerState.currentPage == 0 ->
                                    viewModel.jumpToAdjacentChapter(-1)
                            }
                        }
                    },
            ) {
                // VM → pager(外部跳转)
                LaunchedEffect(state.chapterIndex, state.pageIndex) {
                    val target = state.pageIndex.coerceIn(0, (pagerState.pageCount - 1).coerceAtLeast(0))
                    if (pagerState.currentPage != target) {
                        pagerState.scrollToPage(target)
                    }
                }
                // 耳机线控 → pager
                LaunchedEffect(pagerState) {
                    viewModel.pageCommands.collect { delta ->
                        val target = (pagerState.currentPage + delta).coerceIn(0, maxOf(0, pageCount - 1))
                        if (target != pagerState.currentPage) pagerState.scrollToPage(target)
                    }
                }
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = state.pageCount > 0,
                ) { page ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = H_PADDING_DP.dp,
                                end = H_PADDING_DP.dp,
                                top = with(density) { reserveTopPx.toDp() },
                                bottom = with(density) { reserveBottomPx.toDp() },
                            ),
                    ) {
                        for (seg in viewModel.segmentsFor(state, page)) {
                            if (seg.isImage) {
                                EpubImage(seg.content, Modifier.padding(vertical = 8.dp))
                            } else {
                                Text(
                                    text = seg.content,
                                    style = ReaderTextStyle.body(
                                        settings.fontSizeSp.toFloat(),
                                        settings.lineHeight,
                                    ),
                                    color = paperFg,
                                )
                            }
                        }
                    }
                }
                // pager → VM(settledPage 而非 currentPage:
                //  程序化 scrollToPage 途中 currentPage 会连续变化并回写 VM,
                //  与 jumpTo 的状态更新形成竞态,可能把进度打回旧页)
                LaunchedEffect(pagerState) {
                    snapshotFlow { pagerState.settledPage }
                        .collect { viewModel.onPageSelected(it) }
                }
            }

            // 底栏:overlay 悬浮层;高度实测回填 bottomBarPx 作为正文预留
            AnimatedVisibility(
                visible = chromeVisible,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Box(Modifier.onGloballyPositioned { bottomBarPx = it.size.height }) {
                    BottomControls(
                        percent = state.percent,
                        chapterTitle = state.chapters.getOrNull(state.chapterIndex)?.title ?: "",
                        sessionText = "本次 ${io.github.johnwoo.starread.ui.formatSessionDuration(sessionSeconds)}",
                        onOpenToc = { sheet = ReaderSheet.TOC },
                        onOpenSearch = { sheet = ReaderSheet.SEARCH },
                        onBookmark = { viewModel.addBookmark() },
                        onOpenSettings = { sheet = ReaderSheet.SETTINGS },
                    )
                }
            }
        }
    }

    when (sheet) {
        ReaderSheet.TOC -> TocSheet(
            state = state,
            sheetState = sheetState,
            onDismiss = { sheet = null },
            onSelect = { chapter ->
                viewModel.jumpTo(chapter.start.toInt())
                sheet = null
            },
        )
        ReaderSheet.SEARCH -> SearchSheet(
            state = state,
            sheetState = sheetState,
            onDismiss = { sheet = null },
            onSearch = { q -> viewModel.search(q) },
            onSelect = { hit ->
                viewModel.jumpTo(hit.offset)
                sheet = null
            },
        )
        ReaderSheet.SETTINGS -> SettingsSheet(
            settings = settings,
            sheetState = sheetState,
            onDismiss = { sheet = null },
            onFontSize = { viewModel.setFontSize(it) },
            onLineHeight = { viewModel.setLineHeight(it) },
            onThemeMode = { viewModel.setThemeMode(it) },
            onBrightness = { viewModel.setBrightness(it) },
            onPaperTint = viewModel::setPaperTint,
            onSmartFormat = viewModel::onSmartFormatToggled,
            onRestMinutes = viewModel::setRestMinutes,
            bookmarks = state.bookmarks,
            onDeleteBookmark = { viewModel.deleteBookmark(it) },
            onJumpBookmark = { offset ->
                viewModel.jumpTo(offset)
                sheet = null
            },
            onJumpPercent = { percent ->
                viewModel.goToPercent(percent)
                sheet = null
            },
        )
        null -> Unit
    }

    // 退出汇总弹窗:显示本次单本书阅读时长,确认后回书架
    if (showSessionSummary) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onBack,
            title = { Text("本次阅读") },
            text = {
                Text("《${state.title}》\n${io.github.johnwoo.starread.ui.formatSessionDuration(summarySeconds)}")
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = onBack) { Text("返回书架") }
            },
        )
    }
}

private enum class ReaderSheet { TOC, SEARCH, SETTINGS }

@Composable
private fun BottomControls(
    percent: Float,
    chapterTitle: String,
    sessionText: String,
    onOpenToc: () -> Unit,
    onOpenSearch: () -> Unit,
    onBookmark: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        LinearProgressIndicator(
            progress = { percent },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onOpenToc) { Text("目录") }
            TextButton(onClick = onOpenSearch) { Text("搜索") }
            TextButton(onClick = onBookmark) { Text("书签") }
            TextButton(onClick = onOpenSettings) { Text("设置") }
        }
        Text(
            "$chapterTitle    ·    $sessionText",
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TocSheet(
    state: ReaderUiState,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    onSelect: (ChapterPos) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Text("目录", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
        HorizontalDivider()
        LazyColumn {
            itemsIndexed(state.chapters) { index, chapter ->
                ListItem(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (chapter.level.coerceIn(0, 4) * 16).dp)
                        .clickable { onSelect(chapter) },
                    headlineContent = { Text(chapter.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        // 对外只展示阅读进度语义,不泄漏内部字符偏移
                        val pct = if (state.textLength > 0) chapter.start * 100 / state.textLength else 0L
                        Text("${pct.coerceIn(0, 100)}%")
                    },
                    // 按章节索引判断"当前",旧写法比较章起点==当前偏移只在本章第 0 页成立
                    trailingContent = if (index == state.chapterIndex) {
                        { Text("当前", style = MaterialTheme.typography.labelSmall) }
                    } else null,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchSheet(
    state: ReaderUiState,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    onSearch: (String) -> Unit,
    onSelect: (SearchHit) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("搜索全书…") },
            )
            TextButton(onClick = { onSearch(query) }) { Text("搜索") }
        }
        HorizontalDivider()
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            items(state.searchResults) { hit ->
                ListItem(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(hit) },
                    headlineContent = { Text(hit.context, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    // 只显示进度语义,不暴露内部偏移量
                    supportingContent = {
                        val pct = if (state.textLength > 0) hit.offset.toLong() * 100 / state.textLength else 0L
                        Text("${pct.coerceIn(0, 100)}%")
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    settings: AppSettings,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    onFontSize: (Int) -> Unit,
    onLineHeight: (Float) -> Unit,
    onThemeMode: (ThemeMode) -> Unit,
    onBrightness: (Float) -> Unit,
    onPaperTint: (io.github.johnwoo.starread.data.settings.PaperTint) -> Unit,
    onSmartFormat: (Boolean) -> Unit,
    onRestMinutes: (Int) -> Unit,
    bookmarks: List<io.github.johnwoo.starread.data.entity.Bookmark>,
    onDeleteBookmark: (Long) -> Unit,
    onJumpBookmark: (Int) -> Unit,
    onJumpPercent: (Float) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            // 标题行(与目录面板重复结构)
            Text(
                "阅读设置",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            HorizontalDivider()

            // ── 实时预览:字号/行距/页色拖动后即时可见,无需退出面板 ──
            val previewBg = when (settings.paperTint) {
                io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> Color(0xFFF5EFDF)
                io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> Color(0xFFEDF4E6)
                io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> MaterialTheme.colorScheme.surfaceVariant
            }
            val previewFg = when (settings.paperTint) {
                io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> Color(0xFF403A2F)
                io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> Color(0xFF3C4936)
                io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .background(previewBg, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    "实时预览 · ${settings.fontSizeSp}sp · 行距 ${String.format("%.1f", settings.lineHeight)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = previewFg.copy(alpha = 0.7f),
                )
                Text(
                    "夜色渐深，山风掠过檐角，灯影在纸页上轻轻晃动。行间留白随行距舒展，字里行间的节奏在此即时呈现。",
                    fontSize = settings.fontSizeSp.sp,
                    lineHeight = (settings.fontSizeSp * settings.lineHeight).sp,
                    color = previewFg,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            HorizontalDivider()

            // ── 排版 ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionLabel("排版")
                SliderRow("字号", "${settings.fontSizeSp}sp") {
                    Slider(
                        value = settings.fontSizeSp.toFloat(),
                        onValueChange = { onFontSize(it.toInt()) },
                        valueRange = 12f..32f,
                    )
                }
                SliderRow("行距", String.format("%.1f", settings.lineHeight)) {
                    Slider(
                        value = settings.lineHeight,
                        onValueChange = onLineHeight,
                        valueRange = 1.0f..2.4f,
                    )
                }
                ChoiceRow("排版") {
                    ChoiceButton(
                        label = "智能",
                        selected = settings.smartFormat,
                        chipColor = null,
                        onClick = { onSmartFormat(true) },
                    )
                    ChoiceButton(
                        label = "原文",
                        selected = !settings.smartFormat,
                        chipColor = null,
                        onClick = { onSmartFormat(false) },
                    )
                }
                Text(
                    "仅对新导入的书籍生效;在架书籍保持导入时的排版,避免坐标系错位",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(Modifier.padding(top = 4.dp))

            // ── 显示 ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionLabel("显示")
                SliderRow(
                    "亮度",
                    if (settings.brightness < 0) "跟随系统" else "${(settings.brightness * 100).toInt()}%",
                ) {
                    Slider(
                        value = if (settings.brightness < 0) 1f else settings.brightness,
                        onValueChange = onBrightness,
                        valueRange = 0.3f..1f,
                    )
                    if (settings.brightness >= 0) {
                        TextButton(onClick = { onBrightness(-1f) }) { Text("恢复跟随系统") }
                    }
                }
                ChoiceRow("页色") {
                    io.github.johnwoo.starread.data.settings.PaperTint.entries.forEach { tint ->
                        ChoiceButton(
                            label = when (tint) {
                                io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> "跟主题"
                                io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> "米黄"
                                io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> "豆绿"
                            },
                            selected = settings.paperTint == tint,
                            chipColor = when (tint) {
                                io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> null
                                io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> Color(0xFFF5EFDF)
                                io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> Color(0xFFEDF4E6)
                            },
                            onClick = { onPaperTint(tint) },
                        )
                    }
                }
                ChoiceRow("主题") {
                    ThemeMode.entries.forEach { mode ->
                        ChoiceButton(
                            label = when (mode) {
                                ThemeMode.SYSTEM -> "跟随系统"
                                ThemeMode.LIGHT -> "日间"
                                ThemeMode.DARK -> "夜间"
                            },
                            selected = settings.themeMode == mode,
                            chipColor = null,
                            onClick = { onThemeMode(mode) },
                        )
                    }
                }
            }
            HorizontalDivider()

            // ── 定位(替代原可拖动进度条) ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionLabel("跳转")
                var pctInput by remember { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = pctInput,
                        onValueChange = { v -> pctInput = v.filter { it.isDigit() || it == '.' }.take(6) },
                        label = { Text("跳转到 %（0–100）") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            val pct = pctInput.toFloatOrNull() ?: return@TextButton
                            onJumpPercent((pct / 100f).coerceIn(0f, 1f))
                        },
                        modifier = Modifier.padding(start = 8.dp),
                    ) { Text("跳转") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0, 25, 50, 75, 100).forEach { p ->
                        TextButton(onClick = { onJumpPercent(p / 100f) }) { Text("$p%") }
                    }
                }
            }
            HorizontalDivider()

            // ── 提醒 ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionLabel("提醒")
                SliderRow("休息提醒", if (settings.restMinutes == 0) "关" else "${settings.restMinutes} 分钟") {
                    Slider(
                        value = settings.restMinutes.toFloat(),
                        onValueChange = { onRestMinutes(it.toInt()) },
                        valueRange = 0f..90f,
                        steps = 6,
                    )
                }
            }
            HorizontalDivider()

            // ── 书签 ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SectionLabel("书签(${bookmarks.size})")
                if (bookmarks.isEmpty()) {
                    Text(
                        "阅读中点底栏「书签」即可添加",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                bookmarks.forEach { bm ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            bm.label ?: "书签",
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        TextButton(onClick = { onJumpBookmark(bm.charOffset.toInt()) }) { Text("跳转") }
                        TextButton(onClick = { onDeleteBookmark(bm.id) }) { Text("删除") }
                    }
                }
            }
        }
    }
}

/** 分区小标题(Repetition:全 app 统一样式)。 */
@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

/** 滑块 + 两端对齐的标签/数值行(Alignment:所有滑块统一)。 */
@Composable
private fun SliderRow(label: String, valueText: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(valueText, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    content()
}

/** 选项行:标签 + 等距按钮组(Repetition:页色/主题共用)。 */
@Composable
private fun ChoiceRow(label: String, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.padding(end = 8.dp))
        content()
    }
}

/** 统一选中样式:primary 色 + 加粗;可带 12dp 色片。 */
@Composable
private fun ChoiceButton(
    label: String,
    selected: Boolean,
    chipColor: Color?,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (chipColor != null) {
                androidx.compose.foundation.layout.Box(
                    Modifier
                        .padding(end = 4.dp)
                        .size(12.dp)
                        .background(chipColor, androidx.compose.foundation.shape.CircleShape)
                        .border(
                            width = 1.dp,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = androidx.compose.foundation.shape.CircleShape,
                        ),
                )
            }
            Text(
                label,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}