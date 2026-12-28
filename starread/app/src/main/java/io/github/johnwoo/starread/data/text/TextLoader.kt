package io.github.johnwoo.starread.data.text

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.johnwoo.starread.data.ResourceLimits
import io.github.johnwoo.starread.data.copyBoundedTo
import io.github.johnwoo.starread.data.epub.EpubImageCache
import io.github.johnwoo.starread.data.epub.EpubParser
import io.github.johnwoo.starread.encoding.CharsetDetector
import io.github.johnwoo.starread.encoding.StreamingTextDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** 加载后的书本全文。 */
class LoadedText(
    val text: TextContent,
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
 * SAF 加载:TXT 走单遍流式管线(前缀探测编码 → CharsetDecoder 增量解码 →
 * 换行归一化 → 智能排版逐行喂入),全程只持有一份输出 StringBuilder,
 * 不再有「整读 bytes + 全量解码 String + 归一化/排版副本」的峰值叠加。
 *
 * 容量 Strategy:SAF 流拿不到文件总长,无法外推预分配,靠 StringBuilder
 * 倍增增长(倍增拷贝总量 ≈2×终值;产品上限 20MB 下为 ~80MB memcpy,可忽略)。
 *
 * 字符偏移全链路以管线输出为准(TOC/进度/分页/书签共用同一坐标系)。
 *
 * [smartFormat] 由调用方按书籍记录传入(Book.smartFormat 快照):
 * 导入时定格、阅读时回放,全局开关切换不影响已入库书籍的坐标系。
 */
@Singleton
class TextLoader @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    suspend fun load(uri: Uri, smartFormat: Boolean): LoadedText = withContext(Dispatchers.IO) {
        val raw = try {
            context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开文件")
        } catch (e: SecurityException) {
            throw IOException("文件授权已失效,请重新导入", e)
        }
        raw.use { input ->
            // 1) 前缀采样:编码探测只需要头部(Detector 本身也只采样 64KB)
            val prefix = ByteArray(PROBE_BYTES)
            var filled = 0
            while (filled < prefix.size) {
                val n = input.read(prefix, filled, prefix.size - filled)
                if (n < 0) break
                filled += n
            }
            val probe = if (filled == prefix.size) prefix else prefix.copyOf(filled)
            val result = CharsetDetector.detect(probe)
            val (charset, skip) = CharsetDetector.streamingCharset(result, probe)

            // 2) 单遍管线:前缀(去 BOM)接原流,解码/归一化/排版一气呵成
            val counted = CountingStream(
                SequenceInputStream(
                    ByteArrayInputStream(probe, skip, probe.size - skip),
                    /** 收尾时不关闭原流(由外层 use 统一负责)。 */
                    object : FilterInputStream(input) {
                        override fun close() { /* no-op */ }
                    },
                )
            )
            val out = StringBuilder(DEFAULT_CAPACITY)
            streamingLoad(counted, charset, smartFormat, out)
            LoadedText(SingleChunkTextContent(out.toString()), result)
        }
    }

    private fun streamingLoad(
        input: InputStream,
        charset: java.nio.charset.Charset,
        smartFormat: Boolean,
        out: StringBuilder,
    ) {
        if (!smartFormat) {
            StreamingTextDecoder.readNormalized(input, charset) { out.append(it) }
            return
        }
        val proc = SmartFormatProcessor()
        val line = StringBuilder()
        StreamingTextDecoder.readNormalized(input, charset) { c ->
            if (c == '\n') {
                proc.feedLine(line.toString())
                line.setLength(0)
            } else {
                line.append(c)
            }
        }
        // EOF 尾行(无换行收尾)
        if (line.isNotEmpty()) proc.feedLine(line.toString())
        out.append(proc.finish())
    }

    /** EPUB:缓存 zip(顺带算 size+CRC32 内容指纹)→ 解析文本/目录 → 图片落盘(版本化目录)。 */
    suspend fun loadEpub(uri: Uri): LoadedEpub = withContext(Dispatchers.IO) {
        val hash = uriStableName(uri.toString())
        val tmp = File(context.cacheDir, "epub_$hash.zip")
        try {
            val crc = java.util.zip.CRC32()
            var size = 0L
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            size += n
                            if (size > ResourceLimits.MAX_EPUB_BYTES) {
                                throw IOException("EPUB 超过 ${ResourceLimits.MAX_EPUB_BYTES / 1024 / 1024}MB 上限")
                            }
                            crc.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                } ?: throw IOException("无法打开文件")
            } catch (e: SecurityException) {
                throw IOException("文件授权已失效,请重新导入", e)
            }
            val uriStr = uri.toString()
            val dirName = EpubImageCache.dirName(uriStr, size, crc.value)
            EpubImageCache.prune(context, uriStr, dirName)
            val imageDir = File(context.filesDir, "epub/$dirName")
            val result = EpubParser.parse(tmp, imageDir)
            LoadedEpub(result.text, result.chapters, if (result.imageCount > 0) imageDir else null)
        } finally {
            tmp.delete()
        }
    }

    private companion object {
        /** 编码探测前缀:检测器只用 64KB,取 128KB 富余。 */
        const val PROBE_BYTES = 128 * 1024

        /** 初始容量:SAF 无总长可外推,取小值靠倍增(见类注释;倍增拷贝总量 ≈2×终值)。 */
        const val DEFAULT_CAPACITY = 1 shl 16

    }
}

/**
 * 只计数不缓冲的透传流,同时在**实际读流**上执行 TXT 硬上限(32MB)。
 * 超限直接抛 IOException(不返回超限数据),由导入/阅读页统一提示。
 */
private class CountingStream(
    private val inner: java.io.InputStream,
    private val limitBytes: Long = ResourceLimits.MAX_TXT_BYTES,
) : FilterInputStream(inner) {
    var bytes: Long = 0
        private set

    private fun charge(n: Int) {
        if (bytes + n > limitBytes) {
            throw IOException("文件超过 ${limitBytes / 1024 / 1024}MB 上限")
        }
        bytes += n
    }

    override fun read(): Int {
        val r = inner.read()
        if (r >= 0) charge(1)
        return r
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = inner.read(b, off, len)
        if (n > 0) charge(n)
        return n
    }
}