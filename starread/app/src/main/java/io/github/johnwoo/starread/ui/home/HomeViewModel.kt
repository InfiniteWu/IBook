package io.github.johnwoo.starread.ui.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.johnwoo.starread.data.ResourceLimits
import io.github.johnwoo.starread.data.db.BookDao
import io.github.johnwoo.starread.data.db.StarReadDatabase
import io.github.johnwoo.starread.data.db.TocDao
import io.github.johnwoo.starread.data.readTextBounded
import io.github.johnwoo.starread.data.entity.Book
import io.github.johnwoo.starread.data.entity.TocEntry
import io.github.johnwoo.starread.data.epub.EpubCoverExtractor
import io.github.johnwoo.starread.data.epub.EpubImageCache
import io.github.johnwoo.starread.data.text.TextLoader
import io.github.johnwoo.starread.data.text.TocGenerator
import io.github.johnwoo.starread.data.transfer.LanTransferServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.coroutines.coroutineContext
import javax.inject.Inject

enum class SortMode { RECENT, ADDED, TITLE }

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bookDao: BookDao,
    private val tocDao: TocDao,
    private val database: StarReadDatabase,
    private val bookmarkDao: io.github.johnwoo.starread.data.db.BookmarkDao,
    private val textLoader: TextLoader,
    private val tocGenerator: TocGenerator,
    private val backupManager: io.github.johnwoo.starread.data.backup.BackupManager,
    private val settingsRepo: io.github.johnwoo.starread.data.settings.SettingsRepository,
) : ViewModel() {

    private val _sortMode = MutableStateFlow(SortMode.RECENT)

    val books: StateFlow<List<Book>> = _sortMode
        .flatMapLatest { mode ->
            when (mode) {
                SortMode.RECENT -> bookDao.observeAll()
                SortMode.ADDED -> bookDao.observeByAdded()
                SortMode.TITLE -> bookDao.observeByTitle()
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 多选模式选中的书籍 id;空集 = 非多选模式。 */
    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()

    /** 导入进度描述(null = 空闲)。 */
    private val _importStatus = MutableStateFlow<String?>(null)
    /** 书库扫描进行中(驱动 UI 显示取消按钮)。 */
    private val _scanRunning = MutableStateFlow(false)
    val scanRunning: StateFlow<Boolean> = _scanRunning.asStateFlow()
    /** 书库扫描任务;非空且 active = 扫描进行中(可取消)。 */
    private var scanJob: kotlinx.coroutines.Job? = null
    val importStatus: StateFlow<String?> = _importStatus.asStateFlow()

    private val _importError = MutableStateFlow<String?>(null)
    val importError: StateFlow<String?> = _importError.asStateFlow()

    /** 一次性提示(备份结果等)。 */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    // ---------- 局域网传书 ----------

    private val incomingDir: java.io.File by lazy {
        java.io.File(context.filesDir, "incoming").apply { mkdirs() }
    }
    private var transferServer: LanTransferServer? = null

    /** 传书服务地址(null = 未开启)。 */
    private val _transferUrl = MutableStateFlow<String?>(null)
    val transferUrl: StateFlow<String?> = _transferUrl.asStateFlow()

    /** 开启传书服务;失败时走 importError 提示。 */
    fun startTransfer() {
        if (_transferUrl.value != null) return
        _importError.value = null // 清掉上一次失败提示,避免面板内联区展示陈旧错误
        runCatching {
            val server = LanTransferServer(incomingDir) { file ->
                // 上传完成 → 复用 SAF 导入管线(file:// URI 同样可被 contentResolver 读取)
                import(Uri.fromFile(file))
            }
            val url = server.start()
            transferServer = server
            _transferUrl.value = url
        }.onFailure { e ->
            _importError.value = "传书开启失败:${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun stopTransfer() {
        transferServer?.stop()
        transferServer = null
        _transferUrl.value = null
    }

    override fun onCleared() {
        stopTransfer()
        super.onCleared()
    }

    // ---------- 备份 ----------

    suspend fun exportBackup(target: Uri): Boolean = runCatching {
        val json = backupManager.export()
        context.contentResolver.openOutputStream(target)?.use { it.write(json.toByteArray()) }
            ?: error("无法写入目标文件")
    }.onSuccess {
        _notice.value = "备份已导出"
    }.onFailure {
        _notice.value = "备份失败:${it.message ?: it.javaClass.simpleName}"
    }.isSuccess

    fun importBackup(source: Uri) {
        viewModelScope.launch {
            runCatching {
                val json = context.contentResolver.openInputStream(source)?.use {
                    it.readTextBounded(ResourceLimits.MAX_BACKUP_BYTES)
                } ?: error("无法读取备份文件")
                backupManager.import(json)
            }.onSuccess { n ->
                _notice.value = "已恢复 $n 本书,请逐本重新授权文件"
            }.onFailure {
                _notice.value = "恢复失败:${it.message ?: it.javaClass.simpleName}"
            }
        }
    }

    // ---------- 失效 URI 重授权 ----------

    /**
     * 启动书架时懒校验 SAF 持久授权:授权被系统回收(重装/恢复备份等)后自动置 uriValid=false,
     * 书架显示「!」并给出重授权入口,避免点开才报「文件授权已失效」却无处可修。
     */
    fun validatePermissions() {
        viewModelScope.launch(Dispatchers.IO) {
            bookDao.getAll()
                .filter { it.uri.startsWith("content://") && it.uriValid }
                .forEach { book ->
                    val readable = runCatching {
                        context.contentResolver.openInputStream(Uri.parse(book.uri))?.use { it.read() } != null
                    }.getOrDefault(false)
                    if (!readable) bookDao.setUriValid(book.id, false)
                }
        }
    }

    /** 失效书目重授权:校验文件身份、明确记录持久授权结果、合并时保留进度/目录/书签。 */
    fun reauthorize(uri: Uri, bookId: Long) {
        viewModelScope.launch {
            val book = bookDao.getById(bookId) ?: return@launch
            // 备份恢复条目为 pending://<uuid>,允许任意文件;正常书目必须选回原文件,
            // 防止把进度/书签绑定到另一本书上
            if (!book.uri.startsWith("pending://") &&
                Uri.parse(book.uri).toDedupKey() != uri.toDedupKey()
            ) {
                _notice.value = "所选文件与本书不符,请重新选择原文件"
                return@launch
            }
            // 先在主线程外探活,再回主线程持久化授权
            val readable = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.read() } != null }
                    .getOrDefault(false)
            }
            if (!readable) {
                _notice.value = "文件不可读,授权失败"
                return@launch
            }
            val newUriStr = uri.toString()
            val persisted = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                true
            }.getOrDefault(false)
            val existing = bookDao.getByUri(newUriStr)
            if (existing != null && existing.id != bookId) {
                mergeIntoExisting(book, existing)
                _notice.value = "书架中已有相同文件,已合并进度/目录/书签"
            } else {
                bookDao.reauthorize(bookId, newUriStr)
                _notice.value = if (persisted || !newUriStr.startsWith("content://")) {
                    "已重新授权"
                } else {
                    "已重新授权,但系统未授予持久权限,重启后可能再次失效"
                }
            }
        }
    }

    /**
     * 重授权撞上已有书目时不丢数据:把待恢复书的进度(取较新者)、目录/书签(目标缺失时)
     * 与封面迁移到已有书,再单事务删除重复条目。
     */
    private suspend fun mergeIntoExisting(src: Book, target: Book) {
        val merged = if ((src.lastReadAt ?: 0L) > (target.lastReadAt ?: 0L)) {
            target.copy(
                lastReadAt = src.lastReadAt,
                lastCharOffset = src.lastCharOffset,
                progressPercent = src.progressPercent,
            )
        } else target
        val srcCover = src.coverPath?.let { File(it) }
        val targetCoverPath = if (merged.coverPath == null && srcCover?.isFile == true) {
            val ext = srcCover.extension.ifBlank { "jpg" }
            val dest = File(coversDir, "${merged.id}.$ext")
            runCatching { srcCover.copyTo(dest, overwrite = true) }.getOrNull()?.absolutePath
        } else merged.coverPath
        database.withTransaction {
            bookDao.update(merged.copy(coverPath = targetCoverPath))
            val targetHasToc = tocDao.getForBook(merged.id).isNotEmpty()
            if (!targetHasToc) bookDao.moveToc(src.id, merged.id)
            if (bookmarkDao.countForBook(merged.id) == 0) bookDao.moveBookmarks(src.id, merged.id)
            bookDao.deleteById(src.id)
        }
    }

    // ---------- 书架管理 ----------

    fun cycleSortMode() {
        _sortMode.value = when (_sortMode.value) {
            SortMode.RECENT -> SortMode.ADDED
            SortMode.ADDED -> SortMode.TITLE
            SortMode.TITLE -> SortMode.RECENT
        }
    }

    fun sortLabel(): String = when (_sortMode.value) {
        SortMode.RECENT -> "最近在读"
        SortMode.ADDED -> "最近添加"
        SortMode.TITLE -> "书名"
    }

    fun toggleSelection(id: Long) {
        _selectedIds.value = _selectedIds.value.toMutableSet().apply {
            if (!remove(id)) add(id)
        }
    }

    /** 长按进入多选并选中该项。 */
    fun startSelection(id: Long) {
        _selectedIds.value = _selectedIds.value + id
    }

    fun exitSelection() {
        _selectedIds.value = emptySet()
    }

    /** 全选/取消全选(口径 = 当前列表显示的全部书)。 */
    fun toggleSelectAll() {
        val all = books.value.map { it.id }.toSet()
        _selectedIds.value = if (_selectedIds.value == all) emptySet() else all
    }

    fun rename(id: Long, newTitle: String) {
        val title = newTitle.trim()
        if (title.isEmpty()) return
        viewModelScope.launch { bookDao.rename(id, title) }
    }

    fun deleteSelected() {
        val ids = _selectedIds.value
        if (ids.isEmpty()) return
        viewModelScope.launch {
            // 先取书目行:删行后就拿不到 uri/coverPath 了
            val books = bookDao.getByIds(ids.toList())
            // 封面/缓存/源文件的删除都是磁盘 IO,挪出主线程
            withContext(Dispatchers.IO) {
                // 封面文件一并清理(covers/<id>.<ext>)
                coversDir.listFiles { f -> ids.any { f.name.startsWith("$it.") } }
                    ?.forEach { it.delete() }
                books.forEach { book ->
                    // EPUB 图片缓存(filesDir/epub/<uri 哈希>_<内容指纹>,含历史版本)
                    runCatching { EpubImageCache.deleteForUri(context, book.uri) }
                    // 局域网传书的源文件:仅删 canonical 路径确在执行目录 incoming/ 之下的,
                    // SAF 授权文件与其它路径一律不碰
                    fileUnderUriIn(book.uri, incomingDir)?.delete()
                }
            }
            bookDao.deleteByIds(ids.toList()) // 子表由 FK CASCADE 清理
            _selectedIds.value = emptySet()
        }
    }

    /** Snackbar 展示完毕后清除一次性消息,避免重组/重进页面时重复弹。 */
    fun clearError() {
        _importError.value = null
    }

    fun clearNotice() {
        _notice.value = null
    }

    // ---------- 封面 ----------

    private val coversDir: java.io.File by lazy {
        java.io.File(context.filesDir, "covers").apply { mkdirs() }
    }

    init {
        validatePermissions()
        // 历史 EPUB 补提封面(新导入的在 doImport 里边解析边提)
        viewModelScope.launch { backfillCovers() }
    }

    private suspend fun backfillCovers() {
        bookDao.getAll()
            .filter { it.format == "epub" && it.uriValid }
            .forEach { book ->
                if (book.coverPath != null) return@forEach
                val path = EpubCoverExtractor.extract(context, Uri.parse(book.uri), coversDir, book.id)
                if (path != null) bookDao.setCover(book.id, path)
            }
    }

    // ---------- 导入 ----------

    /**
     * SAF 导入:持久授权 → 登记书籍 → 编码探测 + 预读 → 智能目录 → 入库。
     * @return 书籍 id;≤0 / null = 失败或已在书架。announce=false 时不写进度流(批量扫描用)。
     */
    fun import(uri: Uri) {
        viewModelScope.launch { doImport(uri) }
    }

    private suspend fun doImport(uri: Uri, announce: Boolean = true): Long? {
        if (announce) {
            _importError.value = null
            _importStatus.value = "正在导入…"
        }
        // 编码探测/目录生成/封面提取都是重 IO,整体切 IO 线程,不占 Main
        return withContext(Dispatchers.IO) {
            try {
                // 0a) 按"文件身份"查重:同一文件经单文件选择器与文件夹扫描会得到
                //     不同 authority 的 URI(document/ vs tree/…/document/),字符串比对会漏
                val dedupKey = uri.toDedupKey()
                if (bookDao.getAll().any { Uri.parse(it.uri).toDedupKey() == dedupKey }) {
                    if (announce) {
                        _importStatus.value = null
                        _importError.value = "这本书已在书架上"
                    }
                    return@withContext null
                }

                // 0b) 先探活:URI 指向的文件可能已被移走/删除(picker 的"最近"里常有陈旧项)
                //     openInputStream 可能返回(null 也要算失败,故用 getOrNull() != null)
                val probeOk = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.read() }
                }.getOrNull() != null
                if (!probeOk) {
                    if (announce) {
                        _importStatus.value = null
                        _importError.value = "导入失败:文件不存在或不可读"
                    }
                    return@withContext null
                }

                // 1) 持久化授权(厂商有数量上限,失败不致命:进阅读时会再提示)
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                } catch (_: SecurityException) {
                }

                // 2) 书名/格式
                val name = queryDisplayName(uri) ?: uri.lastPathSegment ?: "未命名"
                val format = if (name.lowercase().endsWith(".epub")) "epub" else "txt"
                // 智能排版在此定格:全局开关只影响之后导入的书(坐标系一经建立不变)
                val smartFormat = settingsRepo.settings.first().smartFormat
                val bookId = bookDao.insert(
                    Book(
                        uri = uri.toString(),
                        title = name,
                        format = format,
                        smartFormat = smartFormat,
                    ),
                )
                if (bookId <= 0) {
                    // uri 唯一索引冲突:已在书架
                    if (announce) _importStatus.value = null
                    return@withContext null
                }

                // 3) 预读 + 目录生成(EPUB 目录来自 nav/NCX,天然精确)
                try {
                    when (format) {
                        "txt" -> {
                            if (announce) _importStatus.value = "识别编码…"
                            val loaded = textLoader.load(uri, smartFormat)
                            if (announce) _importStatus.value = "生成目录…"
                            val chapters = tocGenerator.generate(loaded.text.toString())
                            tocDao.insertAll(
                                chapters.mapIndexed { i, c ->
                                    TocEntry(bookId = bookId, title = c.title, charOffset = c.charOffset, ord = i)
                                },
                            )
                        }
                        "epub" -> {
                            if (announce) _importStatus.value = "解析 EPUB…"
                            val loaded = textLoader.loadEpub(uri)
                            tocDao.insertAll(
                                loaded.chapterOffsets.mapIndexed { i, item ->
                                    TocEntry(
                                        bookId = bookId,
                                        title = item.title,
                                        charOffset = item.offset.toLong(),
                                        ord = i,
                                        level = item.level,
                                    )
                                },
                            )
                            // 自带封面则提取展示
                            EpubCoverExtractor.extract(context, uri, coversDir, bookId)
                                ?.let { bookDao.setCover(bookId, it) }
                        }
                    }
                    if (announce) _importStatus.value = null
                    bookId
                } catch (ce: CancellationException) {
                    // 取消≠失败:回滚半成品行(NonCancellable 保证回滚执行完)后原样上抛
                    withContext(NonCancellable) { bookDao.deleteById(bookId) }
                    throw ce
                } catch (e: Exception) {
                    // 解码/目录失败:回滚 Book 行,不留僵尸条目
                    bookDao.deleteById(bookId)
                    if (announce) {
                        _importStatus.value = null
                        _importError.value = "导入失败:${e.message ?: e.javaClass.simpleName}"
                    }
                    null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (announce) {
                    _importStatus.value = null
                    _importError.value = "导入失败:${e.message ?: e.javaClass.simpleName}"
                }
                null
            }
        }
    }

    /**
     * 设置书库目录:仅记忆 URI(持久授权),不触发扫描。
     * 用户可随后随意增删书库内书籍,再主动点「扫描书库」增量入库。
     */
    fun setLibraryFolder(treeUri: Uri) {
        viewModelScope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            settingsRepo.setLibraryDir(treeUri.toString())
            _notice.value = "书库已设置,点「扫描书库」导入书籍"
        }
    }

    /** 扫描书库(增量入库)。已在扫描中则忽略;配合 [cancelLibraryScan] 可中途取消。 */
    fun startLibraryScan() {
        if (scanJob?.isActive == true) return
        _scanRunning.value = true
        scanJob = viewModelScope.launch {
            val treeUri = settingsRepo.libraryDir.firstOrNull()?.let(Uri::parse)
            if (treeUri == null) {
                _scanRunning.value = false
                _notice.value = "请先「设置书库」选择一个文件夹"
                return@launch
            }
            _importError.value = null
            _importStatus.value = "扫描书库…"
            var ok = 0
            var fail = 0
            try {
                // DocumentFile 树遍历是同步阻塞 IO,必须离开主线程;
                // 大目录可能耗时很久,collectBookFiles 内部按节点响应取消
                val candidates = withContext(Dispatchers.IO) {
                    runCatching { collectBookFiles(treeUri) }.getOrDefault(emptyList())
                }
                val existing = bookDao.getAll().map { Uri.parse(it.uri).toDedupKey() }.toSet()
                val targets = candidates.filter { it.second.toDedupKey() !in existing }
                if (targets.isEmpty()) {
                    _importStatus.value = null
                    _notice.value = if (candidates.isEmpty()) "书库文件夹中没有 TXT/EPUB" else "扫描完成:没有新书(${candidates.size} 本已入库)"
                    return@launch
                }
                targets.forEachIndexed { i, (_, uri) ->
                    _importStatus.value = "导入 ${i + 1}/${targets.size}…"
                    val id = doImport(uri, announce = false)
                    if (id != null) ok++ else fail++
                }
                _importStatus.value = null
                _notice.value = "扫描完成:导入 $ok 本" + if (fail > 0) ",另失败 $fail 本" else ""
            } catch (ce: CancellationException) {
                _importStatus.value = null
                _notice.value = "扫描已取消:已入库 $ok 本" + if (fail > 0) ",失败 $fail 本" else ""
                throw ce // 协作式取消必须重抛
            } catch (t: Throwable) {
                _importStatus.value = null
                _importError.value = t.message ?: "扫描失败"
            } finally {
                _scanRunning.value = false
                scanJob = null
            }
        }
    }

    fun cancelLibraryScan() {
        scanJob?.cancel()
    }

    /** 递归收集书籍文件(名称, URI);深度与数量设上限防失控。逐节点响应取消。 */
    private suspend fun collectBookFiles(treeUri: Uri): List<Pair<String, Uri>> {
        val ctx = coroutineContext // 捕获挂起上下文,供普通局部函数 walk 检查取消
        val out = mutableListOf<Pair<String, Uri>>()
        fun walk(file: androidx.documentfile.provider.DocumentFile, depth: Int) {
            if (depth > 6 || out.size >= 2000) return
            ctx.ensureActive() // 巨型目录时用户可中途取消
            runCatching { file.listFiles() }.getOrDefault(emptyArray()).forEach { f ->
                when {
                    f.isDirectory -> walk(f, depth + 1)
                    f.isFile -> {
                        val lower = f.name?.lowercase() ?: return@forEach
                        if (lower.endsWith(".txt") || lower.endsWith(".epub")) {
                            out += (f.name!! to f.uri)
                        }
                    }
                }
            }
        }
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri) ?: return out
        walk(root, 0)
        return out
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
}

/**
 * 外部存储文档 URI 的"文件身份":尾段文档 id(如 `primary:Books/秦吏.epub`)。
 * 单文件 picker 产出 `…/documents/document/<id>`,文件夹扫描产出
 * `…/tree/<volume>/document/<id>`——authority 路径不同,尾段 id 相同。
 */
private fun Uri.toDedupKey(): String = lastPathSegment ?: toString()

/**
 * [uri] 为指向 [dir] 之下真实文件的 file:// URI 时返回该文件,否则返回 null。
 * 以 canonical 路径判定归属:防 `../` 穿越、防误删书架外文件;目录本身/不存在/非 file 协议一律 null。
 */
internal fun fileUnderUriIn(uri: String, dir: java.io.File): java.io.File? {
    if (!uri.startsWith("file://")) return null
    val raw = uri.removePrefix("file://").substringBefore('?').substringBefore('#')
    val path = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    val file = runCatching { java.io.File(path).canonicalFile }.getOrNull() ?: return null
    val base = runCatching { dir.canonicalFile }.getOrNull() ?: return null
    return if (file.toPath().startsWith(base.toPath()) && file.isFile) file else null
}