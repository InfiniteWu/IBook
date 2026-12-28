package io.github.johnwoo.starread.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset

/**
 * 全入口统一资源上限(P0 可靠性加固)。
 *
 * 原则:
 * - 所有限制在**实际读取数据流时**累计执行,不信任 ZIP entry.size 或 Content-Length 等头部声明;
 * - TXT / EPUB / 备份 / LAN 上传共用一套口径,避免「只堵了解析器、漏了封面提取」;
 * - 单位是工程阈值,非 EPUB 标准规定;TXT 32MB 与 TextLoader 原有的产品边界告警线对齐。
 */
object ResourceLimits {
    /** TXT 原始字节上限(与产品边界 ≤20MB 级、32MB 超界口径一致)。 */
    const val MAX_TXT_BYTES = 32L * 1024 * 1024

    /** 原始 EPUB(ZIP)字节上限,适用于正文解析与封面提取两条路径。 */
    const val MAX_EPUB_BYTES = 100L * 1024 * 1024

    /** EPUB XHTML 解压文本累计字符上限(≈100MB UTF-16 堆占用)。 */
    const val MAX_EPUB_TEXT_CHARS = 50L * 1024 * 1024

    /** 单个 XHTML 解压文本字符上限。 */
    const val MAX_SINGLE_XHTML_CHARS = 20L * 1024 * 1024

    /** 单张 EPUB 图片解压字节上限。 */
    const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    /** 全书图片解压累计字节上限。 */
    const val MAX_TOTAL_IMAGE_BYTES = 100L * 1024 * 1024

    /** 全书图片数量上限。 */
    const val MAX_IMAGE_COUNT = 500

    /** 备份 JSON 字节上限。 */
    const val MAX_BACKUP_BYTES = 8L * 1024 * 1024

    /** 局域网上传字节上限(与 EPUB 原始文件上限一致)。 */
    const val MAX_UPLOAD_BYTES = MAX_EPUB_BYTES

    /** XML 嵌套深度上限(防深层嵌套 XHTML/OPF/NCX 栈或 CPU 失控)。 */
    const val MAX_XML_DEPTH = 64

    /** 可注入限额(默认即上述常量;单测用小样本验证上限行为)。 */
    data class Config(
        val maxEpubBytes: Long = MAX_EPUB_BYTES,
        val maxEpubTextChars: Long = MAX_EPUB_TEXT_CHARS,
        val maxSingleXhtmlChars: Long = MAX_SINGLE_XHTML_CHARS,
        val maxImageBytes: Long = MAX_IMAGE_BYTES,
        val maxTotalImageBytes: Long = MAX_TOTAL_IMAGE_BYTES,
        val maxImageCount: Int = MAX_IMAGE_COUNT,
        val maxXmlDepth: Int = MAX_XML_DEPTH,
    ) {
        companion object { val DEFAULT = Config() }
    }
}

/** 带上限的流式拷贝:超过 [limitBytes] 抛 IOException,写入不超过 limit 字节。 */
internal fun InputStream.copyBoundedTo(
    out: OutputStream,
    limitBytes: Long,
): Long {
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        if (total > limitBytes) {
            throw IOException("解压后超过上限 ${limitBytes / 1024 / 1024}MB")
        }
        out.write(buf, 0, n)
    }
    return total
}

/** 带上限的流读取为 UTF-8 文本(或指定字符集),防 readBytes() 一次性打爆内存。 */
internal fun InputStream.readTextBounded(
    limitBytes: Long,
    charset: Charset = Charsets.UTF_8,
): String {
    val out = ByteArrayOutputStream()
    copyBoundedTo(out, limitBytes)
    return out.toString(charset)
}
