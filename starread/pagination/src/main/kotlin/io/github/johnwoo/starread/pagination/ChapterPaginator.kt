package io.github.johnwoo.starread.pagination

/**
 * 章节规范分页核心(Chapter-Canonical Streaming Pagination)。
 *
 * 契约(改造方案 §3/§7,本类是不变量 1–11 的唯一实现点):
 * - 章首是本章唯一规范分页起点:第 0 页从首个块起点开始;页面不跨章;无哨兵页;
 * - [nextPage] 每次只正向产出一页,禁止整章预计算;
 * - 页面区间为半开字符区间 [start, end),相邻页 prev.end == next.start,内容不丢不重;
 * - 空章产出恰好 1 个空页面;
 * - 上一页/定位/上一章末页一律复用同一正向算法(章首重放),无反向排版;
 * - 重放必须走 [BlockLayoutCache](行断点复用),不重复测量;
 * - 纯同步纯逻辑:无 Compose/Android/协程依赖,调度层负责后台执行与取消。
 *
 * 与方案文档的签名差异(语义不变的工程取舍):
 * - 方法为同步而非 suspend(模块不引协程依赖,由 Scheduler 包 withContext);
 * - previousPage 的缓存优先由调度层完成,本方法提供重放兜底;
 * - PageResult.ChapterEnd 无载荷(调用方手里已有最后一页)。
 */
class StreamingChapterPaginator {

    /** 章首起点(唯一规范分页起点)。 */
    fun startCursor(): PaginationCursor = PaginationCursor(blockIndex = 0)

    /**
     * 从 [cursor] 起正向生成恰好一页。
     *
     * @param bookRevision 内容版本标识(参与 PageKey)。
     * @param chapter 章内容(块序列)。
     * @param cursor 推进位置([startCursor] 为章首)。
     * @param config 页面排版配置。
     * @param measurer 布局测量器。
     * @param blockLayouts 段落布局缓存(重放复用)。
     */
    fun nextPage(
        bookRevision: String,
        chapter: ChapterContent,
        cursor: PaginationCursor,
        config: PageLayoutConfig,
        measurer: LayoutMeasurer,
        blockLayouts: BlockLayoutCache,
    ): PageResult {
        // ---- 空章:恰好 1 个空页面(start == end),之后 ChapterEnd ----
        if (chapter.blocks.isEmpty()) {
            if (cursor.pageIndex > 0) return PageResult.ChapterEnd
            val page = PageContent(
                key = PageKey(bookRevision, config.fingerprint, chapter.chapterIndex, PageStart(0)),
                chapterIndex = chapter.chapterIndex,
                pageIndex = cursor.pageIndex,
                startCharOffset = chapter.startCharOffset,
                endCharOffset = chapter.startCharOffset,
                fragments = emptyList(),
            )
            return PageResult.Success(page, cursor.copy(pageIndex = cursor.pageIndex + 1), isLastInChapter = true)
        }

        // ---- 游标归一:越过文本块末尾 → 推进到下一块(防御,正常游标不会触发) ----
        var bi = cursor.blockIndex
        var off = cursor.charOffsetInBlock
        while (bi < chapter.blocks.size) {
            val b = chapter.blocks[bi]
            if (b is TextBlock && off >= b.text.length) {
                bi++
                off = 0
            } else {
                break
            }
        }
        if (bi >= chapter.blocks.size) return PageResult.ChapterEnd

        // 本页起点(页面身份与 start 偏移的唯一来源)
        val startBi = bi
        val startOff = off

        val limit = config.lineLimit
        var used = 0f
        val fragments = mutableListOf<PageFragment>()

        while (bi < chapter.blocks.size) {
            val block = chapter.blocks[bi]
            val isPageStart = fragments.isEmpty()

            when (block) {
                is SpacerBlock -> {
                    if (!isPageStart && used + block.heightPx > limit) {
                        return finishPage(bookRevision, chapter, config, startBi, startOff, bi, off, cursor.pageIndex, fragments)
                    }
                    used += block.heightPx
                    bi++
                    off = 0
                }

                is ImageBlock -> {
                    val rect = measurer.measureImage(block, config)
                    val need = rect.heightPx + 2f * config.imagePaddingPx
                    val spacing = if (isPageStart) 0f else config.paragraphSpacingPx
                    if (!isPageStart && used + spacing + need > limit) {
                        return finishPage(bookRevision, chapter, config, startBi, startOff, bi, off, cursor.pageIndex, fragments)
                    }
                    fragments += PageFragment.Image(bi, rect)
                    used += spacing + need
                    bi++
                    off = 0
                }

                is TextBlock -> {
                    val layout = blockLayouts.getOrMeasure(bookRevision, block, config.text, measurer)
                    if (layout.lines.isEmpty()) {
                        // 防御:空文本块不占高度
                        bi++
                        off = 0
                        continue
                    }
                    val spacing = if (isPageStart) 0f else config.paragraphSpacingPx
                    val blockBase = used + spacing

                    // 起始行:第一条 endOffset > off 的行(页边界恒为行边界,off 不会落在行中)
                    val li = firstLineIndex(layout, off)
                    if (li >= layout.lines.size) {
                        bi++
                        off = 0
                        continue
                    }
                    val firstStart = layout.lines[li].startOffset
                    // 续排页从块中部开始时,行底以「首个放置行顶」为基准折算到页内坐标。
                    val firstTop = layout.lines[li].top

                    // keep-with-next 组预检:标题 + 下一块首单元必须同页。
                    // 放不下整组且本页已有内容 → 整组移到下一页;
                    // 本页为空 → 贪心放置(至少首行,防死循环;极端溢出策略见方案 §3.1)。
                    if (block is HeadingBlock && block.keepWithNext) {
                        val next = chapter.blocks.getOrNull(bi + 1)
                        if (next != null) {
                            val headingSpan = layout.lines[layout.lines.size - 1].bottom - firstTop
                            val groupExtra = nextFirstUnitHeight(next, config, measurer, blockLayouts, bookRevision)
                            if (!isPageStart && blockBase + headingSpan + groupExtra > limit) {
                                return finishPage(bookRevision, chapter, config, startBi, startOff, bi, off, cursor.pageIndex, fragments)
                            }
                        }
                    }

                    // 首行放不下:本页为空(超高行,整行高于一页)→ 强制放置保证推进;
                    // 本页已有内容 → 整块移到下一页(游标停在块首,不丢内容)。
                    val firstLineBottom = blockBase + layout.lines[li].bottom - firstTop
                    if (firstLineBottom > limit) {
                        if (isPageStart) {
                            // 强制放置的片段同样剔除尾换行(块未取尽时;幻影行治理,见下)
                            val forcedEnd = layout.lines[li].endOffset
                            fragments += PageFragment.Text(bi, firstStart, stripTrailingNewline(block, firstStart, forcedEnd))
                            return finishPage(
                                bookRevision, chapter, config, startBi, startOff,
                                bi, layout.lines[li].endOffset, cursor.pageIndex, fragments,
                            )
                        }
                        return finishPage(bookRevision, chapter, config, startBi, startOff, bi, off, cursor.pageIndex, fragments)
                    }

                    // 逐行放置。行区间平铺块文本:placedEnd = 最后放置行的覆盖终点
                    // (= 下一行起点;行尾换行符归属本行)。
                    var placedEnd = -1
                    var i = li
                    while (i < layout.lines.size) {
                        val line = layout.lines[i]
                        val bottom = blockBase + line.bottom - firstTop
                        if (bottom > limit) break
                        placedEnd = line.endOffset
                        used = bottom
                        i++
                    }
                    check(placedEnd >= 0) { "text block placed no line — paginator bug" }
                    // 渲染契约(2027-01-01 真机契约测试实测裁决):片段独立重排的行数
                    // = 换行数 + 1,任何以换行结尾的片段都会多出一行幻影空行,高度超
                    // 分页预留 → 页底截行。故**所有**文本片段(整块或部分)一律剔除尾部
                    // 换行:片段起点为行边界、结尾无换行 ⇒ 贪心重排与块内测量逐行一致。
                    // 页 end 偏移仍取行边界 placedEnd(换行不可见,进度/定位不受影响);
                    // 片段终点与 placedEnd 之间的间隙字符只可能是换行,永不渲染,下一页
                    // 从下一行起点续排,内容不丢不重。
                    val fragEnd = stripTrailingNewline(block, firstStart, placedEnd)
                    if (fragEnd > firstStart) {
                        fragments += PageFragment.Text(bi, firstStart, fragEnd)
                    }

                    if (i >= layout.lines.size) {
                        // 块取尽 → 推进到下一块,继续填本页
                        bi++
                        off = 0
                    } else {
                        // 页满:游标停在下一行起点,下一页从此续排
                        return finishPage(bookRevision, chapter, config, startBi, startOff, bi, placedEnd, cursor.pageIndex, fragments)
                    }
                }
            }
        }

        // 章内容取尽:本页 end = 章末
        return finishPage(bookRevision, chapter, config, startBi, startOff, bi, off, cursor.pageIndex, fragments)
    }

    /**
     * 章内重放:从章首逐页正向生成,返回包含 [targetCharOffset](全局偏移)的规范页。
     * 半开区间判定:start ≤ target < end;恰落页边界的目标归后一页(不变量)。
     * 目标越界钳制到章内容范围。
     */
    fun pageContaining(
        bookRevision: String,
        chapter: ChapterContent,
        targetCharOffset: Int,
        config: PageLayoutConfig,
        measurer: LayoutMeasurer,
        blockLayouts: BlockLayoutCache,
    ): PageContent {
        val target = targetCharOffset.coerceIn(chapter.startCharOffset, chapter.endCharOffset)
        var cursor = startCursor()
        var last: PageContent? = null
        while (true) {
            val success = nextPage(bookRevision, chapter, cursor, config, measurer, blockLayouts)
                as? PageResult.Success ?: break
            val page = success.page
            if (page.startCharOffset <= target && target < page.endCharOffset) return page
            last = page
            cursor = success.nextCursor
        }
        return last ?: error("chapter produced no pages")
    }

    /**
     * 章内上一页(重放兜底;调度层应优先查页面缓存)。
     * 从章首重放到 [current] 所在页,返回其前一页;current 是本章第 0 页时返回 null。
     */
    fun previousPage(
        bookRevision: String,
        chapter: ChapterContent,
        current: PageContent,
        config: PageLayoutConfig,
        measurer: LayoutMeasurer,
        blockLayouts: BlockLayoutCache,
    ): PageContent? {
        var prev: PageContent? = null
        var cursor = startCursor()
        while (true) {
            val success = nextPage(bookRevision, chapter, cursor, config, measurer, blockLayouts)
                as? PageResult.Success ?: break
            val page = success.page
            if (page.startCharOffset == current.startCharOffset) return prev
            prev = page
            cursor = success.nextCursor
        }
        // current 不在规范序列中(理论不发生):退化为重放找不到 → null
        return null
    }

    /**
     * 上一章最后一页 = 从章首正向重放到末尾(跨章上一页用)。
     * 空章返回其唯一空页。
     */
    fun lastPageOfChapter(
        bookRevision: String,
        chapter: ChapterContent,
        config: PageLayoutConfig,
        measurer: LayoutMeasurer,
        blockLayouts: BlockLayoutCache,
    ): PageContent {
        var cursor = startCursor()
        var last: PageContent? = null
        while (true) {
            val success = nextPage(bookRevision, chapter, cursor, config, measurer, blockLayouts)
                as? PageResult.Success ?: break
            last = success.page
            cursor = success.nextCursor
        }
        return last ?: error("chapter produced no pages")
    }

    // ---------- 内部 ----------

    /**
     * 收束本页:[startBi, startOff) 为页起点(页面身份),[bi, off) 为下一页游标。
     * end 偏移 = 游标章内相对偏移;游标越过章末时钳到章末(半开区间上界)。
     */
    private fun finishPage(
        bookRevision: String,
        chapter: ChapterContent,
        config: PageLayoutConfig,
        startBi: Int,
        startOff: Int,
        bi: Int,
        off: Int,
        pageIndex: Int,
        fragments: List<PageFragment>,
    ): PageResult {
        val chapterLen = chapter.endCharOffset - chapter.startCharOffset
        val startRel = relativeOffset(chapter, startBi, startOff, chapterLen)
        val endRel = relativeOffset(chapter, bi, off, chapterLen)
        val page = PageContent(
            key = PageKey(bookRevision, config.fingerprint, chapter.chapterIndex, PageStart(startBi, startOff)),
            chapterIndex = chapter.chapterIndex,
            pageIndex = pageIndex,
            startCharOffset = chapter.startCharOffset + startRel,
            endCharOffset = chapter.startCharOffset + endRel,
            fragments = fragments,
        )
        val isLast = isChapterExhausted(chapter, bi, off)
        return PageResult.Success(
            page,
            PaginationCursor(bi, off, pageIndex + 1),
            isLast,
        )
    }

    /** 游标 → 章内相对偏移(钳制到 [0, chapterLen])。 */
    private fun relativeOffset(chapter: ChapterContent, bi: Int, off: Int, chapterLen: Int): Int {
        if (bi >= chapter.blocks.size) return chapterLen
        val block = chapter.blocks[bi]
        val spanStart = block.spanInChapter.firstOrNull() ?: return chapterLen
        return if (block is TextBlock) {
            (spanStart + off).coerceIn(0, chapterLen)
        } else {
            spanStart.coerceIn(0, chapterLen)
        }
    }

    /** 游标位置之后章内容是否已取尽(供 isLastInChapter 与预取提前量)。 */
    private fun isChapterExhausted(chapter: ChapterContent, bi: Int, off: Int): Boolean {
        var i = bi
        var o = off
        while (i < chapter.blocks.size) {
            val b = chapter.blocks[i]
            if (b is TextBlock) {
                if (o < b.text.length) return false
                i++
                o = 0
            } else {
                return false // 还有图片/空块未放置
            }
        }
        return true
    }

    /** keep-with-next 组中「下一块首单元」的高度(不含段间距)。 */
    private fun nextFirstUnitHeight(
        next: ContentBlock,
        config: PageLayoutConfig,
        measurer: LayoutMeasurer,
        blockLayouts: BlockLayoutCache,
        bookRevision: String,
    ): Float = when (next) {
        is TextBlock -> {
            val layout = blockLayouts.getOrMeasure(bookRevision, next, config.text, measurer)
            val first = layout.lines.firstOrNull() ?: return 0f
            first.bottom - first.top
        }
        is ImageBlock -> {
            val rect = measurer.measureImage(next, config)
            rect.heightPx + 2f * config.imagePaddingPx
        }
        is SpacerBlock -> next.heightPx
    }

    /**
     * 片段剔除尾换行(幻影行治理)。渲染契约:文本片段独立重排的行数 = 换行数 + 1,
     * 任何以换行结尾的片段都会多出一行幻影空行、高度超分页预留 → 页底截行
     * (2027-01-01 真机契约测试实测:`"a\n"`=2 行、`"a"`=1 行)。
     * 故整块与部分片段一律剔除尾换行;块尾吸收的段落分隔空行因此不单独成片段,
     * 段落间距改由 [PageLayoutConfig.paragraphSpacingPx] 或渲染侧承担。
     * 页 end 偏移仍取行边界,片段终点与之的间隙字符纯换行、永不渲染。
     */
    private fun stripTrailingNewline(block: TextBlock, from: Int, end: Int): Int {
        var e = end.coerceIn(from, block.text.length)
        while (e > from && block.text[e - 1] == '\n') e--
        return e
    }

    /** 第一条 endOffset > [offset] 的行;offset 在文本末尾时返回 lines.size。 */
    private fun firstLineIndex(layout: BlockLayout, offset: Int): Int {
        var lo = 0
        var hi = layout.lines.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (layout.lines[mid].endOffset > offset) hi = mid else lo = mid + 1
        }
        return lo
    }
}