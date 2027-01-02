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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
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

internal const val H_PADDING_DP = 24f

/** 图片上下留白(dp,每侧):分页预留(PageLayoutConfig.imagePaddingPx)与渲染(PageView)同值。 */
private val IMAGE_PADDING_DP = 8

// 底栏为纯 overlay 悬浮层:不参与布局、不影响分页预算。工具栏召唤/隐藏
// 时正文零重排、零重分页(2026-12-25 Note 8 卡顿实测:任何「显隐联动预留」
// 都会触发全章重排 ~1s,产生两段式遮罩)。代价:栏显示期间盖住正文底部
// 约两行;栏自带纸色底避免透出后文显脏。

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    onBack: () -> Unit,
    viewModel: ReaderViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val sessionSeconds by viewModel.sessionSeconds.collectAsStateWithLifecycle()
    val window by viewModel.window.collectAsStateWithLifecycle()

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
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    viewModel.pauseSession()
                    viewModel.flushProgress()
                }
                else -> Unit
            }
        }
        statsLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            statsLifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.pauseSession()
            viewModel.flushProgress()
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
        // 版式度量:px + 字号/行距注入 VM,由流式分页核心生成页面(改造方案阶段 2)
        val density = LocalDensity.current
        // 正文预算恒为全高:底栏纯 overlay 不占预算(见文件头注释)。
        val usableWidthPx = with(density) { (maxWidth - (H_PADDING_DP * 2).dp).toPx() }
        val usableHeightPx = with(density) { maxHeight.toPx() }
        val layoutMetrics = remember(usableWidthPx, usableHeightPx, settings, density.fontScale) {
            ReaderLayoutMetrics(
                widthPx = usableWidthPx,
                heightPx = usableHeightPx,
                // sp→px 由 Density 换算(自动含系统 fontScale;textLayoutFingerprint 要素)
                fontSizePx = with(density) { settings.fontSizeSp.sp.toPx() },
                fontSizeSp = settings.fontSizeSp.toFloat(),
                lineHeightMultiplier = settings.lineHeight,
                // 图片上下留白:分页预留与 PageView 渲染同值(同 px 口径)
                imagePaddingPx = with(density) { IMAGE_PADDING_DP.dp.toPx() },
                // 段落间距 = 一个行高(与旧版段间空行视觉一致);分页预留与渲染同值
                paragraphSpacingPx = with(density) {
                    (settings.fontSizeSp * settings.lineHeight).sp.toPx()
                },
            )
        }
        LaunchedEffect(layoutMetrics) { viewModel.setLayoutMetrics(layoutMetrics) }

        // 真实测量引擎(Compose TextMeasurer):与版式参数齐备后 VM 启动分页窗口
        val textMeasurer = rememberTextMeasurer()
        LaunchedEffect(textMeasurer, density) {
            viewModel.attachTextMeasurer(textMeasurer)
        }

        // 窗口未就绪(首次加载/重锚中)显示加载指示;就绪后三槽 Pager 接管。
        if (window.current?.page == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator()
            }
            return@BoxWithConstraints
        }

        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    // 被动监听手势(不消费事件,pager 滑动不受影响):
                    // 按下未拖动抬起 = 切换工具栏显隐(边缘 20% 不响应)。
                    // 翻页恒进下一页:三槽窗口内正常翻页,跨章由调度器预取邻章页面,
                    // 不跳过任何页、不把横滑劫持为「跳章」。
                    .pointerInput(Unit) {
                        val slop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var dragged = false
                            while (true) {
                                val change = awaitPointerEvent().changes.first()
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (dx * dx + dy * dy > slop * slop) dragged = true
                                if (!change.pressed) break
                            }
                            if (!dragged &&
                                down.position.x in size.width * 0.2f..size.width * 0.8f
                            ) {
                                chromeVisible = !chromeVisible
                            }
                        }
                    },
            ) {
                WindowPager(
                    snapshot = window,
                    onCommitNext = viewModel::commitNextPage,
                    onCommitPrev = viewModel::commitPrevPage,
                    onRebaseComplete = viewModel::markRebaseComplete,
                    pageCommands = viewModel.pageCommands,
                    modifier = Modifier.fillMaxSize(),
                ) { slot ->
                    val page = slot?.page
                    if (page != null) {
                        PageView(
                            page = page,
                            fontSizeSp = settings.fontSizeSp.toFloat(),
                            lineHeightMultiplier = settings.lineHeight,
                            color = paperFg,
                            imagePaddingPx = layoutMetrics.imagePaddingPx,
                            paragraphSpacingPx = layoutMetrics.paragraphSpacingPx,
                            blockText = { bi -> viewModel.blockTextFor(page.chapterIndex, bi) },
                            imageSource = { bi -> viewModel.imageSourceFor(page.chapterIndex, bi) },
                        )
                    }
                }
            }

            // 底栏:纯 overlay。不回填高度、不参与正文预留——显隐不触发
            // 重排/重分页;纸色底(与正文底色同源)避免透出后文显脏。
            AnimatedVisibility(
                visible = chromeVisible,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Box(
                    Modifier.background(
                        (paperBg ?: MaterialTheme.colorScheme.background).copy(alpha = 0.96f),
                    ),
                ) {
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
        // 进度条 + 百分比数字:跨设备恢复进度时,用户可据数字在设置里「跳转到 %」直接落位
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LinearProgressIndicator(
                progress = { percent },
                modifier = Modifier.weight(1f),
            )
            Text(
                "${(percent * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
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

            // ── 排版:胶囊分段控件(字号步进 + 行距/排版档位) ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SectionLabel("字号")
                CapsuleStepper(
                    valueText = "${settings.fontSizeSp}sp",
                    canDecrease = settings.fontSizeSp > 12,
                    canIncrease = settings.fontSizeSp < 32,
                    onDecrease = { onFontSize((settings.fontSizeSp - 2).coerceIn(12, 32)) },
                    onIncrease = { onFontSize((settings.fontSizeSp + 2).coerceIn(12, 32)) },
                )

                SectionLabel("行距")
                val lhOptions = optionsWithCurrent(listOf(1.2f, 1.4f, 1.8f, 2.2f), settings.lineHeight)
                CapsuleTrack(
                    options = lhOptions.map { v ->
                        when (v) {
                            1.2f -> "紧凑"
                            1.4f -> "标准"
                            1.8f -> "宽松"
                            2.2f -> "超宽"
                            else -> String.format("%.1f", v)
                        }
                    },
                    selectedIndex = lhOptions.indexOf(settings.lineHeight),
                    onSelect = { onLineHeight(lhOptions[it]) },
                )

                SectionLabel("排版")
                CapsuleTrack(
                    options = listOf("智能", "原文"),
                    selectedIndex = if (settings.smartFormat) 0 else 1,
                    onSelect = { onSmartFormat(it == 0) },
                )
                Text(
                    "作为新书默认排版,并立即重排当前 TXT 的目录/书签/阅读位置;EPUB 不受影响",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()

            // ── 显示:页色/主题胶囊 + 亮度滑杆(连续量) ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SectionLabel("页色")
                val tints = io.github.johnwoo.starread.data.settings.PaperTint.entries
                CapsuleTrack(
                    options = tints.map { tint ->
                        when (tint) {
                            io.github.johnwoo.starread.data.settings.PaperTint.FOLLOW -> "跟主题"
                            io.github.johnwoo.starread.data.settings.PaperTint.SEPIA -> "米黄"
                            io.github.johnwoo.starread.data.settings.PaperTint.GREEN -> "豆绿"
                        }
                    },
                    selectedIndex = tints.indexOf(settings.paperTint),
                    onSelect = { onPaperTint(tints[it]) },
                )

                SectionLabel("主题")
                val modes = ThemeMode.entries
                CapsuleTrack(
                    options = modes.map { mode ->
                        when (mode) {
                            ThemeMode.SYSTEM -> "跟随系统"
                            ThemeMode.LIGHT -> "日间"
                            ThemeMode.DARK -> "夜间"
                        }
                    },
                    selectedIndex = modes.indexOf(settings.themeMode),
                    onSelect = { onThemeMode(modes[it]) },
                )

                SectionLabel("亮度")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (settings.brightness < 0) "跟随系统" else "${(settings.brightness * 100).toInt()}%",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Slider(
                        value = if (settings.brightness < 0) 1f else settings.brightness,
                        onValueChange = onBrightness,
                        valueRange = 0.3f..1f,
                        modifier = Modifier.weight(1f),
                    )
                    if (settings.brightness >= 0) {
                        TextButton(onClick = { onBrightness(-1f) }) { Text("跟随系统") }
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

            // ── 提醒:胶囊档位(替代离散 Slider) ──
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SectionLabel("休息提醒")
                val restOptions = optionsWithCurrent(listOf(0, 15, 30, 60), settings.restMinutes)
                CapsuleTrack(
                    options = restOptions.map { m -> if (m == 0) "关" else "$m 分钟" },
                    selectedIndex = restOptions.indexOf(settings.restMinutes),
                    onSelect = { onRestMinutes(restOptions[it]) },
                )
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

/**
 * 胶囊分段控件(借鉴成熟阅读器 UI):浅色轨道 + 白色浮起选中胶囊,
 * 等宽选项、大触控热区;选中态仅靠底色与字重区分,视觉噪音低。
 * 颜色取自 MaterialTheme,自动适配日间/夜间主题。
 */
@Composable
private fun CapsuleTrack(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { i, label ->
            val selected = i == selectedIndex
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        RoundedCornerShape(50),
                    )
                    .clickable(enabled = !selected) { onSelect(i) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 字号步进胶囊:`A− | 当前值 | A+`,同轨道语汇;
 * 每次点击恰好一档(2sp),避免连续 Slider 拖动引发逐帧重锚。
 */
@Composable
private fun CapsuleStepper(
    valueText: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StepperCell("A−", canDecrease, onDecrease)
        Box(
            Modifier.weight(1f).padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                valueText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        StepperCell("A+", canIncrease, onIncrease)
    }
}

@Composable
private fun RowScope.StepperCell(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .weight(1f)
            .clip(RoundedCornerShape(50))
            .background(
                if (enabled) MaterialTheme.colorScheme.surface else Color.Transparent,
                RoundedCornerShape(50),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            },
        )
    }
}

/** 离散档位若不等于预设值,把当前值补成一档,避免无选中态/静默改用户设置。 */
private fun <T> optionsWithCurrent(base: List<T>, current: T): List<T> =
    if (current in base) base else base + current

