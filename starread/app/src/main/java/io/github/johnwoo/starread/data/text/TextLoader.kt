package io.github.johnwoo.starread.data.text

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.johnwoo.starread.data.epub.EpubParser
import io.github.johnwoo.starread.encoding.CharsetDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** 加载后的书本全文。 */
class LoadedText(
    val text: String,
    val charset: CharsetDetector.Result,
)

/** EPUB 加载结果:text 内含 \uE000N\uE001 图像占位符,目录项来自 nav/NCX(含层级)。 */
class LoadedEpub(
    val text: String,
    val chapterOffsets: List<EpubParser.TocItem>,
    /** 图片目录:null 表示非 EPUB 或无图。 */
    val imageDir: File?,
)

/** uri → 稳定短哈希(书籍资源目录名)。 */
internal fun uriStableName(uri: String): String =
    MessageDigest.getInstance("SHA-1").digest(uri.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(16)

/**
 * SAF 全文加载:一次读入 → 编码探测 → 解码 → 换行归一化(\r\n / \r → \n)。
 * 字符偏移全链路以归一化后的 String 为准(TOC/进度/分页共用同一坐标系)。
 *
 * [smartFormat] 由调用方按书籍记录传入(Book.smartFormat 快照):
 * 导入时定格、阅读时回放,全局开关切换不影响已入库书籍的坐标系。
 */
@Singleton
class TextLoader @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    suspend fun load(uri: Uri, smartFormat: Boolean): LoadedText = withContext(Dispatchers.IO) {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("无法打开文件")
        } catch (e: SecurityException) {
            throw IOException("文件授权已失效,请重新导入", e)
        }
        val result = CharsetDetector.detect(bytes)
        var text = CharsetDetector.decodeFull(result, bytes)
        // 换行归一化(偏移坐标系一致性)
        if (text.contains('\r')) {
            text = text.replace("\r\n", "\n").replace('\r', '\n')
        }
        // 智能排版(书籍级快照;目录生成与阅读加载共用同一路径,坐标系天然一致)
        if (smartFormat) {
            text = TextNormalizer.smartFormat(text)
        }
        LoadedText(text, result)
    }

    /** EPUB:缓存 zip → 解析回流文本/目录 → 图片落盘(filesDir/epub/<hash>)。 */
    suspend fun loadEpub(uri: Uri): LoadedEpub = withContext(Dispatchers.IO) {
        val hash = uriStableName(uri.toString())
        val imageDir = File(context.filesDir, "epub/$hash")
        val tmp = File(context.cacheDir, "epub_$hash.zip")
        try {
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                } ?: throw IOException("无法打开文件")
            } catch (e: SecurityException) {
                throw IOException("文件授权已失效,请重新导入", e)
            }
            val result = EpubParser.parse(tmp, imageDir)
            LoadedEpub(result.text, result.chapters, if (result.imageCount > 0) imageDir else null)
        } finally {
            tmp.delete()
        }
    }
}