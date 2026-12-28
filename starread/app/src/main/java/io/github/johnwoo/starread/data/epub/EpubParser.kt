package io.github.johnwoo.starread.data.epub

import io.github.johnwoo.starread.data.ResourceLimits
import io.github.johnwoo.starread.data.copyBoundedTo
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * EPUB 最小子集解析(DEVELOPMENT_PLAN M3):
 * - 正文回流:按 spine 顺序抽取 XHTML 的块级文本,\p/<br> 转换行;
 * - 图片:`<img src>` 落盘为 img_NNN.ext 占位符(\uE000N\uE001),不支持的格式留空渲染为〔插图〕;
 * - 目录:EPUB3 nav 文档优先,EPUB2 NCX 兜底;无目录时按 spine 生成"文件名"章;
 * - 不做:固定版式/复杂 CSS/JS/字体嵌入(PoC 门禁决策,见提交记录)。
 *
 * 纯 java.io + XmlPullParser(平台内置,无新增依赖)。
 */
object EpubParser {

    /** 图像占位符边界(私用区,正文不可能出现)。 */
    const val IMG_OPEN = '\uE000'
    const val IMG_CLOSE = '\uE001'

    class EpubParseResult(
        val title: String?,
        /** 全书回流文本(图片以 \uE000N\uE001 占位)。 */
        val text: String,
        /** 目录项(标题/全局字符偏移/层级),层级来自 NCX navPoint 或 nav 文档嵌套。 */
        val chapters: List<TocItem>,
        /** 实际落盘的图片数(= 占位符 N 的上界)。 */
        val imageCount: Int,
    )

    /** 目录项:level = 嵌套深度(0 为顶层)。 */
    data class TocItem(val title: String, val offset: Int, val level: Int)

    private class ManifestItem(val href: String, val mediaType: String, val properties: String)

    /**
     * @param imagesDir 非空时把 spine 里出现的图片解出到该目录,命名 img_%03d.<ext>;
     *                  为 null 时仅计数不落盘。
     */
    fun parse(zipFile: File, imagesDir: File?): EpubParseResult =
        parse(zipFile, imagesDir, ResourceLimits.Config.DEFAULT)

    internal fun parse(
        zipFile: File,
        imagesDir: File?,
        limits: ResourceLimits.Config,
    ): EpubParseResult {
        return ZipFile(zipFile).use { zip ->
            // ---- container.xml → OPF ----
            val container = zip.getEntry("META-INF/container.xml")
                ?: throw IllegalArgumentException("缺少 META-INF/container.xml,不是合法 EPUB")
            val opfPath = zip.getInputStream(container).use { parseContainerPath(it) }
            val opfDir = opfPath.substringBeforeLast('/', "")

            // ---- OPF:manifest / spine / metadata ----
            val manifest = LinkedHashMap<String, ManifestItem>()
            val spineIds = mutableListOf<String>()
            var tocId: String? = null
            var bookTitle: String? = null
            zip.getInputStream(zip.getEntry(opfPath) ?: throw IllegalArgumentException("OPF 不存在: $opfPath")).use { input ->
                val parser = newParser(input)
                var inMetadataTitle = false
                while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                    if (parser.depth > limits.maxXmlDepth) throw IOException("OPF 嵌套过深")
                    val event = parser.eventType
                    when {
                        event == XmlPullParser.START_TAG -> when (parser.name) {
                            // OCF 规范:toc 属性在 <spine> 上(OPF 2.0);<package> 上
                            // 也读一次以兼容个别打包器,但标准位置是 spine
                            "package", "spine" ->
                                tocId = tocId ?: parser.getAttributeValue(null, "toc")
                            "dc:title" -> inMetadataTitle = true
                            "item" -> {
                                val id = parser.getAttributeValue(null, "id") ?: continue
                                manifest[id] = ManifestItem(
                                    href = parser.getAttributeValue(null, "href") ?: "",
                                    mediaType = parser.getAttributeValue(null, "media-type") ?: "",
                                    properties = parser.getAttributeValue(null, "properties") ?: "",
                                )
                            }
                            "itemref" -> parser.getAttributeValue(null, "idref")?.let { spineIds += it }
                        }
                        event == XmlPullParser.TEXT && inMetadataTitle ->
                            bookTitle = parser.text?.trim()?.takeIf { it.isNotEmpty() } ?: bookTitle
                        event == XmlPullParser.END_TAG && parser.name == "dc:title" -> inMetadataTitle = false
                    }
                    parser.next()
                }
            }

            val spineEntries = spineIds.mapNotNull { manifest[it] }
            // 解析后的 URL → spine 下标(目录 href 用)
            val urlToSpine = HashMap<String, Int>()
            spineEntries.forEachIndexed { i, item ->
                urlToSpine.putIfAbsent(resolveUrl(opfDir, item.href), i)
            }

            // ---- 正文流(累计文本与图片数量设硬上限,防 ZIP Bomb / 图片洪泛) ----
            val text = StringBuilder()
            val spineStart = IntArray(spineEntries.size)
            val imageHrefs = mutableListOf<String>()
            spineEntries.forEachIndexed { i, item ->
                spineStart[i] = text.length
                val url = resolveUrl(opfDir, item.href)
                val entry = url.removePrefix("/").let { candidate ->
                    zip.getEntry(candidate) ?: zip.getEntry(item.href) // 允许 OPF 写相对/绝对两种风格
                } ?: return@forEachIndexed
                if (item.mediaType.contains("xhtml") || item.mediaType.contains("html")) {
                    extractXhtml(zip, entry, text, imageHrefs, url.substringBeforeLast('/', ""), limits)
                }
                // 其余类型(图片/CSS/字体)不作为正文
            }

            // ---- \n 压缩(偏移重映射:目录偏移跟着坐标系走,不再漂移)----
            // 必须在目录解算前完成:章节偏移取压缩后的映射值
            val squeezed = squeezeWithOffsets(text.toString(), spineStart)

            // ---- 目录 ----
            val navMap = mutableListOf<Triple<String, Int, Int>>() // (标题, spine 下标, 层级)
            val ncxItem = tocId?.let { manifest[it] }?.takeIf { it.mediaType.contains("ncx") }
            if (ncxItem != null) {
                val entry = zip.getEntry(resolveUrl(opfDir, ncxItem.href).removePrefix("/"))
                    ?: zip.getEntry(ncxItem.href)
                entry?.let { doc ->
                    zip.getInputStream(doc).use { parseNcx(it, doc.name.substringBeforeLast('/', ""), urlToSpine, navMap, limits) }
                }
            }
            if (navMap.isEmpty()) {
                // EPUB3:manifest 里 properties 含 nav 的 XHTML
                val navItem = manifest.values.firstOrNull {
                    it.properties.split(' ').contains("nav") &&
                        (it.mediaType.contains("xhtml") || it.mediaType.contains("html"))
                }
                val entry = navItem?.let {
                    zip.getEntry(resolveUrl(opfDir, it.href).removePrefix("/")) ?: zip.getEntry(it.href)
                }
                entry?.let { doc ->
                    zip.getInputStream(doc).use { parseNavXhtml(it, doc.name.substringBeforeLast('/', ""), urlToSpine, navMap, limits) }
                }
            }

            // nav 空 → 按 spine 顺序合成目录(标题取文件名)
            if (navMap.isEmpty()) {
                spineEntries.forEachIndexed { i, item ->
                    val name = item.href.substringAfterLast('/').substringBefore('.').substringBefore('?')
                    if (name.isNotBlank()) navMap += Triple(name, i, 0)
                }
            }

            // spine 下标 → 全局偏移(压缩后坐标);稳定排序保持同级文档顺序
            val chapters = navMap
                .mapNotNull { (title, spineIdx, level) ->
                    val off = squeezed.offsets.getOrNull(spineIdx) ?: return@mapNotNull null
                    TocItem(title.trim(), off, level)
                }
                .sortedBy { it.offset }
                .distinctBy { it.offset to it.title }

            // ---- 图片落盘(单图 + 总量 + 数量三重上限,实际读流计数) ----
            if (imageHrefs.size > limits.maxImageCount) {
                throw IOException("图片数量超过上限 ${limits.maxImageCount}")
            }
            var imageCount = 0
            var imageBytesBudget = limits.maxTotalImageBytes
            if (imagesDir != null) {
                imagesDir.mkdirs()
                imageHrefs.forEachIndexed { idx, href ->
                    val candidate = idx.toString().padStart(3, '0')
                    if (hasImage(imagesDir, candidate)) {
                        imageCount = maxOf(imageCount, idx + 1)
                        return@forEachIndexed
                    }
                    val entry = zip.getEntry(href.removePrefix("/")) ?: zip.getEntry(href)
                    if (entry == null || entry.isDirectory) return@forEachIndexed
                    val ext = href.substringAfterLast('.', "bin").lowercase()
                        .takeIf { it.length in 2..5 && it != entry.name } ?: "bin"
                    val out = File(imagesDir, "img_$candidate.$ext")
                    // 单图字节上限 + 全书累计预算;失败清理半截文件
                    try {
                        val limit = minOf(limits.maxImageBytes, imageBytesBudget)
                        val written = zip.getInputStream(entry).use { input ->
                            out.outputStream().use { o -> input.copyBoundedTo(o, limit) }
                        }
                        imageBytesBudget -= written
                    } catch (_: Exception) {
                        out.delete()
                    }
                    imageCount = idx + 1
                }
            } else {
                imageCount = imageHrefs.size
            }

            EpubParseResult(bookTitle, squeezed.text, chapters, imageCount)
        }
    }

    /** squeezeWithOffsets 的输出:压缩后文本 + 旧坐标→新坐标映射。 */
    internal class Squeezed(val text: String, val offsets: IntArray)

    /**
     * \n 压缩(≥3 连续 → 2)+ 首尾空白裁剪,同时把 [markers] 里的旧偏移
     * 逐一映射到新文本坐标。语义与 `s.replace(Regex("\n{3,}"), "\n\n").trim()`
     * 完全一致,但目录偏移不再因压缩漂移。markers 须升序。
     */
    internal fun squeezeWithOffsets(raw: String, markers: IntArray): Squeezed {
        val mapped = IntArray(markers.size)
        var start = 0
        var end = raw.length
        while (start < end && raw[start].isWhitespace()) start++
        while (end > start && raw[end - 1].isWhitespace()) end--
        var mi = 0
        // trim 掉的头部之前的标记 → 0
        while (mi < markers.size && markers[mi] <= start) {
            mapped[mi] = 0
            mi++
        }
        if (start >= end) {
            val out = StringBuilder(0)
            while (mi < markers.size) {
                mapped[mi] = 0
                mi++
            }
            return Squeezed(out.toString(), mapped)
        }
        val out = StringBuilder(end - start)
        var run = 0
        var j = start
        while (j < end) {
            while (mi < markers.size && markers[mi] == j) {
                mapped[mi] = out.length
                mi++
            }
            val c = raw[j]
            if (c == '\n') {
                run++
                if (run <= 2) out.append(c)
            } else {
                run = 0
                out.append(c)
            }
            j++
        }
        // 尾部被裁掉的标记 → 输出末尾
        while (mi < markers.size) {
            mapped[mi] = out.length
            mi++
        }
        return Squeezed(out.toString(), mapped)
    }

    // ---------- 解析辅助 ----------

    private fun hasImage(dir: File, paddedIdx: String): Boolean =
        dir.listFiles()?.any { it.name.startsWith("img_$paddedIdx.") } == true

    private fun newParser(input: InputStream): XmlPullParser =
        XmlPullParserFactory.newInstance().newPullParser().apply {
            setInput(input, null) // 让 XmlPullParser 按 XML 声明识别编码
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        }

    private fun parseContainerPath(input: InputStream): String {
        val parser = newParser(input)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                return parser.getAttributeValue(null, "full-path")
                    ?: throw IllegalArgumentException("container.xml rootfile 缺 full-path")
            }
            parser.next()
        }
        throw IllegalArgumentException("container.xml 无 rootfile")
    }

    /** href 相对 OPF 目录拼接;容忍 ../ 与 ./。 */
    private fun resolveUrl(opfDir: String, href: String): String {
        val base = href.substringBefore('#') // 去 fragment
        val joined = if (opfDir.isEmpty()) base else "$opfDir/$base"
        // 归一化 .. 与 .
        val parts = ArrayDeque<String>()
        joined.split('/').forEach { seg ->
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/")
    }

    // ---------- XHTML → 文本 ----------

    private val BLOCK_TAGS = setOf(
        "p", "div", "section", "article", "header", "footer", "aside", "main", "nav",
        "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "li", "ul", "ol", "dl", "dt", "dd",
        "table", "tr", "br", "hr", "pre", "figure", "figcaption",
    )
    private val SKIP_TAGS = setOf("script", "style", "head")

    private fun extractXhtml(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
        out: StringBuilder,
        imageHrefs: MutableList<String>,
        chapterDir: String,
        limits: ResourceLimits.Config,
    ) {
        var skipDepth = 0
        var chapterChars = 0L
        zip.getInputStream(entry).use { stream ->
            val parser = newParser(stream)
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.depth > limits.maxXmlDepth) {
                    throw IOException("XHTML 嵌套过深")
                }
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> when {
                        SKIP_TAGS.contains(parser.name) -> skipDepth++
                        parser.name == "img" -> {
                            val src = parser.getAttributeValue(null, "src")
                            if (!src.isNullOrBlank() && !src.startsWith("data:")) {
                                if (imageHrefs.size >= limits.maxImageCount) {
                                    throw IOException("图片数量超过上限 ${limits.maxImageCount}")
                                }
                                // src 相对章节文件所在目录解析;正文流里同步写入占位符
                                // \uE000N\uE001,渲染层据此切出 IMAGE 段
                                imageHrefs += resolveUrl(chapterDir, src)
                                val placeholderIdx = imageHrefs.size - 1
                                out.append(IMG_OPEN).append(placeholderIdx).append(IMG_CLOSE)
                            }
                        }
                        BLOCK_TAGS.contains(parser.name) -> appendLineBreak(out)
                    }
                    XmlPullParser.TEXT -> if (skipDepth == 0) {
                        val chunk = parser.text ?: ""
                        chapterChars += chunk.length
                        if (chapterChars > limits.maxSingleXhtmlChars ||
                            out.length.toLong() + chunk.length > limits.maxEpubTextChars
                        ) {
                            throw IOException("XHTML 解压文本超过上限")
                        }
                        out.append(chunk)
                    }
                    XmlPullParser.END_TAG -> when {
                        SKIP_TAGS.contains(parser.name) -> if (skipDepth > 0) skipDepth--
                        BLOCK_TAGS.contains(parser.name) -> appendLineBreak(out)
                    }
                }
                parser.next()
            }
        }
        appendLineBreak(out)
    }

    private fun appendLineBreak(sb: StringBuilder) {
        if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
    }

    // ---------- NCX(EPUB2) ----------

    private fun parseNcx(
        input: InputStream,
        baseDir: String,
        urlToSpine: Map<String, Int>,
        out: MutableList<Triple<String, Int, Int>>,
        limits: ResourceLimits.Config,
    ) {
        var title: String? = null
        var inText = false
        var navDepth = 0 // navPoint 嵌套深度
        val parser = newParser(input)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > limits.maxXmlDepth) throw IOException("NCX 嵌套过深")
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "navPoint" -> navDepth++
                    "text" -> { inText = true; title = null }
                    "content" -> {
                        val src = parser.getAttributeValue(null, "src")
                        if (src != null && title != null) {
                            resolveChapterSrc(src, baseDir, urlToSpine)?.let {
                                out += Triple(title!!, it, (navDepth - 1).coerceAtLeast(0))
                            }
                        }
                        title = null
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "navPoint" && navDepth > 0) navDepth--
                XmlPullParser.TEXT -> if (inText) {
                    title = parser.text
                    inText = false
                }
            }
            parser.next()
        }
    }

    // ---------- nav 文档(EPUB3) ----------

    private fun parseNavXhtml(
        input: InputStream,
        baseDir: String,
        urlToSpine: Map<String, Int>,
        out: MutableList<Triple<String, Int, Int>>,
        limits: ResourceLimits.Config,
    ) {
        var listDepth = 0 // ol/ul 嵌套深度
        val parser = newParser(input)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.depth > limits.maxXmlDepth) throw IOException("nav 文档嵌套过深")
            when {
                parser.eventType == XmlPullParser.START_TAG &&
                    (parser.name == "ol" || parser.name == "ul") -> listDepth++
                parser.eventType == XmlPullParser.END_TAG &&
                    (parser.name == "ol" || parser.name == "ul") -> if (listDepth > 0) listDepth--
                parser.eventType == XmlPullParser.START_TAG && parser.name == "a" -> {
                val href = parser.getAttributeValue(null, "href")
                // a 的文本直到 </a>
                val sb = StringBuilder()
                var depth = 1
                while (depth > 0 && parser.eventType != XmlPullParser.END_DOCUMENT) {
                    parser.next()
                    when (parser.eventType) {
                        XmlPullParser.START_TAG -> if (parser.name == "a") depth++
                        XmlPullParser.END_TAG -> if (parser.name == "a") depth--
                        XmlPullParser.TEXT -> sb.append(parser.text)
                    }
                }
                val title = sb.toString().trim()
                if (!href.isNullOrBlank() && title.isNotEmpty()) {
                    resolveChapterSrc(href, baseDir, urlToSpine)?.let {
                        out += Triple(title, it, (listDepth - 1).coerceAtLeast(0))
                    }
                }
                }
            }
            parser.next()
        }
    }

    /**
     * nav/NCX 里的 href → spine 下标。
     * 先以目录文档所在目录为基准做严格相对路径解析(消除同名文件歧义),
     * 严格匹配失败才回退尾段模糊匹配以兼容不规范打包器。
     */
    internal fun resolveChapterSrc(
        href: String,
        baseDir: String,
        urlToSpine: Map<String, Int>,
    ): Int? {
        val clean = href.substringBefore('#')
        if (clean.isBlank()) return null
        val resolved = resolveUrl(baseDir, clean)
        urlToSpine[resolved]?.let { return it }
        val decoded = runCatching { java.net.URLDecoder.decode(resolved, "UTF-8") }.getOrNull()
        decoded?.let { urlToSpine[it]?.let { idx -> return idx } }
        urlToSpine["/$resolved"]?.let { return it }
        // 回退:仅在前缀严格匹配全部失败时使用
        val tail = clean.substringAfterLast('/')
        urlToSpine.forEach { (url, idx) ->
            if (url.endsWith("/$tail") || url == clean || url.endsWith("/$clean")) return idx
        }
        return urlToSpine[tail]
    }
}