package io.github.johnwoo.starread.pagination

/**
 * 内容模型(Chapter-Canonical Streaming Pagination 改造,见 docs/streaming-pagination-refactor.md)。
 *
 * 归一化后的章节文本是唯一内容来源;ContentBlock 是由文本构建的有序块序列,
 * 分页核心只消费块序列,不感知 TXT/EPUB 的原始格式。
 *
 * 坐标契约(钉死):
 * - 全链路 UTF-16 code unit 偏移;
 * - [ContentBlock.spanInChapter] 为块在**章内文本**中的半开区间 [start, end);
 *   所有块的 span 必须恰好铺满章内文本(不漏、不重),换行符归属其前一个块;
 * - 文本块的 [TextBlock.text] 必须等于章内文本在 span 上的子串(构建器保证,单测校验)。
 */

/** 块标识:同 bookRevision 内稳定(章索引 + 块序号)。 */
@JvmInline
value class BlockId(val value: String)

/**
 * 内容块。[spanInChapter] 是块在章内文本中的覆盖范围(半开区间):
 * - 文本块:其文本的字符范围;
 * - 图片块:`\uE000N\uE001` 占位符的字符范围;
 * - 空块(Spacer):空范围(纯排版占位,不占文本)。
 */
sealed interface ContentBlock {
    val id: BlockId

    /** 块在章内文本中的半开区间覆盖;空块为 empty。 */
    val spanInChapter: IntRange

    /** 是否为渲染文本的块(标题/段落)。 */
    val isText: Boolean get() = this is TextBlock
}

/** 渲染文本的块:标题或段落。 */
sealed interface TextBlock : ContentBlock {
    /** 块文本(= 章内文本在 spanInChapter 上的子串)。 */
    val text: String
}

/** 章标题块。keepWithNext:标题不得孤立在页底(与下一块首行同页)。 */
data class HeadingBlock(
    override val id: BlockId,
    override val text: String,
    override val spanInChapter: IntRange,
    val level: Int = 1,
    val keepWithNext: Boolean = true,
) : TextBlock

/** 正文段落块。段落可跨页拆分(按行切分),行断点由 BlockLayout 缓存复用。 */
data class ParagraphBlock(
    override val id: BlockId,
    override val text: String,
    override val spanInChapter: IntRange,
) : TextBlock

/**
 * 图片块(EPUB 插图)。几何在分页前确定:
 * [intrinsicWidth]/[intrinsicHeight] 来自资源元数据或图片头(不解码全图);
 * 无法获知时为 null,由测量器按确定性回退规则处理。
 * [source] 为落盘文件绝对路径;null = 资源缺失(渲染占位文字,几何仍确定)。
 */
data class ImageBlock(
    override val id: BlockId,
    override val spanInChapter: IntRange,
    val source: String?,
    val intrinsicWidth: Int?,
    val intrinsicHeight: Int?,
) : ContentBlock

/** 排版占位块(预留):不占章内文本,只占固定高度。 */
data class SpacerBlock(
    override val id: BlockId,
    val heightPx: Float,
) : ContentBlock {
    override val spanInChapter: IntRange get() = IntRange.EMPTY
}

/**
 * 一章的分页输入。章首是本章唯一的规范分页起点:
 * 第 0 页从 [blocks] 首块起点开始(章标题即新一页起始内容)。
 */
data class ChapterContent(
    val chapterIndex: Int,
    /** 章起点(全书全局字符偏移)。 */
    val startCharOffset: Int,
    /** 章末(全书全局,半开上界)。 */
    val endCharOffset: Int,
    val blocks: List<ContentBlock>,
) {
    init {
        require(endCharOffset >= startCharOffset)
    }

    /** 空章:分页核心仍须产出恰好 1 个空页面。 */
    val isEmpty: Boolean get() = blocks.isEmpty()
}