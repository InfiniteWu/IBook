package io.github.johnwoo.starread.reader.content

import io.github.johnwoo.starread.pagination.BlockId
import io.github.johnwoo.starread.pagination.ChapterBlockBuilder
import io.github.johnwoo.starread.pagination.ChapterContent
import io.github.johnwoo.starread.pagination.ContentBlock
import io.github.johnwoo.starread.pagination.HeadingBlock
import io.github.johnwoo.starread.pagination.ParagraphBlock
import io.github.johnwoo.starread.ui.reader.ReaderPositioning
import java.util.concurrent.ConcurrentHashMap

/**
 * 内容层(改造方案 §2.1):归一化全文 + 目录偏移 + EPUB 图片占位符 → ChapterContent。
 *
 * 坐标契约:全链路 UTF-16 全局偏移;章区间沿用 [ReaderPositioning] 的
 * chapterStart/chapterEnd(首章归零、章末取下一个严格更大 start、平偏移跳过)。
 *
 * 块构建规则:
 * - 空行切块([ChapterBlockBuilder],span 精确平铺章文本);
 * - 章首行 == 目录标题(非合成章)→ 升级为 HeadingBlock(keepWithNext),
 *   其余部分仍是段落块(span 平铺不变);
 * - 超长段落按行边界分块(单块测量成本有界,smartFormat 单换行章不致一次测完整章)。
 *
 * 图片几何:占位符 N → 落盘路径(source)+ 固有尺寸(dimensionResolver,
 * 实现方负责读头缓存);尺寸未知传 null,测量器按确定性回退规则处理。
 *
 * 线程安全:chapter()/imageDimensions 可被调度器并发调用(ConcurrentHashMap)。
 */
class ReaderContent(
    val bookRevision: String,
    private val fullText: String,
    private val positioning: ReaderPositioning,
    private val imageSource: (Int) -> String?,
    private val imageDimensions: (Int) -> Pair<Int, Int>?,
) {

    /** 单个文本块测量成本上界(字符数):超出按行边界分块。 */
    private companion object {
        const val MAX_BLOCK_TEXT_CHARS = 12_000
        const val BLOCK_CHUNK_CHARS = 8_000
    }

    private val chapters = positioning.chapters
    private val chapterCache = ConcurrentHashMap<Int, ChapterContent>()
    private val dimensionCache = ConcurrentHashMap<Int, Pair<Int, Int>?>()

    /** 缓存「已读过头但无尺寸」的占位(避免重复 IO)。 */
    private val NULL_SENTINEL = Pair(-1, -1)

    val chapterCount: Int get() = chapters.size
    val textLength: Int get() = fullText.length

    /** 偏移 → 所在章索引(与 [ReaderPositioning.chapterIndexFor] 同语义)。 */
    fun chapterIndexFor(offset: Int): Int = positioning.chapterIndexFor(offset)

    fun chapterStart(index: Int): Int = positioning.chapterStart(index).toInt()

    fun chapterEnd(index: Int): Int = positioning.chapterEnd(index)

    fun chapterTitle(index: Int): String = chapters.getOrNull(index)?.title ?: ""

    /** 章内容(惰性构建 + 缓存;构建是纯 CPU + 图片头 IO,调度器在后台线程调用)。 */
    fun chapter(index: Int): ChapterContent = chapterCache.computeIfAbsent(index) {
        val start = chapterStart(index)
        val end = chapterEnd(index).coerceIn(start, fullText.length)
        val chapterText = fullText.substring(start, end)
        val blocks = buildBlocks(index, chapterText)
        ChapterContent(
            chapterIndex = index,
            startCharOffset = start,
            endCharOffset = end,
            blocks = blocks,
        )
    }

    /** 只读窥探已缓存章内容(不触发构建;渲染侧 Main 线程消费,避免主线程 IO)。 */
    fun peekChapter(index: Int): ChapterContent? = chapterCache[index]

    /** 图片固有尺寸(带缓存;resolver 只读图片头,不解码全图)。 */
    fun imageDimensionsCached(idx: Int): Pair<Int, Int>? {
        val cached = dimensionCache[idx]
        if (cached != null) return if (cached === NULL_SENTINEL) null else cached
        val dims = runCatching { imageDimensions(idx) }.getOrNull()
        dimensionCache[idx] = dims ?: NULL_SENTINEL
        return dims
    }

    // ---------- 块构建 ----------

    private fun buildBlocks(chapterIndex: Int, chapterText: String): List<ContentBlock> {
        val blocks = ChapterBlockBuilder.build(
            chapterIndex = chapterIndex,
            chapterText = chapterText,
            imageSource = imageSource,
            imageDimensions = { idx -> imageDimensionsCached(idx) },
        )
        return promoteHeading(chapterIndex, blocks).flatMap { splitOversized(chapterIndex, it) }
    }

    /**
     * 章标题升级:首块是段落、且首行(含换行)恰为目录标题 → 拆出 HeadingBlock。
     * 合成章(无目录「正文开头」)跳过;首行不等于标题跳过(前置题名/版权页场景)。
     */
    private fun promoteHeading(chapterIndex: Int, blocks: List<ContentBlock>): List<ContentBlock> {
        val title = chapters.getOrNull(chapterIndex)?.title ?: return blocks
        if (chapters.getOrNull(chapterIndex)?.synthesized == true) return blocks
        val first = blocks.firstOrNull() as? ParagraphBlock ?: return blocks
        val text = first.text
        val nl = text.indexOf('\n')
        if (nl <= 0 || nl == text.length - 1) return blocks // 无换行/整块即换行:不拆
        val firstLine = text.substring(0, nl + 1) // 含尾换行
        if (firstLine.trim() != title.trim()) return blocks
        val span = first.spanInChapter
        val heading = HeadingBlock(
            id = first.id,
            text = firstLine,
            spanInChapter = span.first until (span.first + firstLine.length),
            level = 1,
            keepWithNext = true,
        )
        val restSpanStart = span.first + firstLine.length
        val rest = first.copy(
            id = BlockId("${first.id.value}r"),
            text = text.substring(firstLine.length),
            spanInChapter = restSpanStart until span.last + 1,
        )
        return listOf(heading, rest) + blocks.drop(1)
    }

    /** 超长段落按行边界分块:块内测量成本有界,span 平铺不变。 */
    private fun splitOversized(chapterIndex: Int, block: ContentBlock): List<ContentBlock> {
        if (block !is ParagraphBlock || block.text.length <= MAX_BLOCK_TEXT_CHARS) return listOf(block)
        val chunks = mutableListOf<ContentBlock>()
        var pos = 0
        var part = 0
        val text = block.text
        while (pos < text.length) {
            var end = minOf(pos + BLOCK_CHUNK_CHARS, text.length)
            if (end < text.length) {
                // 回退到行边界(换行符归属前一 chunk),不拆行
                val nl = text.lastIndexOf('\n', end)
                if (nl > pos) end = nl + 1
            }
            val chunkText = text.substring(pos, end)
            chunks += block.copy(
                id = BlockId("${block.id.value}p$part"),
                text = chunkText,
                spanInChapter = (block.spanInChapter.first + pos) until (block.spanInChapter.first + end),
            )
            pos = end
            part++
        }
        return chunks
    }
}