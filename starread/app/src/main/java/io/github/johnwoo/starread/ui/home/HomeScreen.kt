package io.github.johnwoo.starread.ui.home

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.rememberCoroutineScope
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.johnwoo.starread.R

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    onOpenBook: (Long) -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val books by viewModel.books.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val importStatus by viewModel.importStatus.collectAsStateWithLifecycle()
    val scanRunning by viewModel.scanRunning.collectAsStateWithLifecycle()
    val importError by viewModel.importError.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val transferUrl by viewModel.transferUrl.collectAsStateWithLifecycle()
    val selecting = selectedIds.isNotEmpty()

    var renameTarget by remember { mutableStateOf<Long?>(null) }
    var renameText by remember { mutableStateOf("") }
    var reauthTarget by remember { mutableStateOf<Long?>(null) }
    var backupSheet by remember { mutableStateOf(false) }
    var transferSheet by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    val drawerState = androidx.compose.material3.rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val drawerIsOpen = drawerState.currentValue == DrawerValue.Open
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity

    // MIUI 手势导航左边缘是「返回」:返回键改为开/关设置菜单;只有菜单内「退出应用」才会真正退出。
    // 多选模式下返回键 = 取消多选(而非直接退出页面)。
    BackHandler {
        when {
            selecting -> viewModel.exitSelection()
            drawerIsOpen -> scope.launch { drawerState.close() }
            else -> scope.launch { drawerState.open() }
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(importError, notice, transferSheet) {
        val msg = importError ?: notice ?: return@LaunchedEffect
        // 底部面板打开时 Snackbar 会被 sheet 盖住:跳过展示与清除,
        // 错误由面板内联展示兜底;面板关闭后本 effect 重跑,提示迁移到 Snackbar。
        if (transferSheet && importError != null) return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        // 展示完毕即清一次性状态,避免重组/重进时重复弹同一条
        if (importError != null) viewModel.clearError() else viewModel.clearNotice()
    }

    // SAF 导入:OpenDocument 允许任意 MIME(按扩展名分流.parser 兜底识别)
    val importer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val id = reauthTarget
        reauthTarget = null
        if (id != null) viewModel.reauthorize(uri, id) else viewModel.import(uri)
    }

    // 失效书目重授权
    val reauthPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val id = reauthTarget
        reauthTarget = null
        if (uri != null && id != null) viewModel.reauthorize(uri, id)
    }

    // 备份导出
    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch { viewModel.exportBackup(uri) }
    }
    val importerBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.importBackup(uri)
    }

    // 书库:选定文件夹仅记住 URI,不自动扫描;由用户主动触发「扫描书库」
    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        viewModel.setLibraryFolder(uri)
    }

    // 统一侧滑菜单:左边缘向右滑出;页眉全部操作 + 右下角导入 + 退出均收拢于此
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = !selecting,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.width(280.dp)) {
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
                )
                HorizontalDivider()
                Column(Modifier.padding(vertical = 8.dp)) {
                    val close: () -> Unit = { scope.launch { drawerState.close() } }
                    NavigationDrawerItem(
                        label = { Text(stringResource(R.string.home_import)) },
                        selected = false,
                        onClick = { close(); importer.launch(arrayOf("*/*")) },
                    )
                    NavigationDrawerItem(
                        label = { Text("排序：${viewModel.sortLabel()}") },
                        selected = false,
                        onClick = { close(); viewModel.cycleSortMode() },
                    )
                    NavigationDrawerItem(
                        label = { Text("设置书库") },
                        selected = false,
                        onClick = { close(); scanLauncher.launch(null) },
                    )
                    NavigationDrawerItem(
                        label = { Text("扫描书库") },
                        selected = false,
                        onClick = { close(); viewModel.startLibraryScan() },
                    )
                    NavigationDrawerItem(
                        label = { Text("书架备份") },
                        selected = false,
                        onClick = { close(); backupSheet = true },
                    )
                    NavigationDrawerItem(
                        label = { Text(if (transferUrl != null) "局域网传书·已开启" else "局域网传书") },
                        selected = false,
                        onClick = { close(); transferSheet = true },
                    )
                    NavigationDrawerItem(
                        label = { Text("关于") },
                        selected = false,
                        onClick = { close(); showAbout = true },
                    )
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    NavigationDrawerItem(
                        label = { Text("退出应用") },
                        selected = false,
                        onClick = { close(); activity?.finish() },
                    )
                }
            }
        },
    ) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (selecting) "已选 ${selectedIds.size} 项" else stringResource(R.string.app_name))
                },
                actions = {
                    if (selecting) {
                        val allSelected = books.isNotEmpty() && selectedIds.size == books.size
                        TextButton(onClick = viewModel::toggleSelectAll) {
                            Text(if (allSelected) "取消全选" else "全选")
                        }
                        if (selectedIds.size == 1) {
                            TextButton(onClick = {
                                renameTarget = selectedIds.first()
                                renameText = books.firstOrNull { it.id == renameTarget }?.title.orEmpty()
                            }) { Text("改名") }
                        }
                        TextButton(onClick = viewModel::deleteSelected) { Text("删除") }
                        TextButton(onClick = viewModel::exitSelection) { Text("取消") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            if (books.isEmpty() && importStatus == null) {
                // 空书架:居中提示
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.home_empty_hint),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 40.dp),
                    )
                }
            } else {
                androidx.compose.foundation.layout.BoxWithConstraints(
                    modifier = Modifier.fillMaxSize().padding(padding),
                ) {
                    // 固定 4 列海报网格;占位行按视口精确推算,
                    // 书少时内容恰好一屏高 → 不可拖拽滚动
                    val hGap = 10.dp
                    val vGap = 14.dp
                    val posterW = (maxWidth - 24.dp - hGap * 3) / 4f
                    val posterH = posterW / POSTER_RATIO
                    val rowH = posterH + 40.dp // 海报 + 书名行 + 行距(略保守防溢出)
                    val usable = maxHeight - 8.dp - 96.dp // 扣 contentPadding
                    val rowsForBooks = (books.size + 3) / 4
                    val rowsFit = (usable / rowH).toInt().coerceAtLeast(rowsForBooks)
                    val filler = (rowsFit - rowsForBooks) * 4

                    androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                        columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(4),
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(vGap),
                        horizontalArrangement = Arrangement.spacedBy(hGap),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp,
                        ),
                    ) {
                        items(books.size + filler, key = { i ->
                            if (i < books.size) "b${books[i].id}" else "e$i"
                        }) { i ->
                            if (i < books.size) {
                                val book = books[i]
                                BookTile(
                                    book = book,
                                    selected = book.id in selectedIds,
                                    onClick = {
                                        if (selecting) {
                                            viewModel.toggleSelection(book.id)
                                        } else if (!book.uriValid) {
                                            // 备份恢复/CASCADE 失效:重新授权文件
                                            reauthTarget = book.id
                                            reauthPicker.launch(arrayOf("*/*"))
                                        } else {
                                            onOpenBook(book.id)
                                        }
                                    },
                                    onLongClick = { viewModel.startSelection(book.id) },
                                )
                        } else {
                            // 占位:与海报同尺寸的空格(无内容,仅作墙面延伸)
                            Box(Modifier.fillMaxWidth().aspectRatio(POSTER_RATIO))
                        }
                    }
                }
                }
            }
            if (importStatus != null) {
                // CARP-Proximity/Alignment:进度提示收进卡片,与书架边距对齐
                Card(Modifier.fillMaxWidth().padding(16.dp)) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(importStatus ?: "", style = MaterialTheme.typography.labelMedium)
                            if (scanRunning) {
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = viewModel::cancelLibraryScan) { Text("取消") }
                            }
                        }
                    }
                }
            }
        }
    }
    }

    // 备份面板
    if (backupSheet) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = { backupSheet = false }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("书架备份", style = MaterialTheme.typography.titleMedium)
                Text(
                    "仅含书名/格式/进度/目录/书签,不含文件本身与授权;恢复后需重新选择文件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                TextButton(
                    onClick = {
                        backupSheet = false
                        exporter.launch("starread-backup.json")
                    },
                ) { Text("导出备份…") }
                TextButton(
                    onClick = {
                        backupSheet = false
                        importerBackup.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                ) { Text("从备份恢复…") }
            }
        }
    }

    // 局域网传书面板
    if (transferSheet) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = { transferSheet = false }) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("局域网传书", style = MaterialTheme.typography.titleMedium)
                Text(
                    "零外联:仅开启期间在局域网内监听,同 WiFi 的设备用浏览器访问即可传书;" +
                        "关闭面板不影响服务,退出应用即停。公共 Wi-Fi 环境风险较高,用完请及时停止服务。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                // 服务启动失败等错误可能发生在面板打开期间,内联展示(Snackbar 会被 sheet 遮住)
                importError?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                val url = transferUrl
                if (url == null) {
                    TextButton(onClick = { viewModel.startTransfer() }) { Text("开启传书服务") }
                } else {
                    Text("同网络其他设备浏览器访问:", style = MaterialTheme.typography.labelMedium)
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            url,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    TextButton(onClick = {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("starread", url))
                    }) { Text("复制地址") }
                    TextButton(onClick = { viewModel.stopTransfer() }) { Text("停止服务") }
                }
            }
        }
    }

    // 重命名对话框
    if (renameTarget != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        renameTarget?.let { viewModel.rename(it, renameText) }
                        renameTarget = null
                    },
                ) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            },
        )
    }

    // 致敬页手动查看:与开屏同款组件,全屏覆盖,返回键/关闭按钮均可退出
    if (showAbout) {
        Dialog(
            onDismissRequest = { showAbout = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize()) {
                io.github.johnwoo.starread.ui.SplashPage(onClose = { showAbout = false })
            }
        }
    }
}
