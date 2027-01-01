package io.github.johnwoo.starread.pagination

/**
 * 章节文本 → ContentBlock 块序列(内容层的纯逻辑部分,改造方案 §2.1)。
 *
 * 归一化文本(含 `\uE000N\uE001` 图片占位符)是唯一内容来源;本构建器把章文本
 * 切成有序块序列。**平铺不变量**:所有块的 spanInChapter 恰好铺满 [0, 章文本长度),
 * 不漏字、不重字(换行符归属其前一个块;段落 span 吸收段后空行,渲染间距与原文一致)。
 *
 * - 段落块:空行分隔的文本运行;段落可含内部硬换行(原文模式的行内换行);
 * - 图片块:占位符整体成块,文字与图片不混排(占位符把文本运行切成两块);
 * - 块文本 = 章文本在 span 上的子串(构建器保证,单测校验);
 * - 标题识别不在本层:调用方把首块(或匹配章标题规则的块)升级为 [HeadingBlock]。
 */
object ChapterBlockBuilder {

    /** 占位符边界(与 EpubParser 同值;私用区,正文不可能出现)。 */
    const val IMG_OPEN = '\uE000'
    const val IMG_CLOSE = '\uE001'

    /**
     * @param chapterIndex 章索引(参与 BlockId,同 bookRevision 内稳定)。
     * @param chapterText 章内文本(全局文本的章区间子串)。
     * @param imageSource 占位符 N → 落盘文件绝对路径;null = 资源缺失。
     * @param imageDimensions 占位符 N → 固有尺寸 (宽, 高);null = 未知(测量器确定性回退)。
     */
    fun build(
        chapterIndex: Int,
        chapterText: String,
        imageSource: (Int) -> String?,
        imageDimensions: (Int) -> Pair<Int, Int>?,
    ): List<ContentBlock> {
        val blocks = mutableListOf<ContentBlock>()
        val n = chapterText.length
        var ord = 0

        var textStart = -1          // 当前文本块起点(-1 = 无)
        var paragraphBroken = false // 是否已遇空行(段落中断标记)
        var leadingBlank = false    // 首个块之前是否有空行(首块 span 从 0 起,吸收前导空行)

        fun blockId() = BlockId("c$chapterIndex-b${ord++}")

        fun flushTextBlock(end: Int) {
            val start = textStart
            textStart = -1
            paragraphBroken = false
            if (start < 0 || end <= start) return
            blocks += ParagraphBlock(
                id = blockId(),
                text = chapterText.substring(start, end),
                spanInChapter = start until end,
            )
        }

        fun addImage(placeholderIdx: Int, absStart: Int, absEnd: Int) {
            val dims = imageDimensions(placeholderIdx)
            blocks += ImageBlock(
                id = blockId(),
                spanInChapter = absStart until absEnd,
                source = imageSource(placeholderIdx),
                intrinsicWidth = dims?.first,
                intrinsicHeight = dims?.second,
            )
        }

        var pos = 0
        while (pos <= n) {
            val nl = chapterText.indexOf('\n', pos)
            val lineEnd = if (nl == -1) n else nl
            val line = chapterText.substring(pos, lineEnd)

            if (line.isEmpty()) {
                // 空行:段落中断。span 吸收空行——真正终点推迟到下一内容起点/EOF。
                if (textStart < 0 && blocks.isEmpty()) leadingBlank = true
                paragraphBroken = true
                pos = lineEnd + 1
                continue
            }

            // 非空行:若此前有空行中断,前一段落在本行起点收束(吸收空行换行)
            if (textStart >= 0 && paragraphBroken) {
                flushTextBlock(pos)
            }

            // 行内扫描占位符:文字与图片不混排
            var p = 0
            while (p < line.length) {
                if (line[p] == IMG_OPEN) {
                    val close = line.indexOf(IMG_CLOSE, p + 1)
                    val idx = if (close > 0) line.substring(p + 1, close).toIntOrNull() else null
                    if (idx != null) {
                        // 占位符前的文字(本行前缀或此前悬置的文本)→ 收束当前文本块。
                        // p == 0 时也可能有悬置文本(上一行遗留的 textStart),必须一并 flush,否则平铺断裂。
                        if (textStart >= 0 || p > 0) {
                            if (textStart < 0) textStart = pos
                            flushTextBlock(pos + p)
                        }
                        val absStart = pos + p
                        var absEnd = pos + close + 1
                        // 占位符后的换行归属图片块(换行符归属其前一个块),避免下页以空行起头
                        if (absEnd < n && chapterText[absEnd] == '\n') absEnd++
                        addImage(idx, absStart, absEnd)
                        // 占位符后的剩余(行内文字)归入下一文本块:起点 = 占位符终点
                        textStart = absEnd
                        paragraphBroken = false
                        p = close + 1
                        continue
                    }
                }
                p++
            }

            // 整行文字归入当前文本块;首块之前有空行 → span 从 0 起(吸收前导空行,保证平铺)
            if (textStart < 0) textStart = if (leadingBlank && blocks.isEmpty()) 0 else pos
            pos = lineEnd + 1
        }

        // EOF 收束:最后一段落到章末(吸收尾部换行/空行)
        if (textStart >= 0) {
            flushTextBlock(n)
        }
        return blocks
    }
}