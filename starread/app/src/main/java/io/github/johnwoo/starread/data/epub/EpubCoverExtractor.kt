package io.github.johnwoo.starread.data.epub

import android.content.Context
import android.net.Uri
import io.github.johnwoo.starread.data.ResourceLimits
import io.github.johnwoo.starread.data.copyBoundedTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.util.zip.ZipFile

/**
 * EPUB 封面提取:container.xml → OPF → 封面 item。
 * 优先级:EPUB3 `properties="cover-image"` → EPUB2 `<meta name="cover">`;都没有则放弃
 * (不猜第一张图,避免拿插图当封面)。
 */
object EpubCoverExtractor {

    private class Item(val href: String, val mediaType: String, val properties: String)

    /**
     * 提取封面到 destDir/&lt;bookId&gt;.&lt;ext&gt;。
     * @return 落盘文件;无封面或任何异常返回 null(静默,不打扰导入流程)。
     */
    suspend fun extract(context: Context, uri: Uri, destDir: File, bookId: Long): String? =
        extractWithLimits(context, uri, destDir, bookId, ResourceLimits.Config.DEFAULT)

    internal suspend fun extractWithLimits(
        context: Context,
        uri: Uri,
        destDir: File,
        bookId: Long,
        limits: ResourceLimits.Config,
    ): String? = withContext(Dispatchers.IO) {
            val tmp = File(context.cacheDir, "cover_$bookId.zip")
            try {
                // 复制过程即按流限幅(100MB),不再先全量落盘再检查长度
                context.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyBoundedTo(it, limits.maxEpubBytes) }
                } ?: return@withContext null
                runCatching { extractFromZip(tmp, destDir, bookId, limits) }.getOrNull()
            } catch (_: Exception) {
                null
            } finally {
                tmp.delete()
            }
        }

    internal fun extractFromZip(
        zipFile: File,
        destDir: File,
        bookId: Long,
        limits: ResourceLimits.Config,
    ): String? =
        ZipFile(zipFile).use { zip ->
            val container = zip.getEntry("META-INF/container.xml") ?: return@use null
            val opfPath = zip.getInputStream(container).use { readContainerPath(it) }
                ?.replace('\\', '/') ?: return@use null
            val opf = zip.getEntry(opfPath) ?: return@use null
            val opfDir = opfPath.substringBeforeLast('/', "")

            val manifest = LinkedHashMap<String, Item>()
            var coverMetaId: String? = null
            zip.getInputStream(opf).use { input ->
                val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
                    setInput(input, null)
                }
                while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "item" -> {
                                val id = parser.getAttributeValue(null, "id") ?: continue
                                manifest[id] = Item(
                                    parser.getAttributeValue(null, "href") ?: "",
                                    parser.getAttributeValue(null, "media-type") ?: "",
                                    parser.getAttributeValue(null, "properties") ?: "",
                                )
                            }
                            "meta" -> if (
                                parser.getAttributeValue(null, "name") == "cover"
                            ) coverMetaId = parser.getAttributeValue(null, "content")
                        }
                    }
                    parser.next()
                }
            }

            // EPUB3 properties 优先,EPUB2 meta 兜底
            val cover = manifest.values.firstOrNull {
                it.properties.split(' ').contains("cover-image")
            } ?: coverMetaId?.let { manifest[it] } ?: return@use null

            // href 相对 OPF 目录解析(容忍 %20 等转义与 ../ 层级)
            val resolved = resolveZipPath(opfDir, cover.href) ?: return@use null
            val entry = zip.getEntry(resolved) ?: return@use null
            // entry.size 仅作快速否决;真正上限由 copyBoundedTo 在实际解压流上执行
            if (entry.isDirectory || entry.size > limits.maxImageBytes) return@use null

            val ext = when {
                cover.mediaType.contains("png") -> "png"
                cover.mediaType.contains("gif") -> "gif"
                cover.mediaType.contains("webp") -> "webp"
                else -> "jpg"
            }
            destDir.mkdirs()
            val out = File(destDir, "$bookId.$ext")
            try {
                zip.getInputStream(entry).use { input ->
                    out.outputStream().use { o -> input.copyBoundedTo(o, limits.maxImageBytes) }
                }
            } catch (_: Exception) {
                out.delete()
                return@use null
            }
            out.absolutePath
        }

    private fun readContainerPath(input: java.io.InputStream): String? {
        val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
            setInput(input, null)
        }
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                return parser.getAttributeValue(null, "full-path")
            }
            parser.next()
        }
        return null
    }

    /** 相对路径 → zip 内绝对路径(去掉前导 "/");解析失败返回 null。 */
    private fun resolveZipPath(dir: String, href: String): String? {
        val decoded = runCatching { java.net.URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
        val stack = mutableListOf<String>()
        (dir.split('/') + decoded.split('/')).forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else return null
                else -> stack += part
            }
        }
        return stack.joinToString("/").takeIf { it.isNotEmpty() }
    }
}