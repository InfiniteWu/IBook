package io.github.johnwoo.starread.pagination

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 分页核心纯逻辑单测(改造方案 §9 A 清单)。
 * 全部用 [FakeLayoutMeasurer](10 字/行、20px 行高),验证不变量 1–11:
 * 平铺连续、章首规范起点、空章单页、keep-with-next、图片原子、重放一致性、互逆性。
 */
class ChapterPaginatorTest {

    private val measurer = FakeLayoutMeasurer(charsPerLine = 10, lineHeightPx = 20f)
    private val cache = BlockLayoutCache(capacity = 128)
    private val paginator = StreamingChapterPaginator()

    /** 默认页高 200 → 行底上限 196 → 9 行/页;3 行页用 heightPx = 64(上限 60)。 */
    private fun config(
        heightPx: Float = 200f,
        paragraphSpacingPx: Float = 0f,
    ) = PageLayoutConfig(
        widthPx = 100f,
        heightPx = heightPx,
        text = TextLayoutConfig(widthPx = 100f, fontSizeSp = 16f, lineHeightMultiplier = 1.4f, fingerprint = "t1"),
        fingerprint = "p1",
        paragraphSpacingPx = paragraphSpacingPx,
    )

    private val threeLinePage = config(heightPx = 64f)

    /** 块 id 默认取偏移(同章内唯一):BlockId 重复会让 BlockLayoutCache 串布局。 */
    private fun para(text: String, offset: Int = 0, id: String = "p$offset") =
        ParagraphBlock(BlockId(id), text, offset until offset + text.length)

    private fun chapter(blocks: List<ContentBlock>, start: Int = 0) = ChapterContent(
        chapterIndex = 0,
        startCharOffset = start,
        endCharOffset = start + (blocks.maxOfOrNull { it.spanInChapter.last + 1 } ?: 0),
        blocks = blocks,
    )

    /** 生成整章页面(仅测试断言用;产品代码禁止整章预计算)。 */
    private fun allPages(ch: ChapterContent, cfg: PageLayoutConfig = config()): List<PageContent> {
        val pages = mutableListOf<PageContent>()
        var cursor = paginator.startCursor()
        while (true) {
            val success = paginator.nextPage("rev", ch, cursor, cfg, measurer, cache)
                as? PageResult.Success ?: break
            pages += success.page
            cursor = success.nextCursor
        }
        return pages
    }

    // ---------- 基础平铺 ----------

    @Test
    fun `simple chapter tiles contiguously from chapter start to chapter end`() {
        // 两块各 25 字 = 各 3 行;3 行页 → 每页恰一块
        val blocks = listOf(para("字".repeat(25), 0, "a"), para("地".repeat(25), 25, "b"))
        val ch = chapter(blocks)
        val pages = allPages(ch, threeLinePage)
        assertEquals(2, pages.size)
        assertEquals(0, pages[0].startCharOffset)
        assertEquals(25, pages[0].endCharOffset)
        assertEquals(25, pages[1].startCharOffset)
        assertEquals(50, pages[1].endCharOffset)
        for (i in 0 until pages.size - 1) {
            assertEquals(pages[i].endCharOffset, pages[i + 1].startCharOffset)
        }
    }

    // ---------- 段落间距预留(块模型剔除尾换行后,段间距由 paragraphSpacingPx 承担) ----------

    @Test
    fun `paragraph spacing is reserved between same-page blocks reducing capacity`() {
        // 三块各 1 行(5 字);页高 64 → 上限 60 → 3 行/页。
        // 无间距:3 块各占 1 行 = 60 ≤ 60 → 同页 1 页 3 片段。
        // 间距 20(一个行高):块 B 前预留 20(用至 60),块 C 前再预留 20 → 首行底 100 > 60
        //   → C 移下页 → 2 页(页0 = A+B 2 片段,页1 = C 1 片段)。
        val blocks = listOf(
            para("字".repeat(5), 0, "a"),
            para("地".repeat(5), 5, "b"),
            para("天".repeat(5), 10, "c"),
        )
        val ch = chapter(blocks)

        val noSpacing = allPages(ch, config(heightPx = 64f, paragraphSpacingPx = 0f))
        assertEquals(1, noSpacing.size)
        assertEquals(3, noSpacing[0].fragments.size)

        val withSpacing = allPages(ch, config(heightPx = 64f, paragraphSpacingPx = 20f))
        assertEquals(2, withSpacing.size)
        assertEquals(2, withSpacing[0].fragments.size, "页0 应含 A+B")
        assertEquals(1, withSpacing[1].fragments.size, "页1 应含 C")
        // 内容仍平铺不丢不重,页区间连续
        assertEquals(0, withSpacing[0].startCharOffset)
        assertEquals(15, withSpacing[1].endCharOffset)
        assertEquals(withSpacing[0].endCharOffset, withSpacing[1].startCharOffset)
    }

    @Test
    fun `page-start block is not pushed by leading paragraph spacing`() {
        // 页首块无前置间距(避免页顶空行):恰占满一页的 3 行块(30 字 = 3 行 = 60px
        // = 行底上限)应整块落在页0。若错误地在页首前置间距 20,第 3 行底将变 80 > 60
        // 而被拆到下一页——本测试钉死「页首不加段间距」的预留口径(空页强制放置
        // 只兜首行放不下,此处首行能放下,故拆页与否完全由前置间距决定)。
        val ch = chapter(listOf(para("字".repeat(30), 0, "a")))
        val pages = allPages(ch, config(heightPx = 64f, paragraphSpacingPx = 20f))
        assertEquals(1, pages.size, "恰满一页的块不应因前置间距被拆页")
        assertEquals(30, pages[0].endCharOffset)
    }

    @Test
    fun `paragraph splits across pages by lines and coverage is exact`() {
        // 单段 45 字 = 5 行;3 行页 → 3 行 + 2 行两页
        val ch = chapter(listOf(para("字".repeat(45))))
        val pages = allPages(ch, threeLinePage)
        assertEquals(2, pages.size)
        assertEquals(0, pages[0].startCharOffset)
        assertEquals(30, pages[0].endCharOffset) // 3 行 × 10 字
        assertEquals(30, pages[1].startCharOffset)
        assertEquals(45, pages[1].endCharOffset)
        // 第二页从块内行边界续排
        val frag = pages[1].fragments.single() as PageFragment.Text
        assertEquals(30, frag.startOffsetInBlock)
        assertEquals(45, frag.endOffsetInBlock)
    }

    @Test
    fun `empty chapter yields exactly one empty page`() {
        val ch = chapter(emptyList())
        val pages = allPages(ch)
        assertEquals(1, pages.size)
        assertEquals(ch.startCharOffset, pages[0].startCharOffset)
        assertEquals(ch.startCharOffset, pages[0].endCharOffset)
        assertTrue(pages[0].fragments.isEmpty())
        val r = paginator.nextPage("rev", ch, paginator.startCursor().copy(pageIndex = 1), config(), measurer, cache)
        assertTrue(r is PageResult.ChapterEnd)
    }

    @Test
    fun `chapter start is the canonical first page origin`() {
        val ch = chapter(listOf(para("字".repeat(5))), start = 100)
        val pages = allPages(ch)
        assertEquals(100, pages[0].startCharOffset)
        assertEquals(105, pages[0].endCharOffset)
    }

    @Test
    fun `exact fill produces no trailing empty page`() {
        // 30 字 = 3 行 = 恰一页
        val ch = chapter(listOf(para("字".repeat(30))))
        val pages = allPages(ch, threeLinePage)
        assertEquals(1, pages.size)
        assertEquals(30, pages[0].endCharOffset)
    }

    // ---------- 渲染契约:片段不得以换行结尾(幻影行治理) ----------

    @Test
    fun `no text fragment ends with a newline even when blocks end with paragraph separators`() {
        // 块构建器把段落分隔空行吸收进块尾 → 块文本以 '\n' 结尾。分页器必须对整块与
        // 部分片段一律剔除尾换行:独立重排行数 = 换行数 + 1,尾换行会多出幻影行、
        // 高度超分页预留 → 页底截行(2027-01-01 真机契约测试实测)。小页高强制跨页拆分,
        // 覆盖「部分片段」与「整块取尽」两条路径。
        val text = "第一段文字内容\n\n第二段文字内容\n\n第三段文字内容"
        val blocks = ChapterBlockBuilder.build(0, text, { _ -> null }, { _ -> null })
        // 前置条件:确有块以换行结尾(否则本测试没有意义)
        assertTrue(
            blocks.filterIsInstance<TextBlock>().any { it.text.endsWith('\n') },
            "测试数据应包含以换行结尾的块",
        )
        val ch = chapter(blocks)
        val pages = allPages(ch, threeLinePage)
        assertTrue(pages.isNotEmpty())
        for (page in pages) {
            for (frag in page.fragments) {
                val tf = frag as? PageFragment.Text ?: continue
                val block = ch.blocks[tf.blockIndex] as? TextBlock ?: continue
                val slice = block.text.substring(tf.startOffsetInBlock, tf.endOffsetInBlock)
                assertTrue(slice.isNotEmpty(), "片段不应为空区间")
                assertFalse(
                    slice.last() == '\n',
                    "片段以换行结尾 → 独立渲染多出幻影行: …${slice.takeLast(6).replace("\n", "\\n")}",
                )
            }
        }
    }

    @Test
    fun `stripping trailing newlines does not lose chapter content`() {
        // 剔除尾换行只影响渲染片段;页字符区间仍取行边界,半开区间须连续平铺整章
        // (相邻页 prev.end == next.start,首页起于章首,末页止于章末),内容不丢不重。
        val text = "第一段文字内容\n\n第二段文字内容\n\n第三段文字内容"
        val blocks = ChapterBlockBuilder.build(0, text, { _ -> null }, { _ -> null })
        val ch = chapter(blocks)
        val pages = allPages(ch, threeLinePage)
        assertEquals(ch.startCharOffset, pages.first().startCharOffset)
        assertEquals(ch.endCharOffset, pages.last().endCharOffset)
        for (i in 0 until pages.size - 1) {
            assertEquals(pages[i].endCharOffset, pages[i + 1].startCharOffset, "页区间不连续")
        }
    }

    // ---------- 定位与上一页 ----------

    @Test
    fun `pageContaining assigns boundary target to the later page`() {
        // 页0 [0,30), 页1 [30,45)
        val ch = chapter(listOf(para("字".repeat(45))))
        val atBoundary = paginator.pageContaining("rev", ch, 30, threeLinePage, measurer, cache)
        assertEquals(30, atBoundary.startCharOffset) // 恰落边界 → 后一页
        val midPage = paginator.pageContaining("rev", ch, 31, threeLinePage, measurer, cache)
        assertEquals(30, midPage.startCharOffset)
        val first = paginator.pageContaining("rev", ch, 0, threeLinePage, measurer, cache)
        assertEquals(0, first.startCharOffset)
        val last = paginator.pageContaining("rev", ch, 44, threeLinePage, measurer, cache)
        assertEquals(30, last.startCharOffset)
    }

    @Test
    fun `pageContaining clamps out-of-range targets`() {
        val ch = chapter(listOf(para("字".repeat(45))))
        val clampedHigh = paginator.pageContaining("rev", ch, 9999, threeLinePage, measurer, cache)
        assertEquals(30, clampedHigh.startCharOffset)
        val clampedLow = paginator.pageContaining("rev", ch, -5, threeLinePage, measurer, cache)
        assertEquals(0, clampedLow.startCharOffset)
    }

    @Test
    fun `previousPage walks back and returns null at chapter first page`() {
        val ch = chapter(listOf(para("字".repeat(45))))
        val pages = allPages(ch, threeLinePage)
        assertEquals(2, pages.size)
        val prevOfLast = paginator.previousPage("rev", ch, pages[1], threeLinePage, measurer, cache)
        assertEquals(pages[0].startCharOffset, prevOfLast?.startCharOffset)
        val prevOfFirst = paginator.previousPage("rev", ch, pages[0], threeLinePage, measurer, cache)
        assertNull(prevOfFirst)
    }

    @Test
    fun `previousPage replay matches cached sequence after cache eviction`() {
        // 100 字 = 10 行 → 3 行页 4 页(3+3+3+1)
        val ch = chapter(listOf(para("字".repeat(100))))
        val pages = allPages(ch, threeLinePage)
        assertEquals(4, pages.size)
        cache.clear() // 全部淘汰后重放
        val prev = paginator.previousPage("rev", ch, pages[3], threeLinePage, measurer, cache)
        assertEquals(pages[2].startCharOffset, prev?.startCharOffset)
        assertEquals(pages[2].endCharOffset, prev?.endCharOffset)
    }

    @Test
    fun `prev-next are mutual inverses across many pages`() {
        val blocks = (0 until 6).map { para("字".repeat(37), it * 37, "p$it") }
        val ch = chapter(blocks)
        val pages = allPages(ch, threeLinePage)
        assertTrue(pages.size >= 3)
        // 相邻页互逆:next(P) 的 prev == P;prev(P) 的 next == P
        for (i in 0 until pages.size - 1) {
            val next = paginator.pageContaining("rev", ch, pages[i + 1].startCharOffset, threeLinePage, measurer, cache)
            assertEquals(pages[i + 1].startCharOffset, next.startCharOffset)
            val back = paginator.previousPage("rev", ch, next, threeLinePage, measurer, cache)
            assertEquals(pages[i].startCharOffset, back?.startCharOffset)
        }
        // 链完整性:end == 下一页 start,最后一页 end == 章末
        for (i in 0 until pages.size - 1) {
            assertEquals(pages[i].endCharOffset, pages[i + 1].startCharOffset)
        }
        assertEquals(ch.endCharOffset, pages.last().endCharOffset)
    }

    @Test
    fun `lastPageOfChapter returns final page and matches replay`() {
        val ch = chapter(listOf(para("字".repeat(100))))
        val last = paginator.lastPageOfChapter("rev", ch, threeLinePage, measurer, cache)
        val pages = allPages(ch, threeLinePage)
        assertEquals(pages.last().startCharOffset, last.startCharOffset)
        assertEquals(ch.endCharOffset, last.endCharOffset)
    }

    // ---------- keep-with-next ----------

    @Test
    fun `heading moves to next page with first line instead of being orphaned`() {
        // 3 行页:段落 a 2 行 + 标题 1 行 + b 首行 1 行 = 4 行 > 3 → 标题组整体移到下一页
        val blocks = listOf(
            para("字".repeat(20), 0, "a"),                             // 2 行
            HeadingBlock(BlockId("h"), "标题", 20 until 22, keepWithNext = true), // 1 行
            para("地".repeat(20), 22, "b"),                            // 2 行
        )
        val ch = chapter(blocks)
        val pages = allPages(ch, threeLinePage)
        // 页0 只装段落 a(标题组放不下整组 → 整组移动)
        assertEquals(20, pages[0].endCharOffset)
        // 页1 以标题起点开始,且标题与 b 同页(标题不孤立)
        assertEquals(20, pages[1].startCharOffset)
        val startOffsets = pages[1].fragments.filterIsInstance<PageFragment.Text>().map { it.startOffsetInBlock }
        assertTrue(20 in startOffsets || pages[1].fragments.first().blockIndex == 1)
        // b 的内容也在页1(标题+正文首行同页 → b 全部 2 行也放得下:1+2=3 行)
        assertEquals(42, pages[1].endCharOffset)
    }

    @Test
    fun `heading with room keeps next first line on same page`() {
        // 4 行页(100px):1+1+2 = 4 行全在一页
        val blocks = listOf(
            para("字".repeat(10), 0, "a"),
            HeadingBlock(BlockId("h"), "标题", 10 until 12),
            para("地".repeat(20), 12, "b"),
        )
        val ch = chapter(blocks)
        val pages = allPages(ch, config(heightPx = 100f))
        assertEquals(1, pages.size)
    }

    // ---------- 图片 ----------

    @Test
    fun `image is atomic and moves to next page when it does not fit`() {
        // 段落 4 行 = 80px;页高 100(上限 96):图片需求 60+2×10=80,80+80 > 96 → 图片到下一页
        val blocks = listOf(
            para("字".repeat(40), 0, "a"),
            ImageBlock(BlockId("img"), 40 until 43, source = "/x.png", intrinsicWidth = 100, intrinsicHeight = 60),
        )
        val cfg = config(heightPx = 100f).copy(imagePaddingPx = 10f)
        val ch = chapter(blocks)
        val pages = allPages(ch, cfg)
        assertEquals(2, pages.size)
        assertTrue(pages[0].fragments.none { it is PageFragment.Image })
        assertEquals(40, pages[1].startCharOffset)
        assertTrue(pages[1].fragments.any { it is PageFragment.Image })
    }

    @Test
    fun `oversized image is scaled to fit a whole page`() {
        val ch = chapter(listOf(ImageBlock(BlockId("img"), 0 until 3, source = "/x.png", intrinsicWidth = 1000, intrinsicHeight = 1000)))
        val cfg = config(heightPx = 100f).copy(imagePaddingPx = 10f) // 可用高 80
        val pages = allPages(ch, cfg)
        assertEquals(1, pages.size)
        val img = pages[0].fragments.single() as PageFragment.Image
        assertTrue(img.rect.heightPx <= 80.1f)
        assertTrue(img.rect.widthPx <= 100.1f)
    }

    @Test
    fun `missing image still gets deterministic geometry`() {
        val ch = chapter(listOf(ImageBlock(BlockId("img"), 0 until 3, source = null, intrinsicWidth = null, intrinsicHeight = null)))
        val pages = allPages(ch)
        val img = pages[0].fragments.single() as PageFragment.Image
        assertEquals(100f, img.rect.widthPx)  // 回退:宽 × 3/4
        assertEquals(75f, img.rect.heightPx)
    }

    // ---------- 缓存与确定性 ----------

    @Test
    fun `replay reuses block layouts without re-measuring`() {
        val ch = chapter(listOf(para("字".repeat(100))))
        allPages(ch)
        val countAfterFirst = measurer.measureCount
        assertTrue(countAfterFirst > 0)
        paginator.pageContaining("rev", ch, 55, config(), measurer, cache)
        paginator.lastPageOfChapter("rev", ch, config(), measurer, cache)
        assertEquals(countAfterFirst, measurer.measureCount) // 重放零测量
    }

    @Test
    fun `fingerprint change invalidates block layouts`() {
        val ch = chapter(listOf(para("字".repeat(45))))
        allPages(ch, config())
        val count = measurer.measureCount
        val cfg2 = config().copy(text = TextLayoutConfig(widthPx = 100f, fontSizeSp = 16f, lineHeightMultiplier = 1.4f, fingerprint = "t2"))
        allPages(ch, cfg2)
        assertTrue(measurer.measureCount > count)
    }

    @Test
    fun `deterministic replay produces identical page boundaries`() {
        val ch = chapter(listOf(para("字".repeat(100)), para("地".repeat(50), 100)))
        val run1 = allPages(ch).map { it.startCharOffset to it.endCharOffset }
        cache.clear()
        val run2 = allPages(ch).map { it.startCharOffset to it.endCharOffset }
        assertEquals(run1, run2)
    }

    // ---------- 块构建器平铺 ----------

    @Test
    fun `block builder tiles chapter text exactly`() {
        val text = "第一段\n\n第二段含换行\n继续\n\n\uE0000\uE001\n\n结尾段"
        val blocks = ChapterBlockBuilder.build(
            chapterIndex = 0,
            chapterText = text,
            imageSource = { _ -> "/img.png" },
            imageDimensions = { _ -> 10 to 10 },
        )
        var covered = 0
        for (b in blocks) {
            assertEquals(covered, b.spanInChapter.first, "块 ${b.id} span 不连续")
            covered = b.spanInChapter.last + 1
        }
        assertEquals(text.length, covered, "块 span 未铺满章文本")
        for (b in blocks) {
            if (b is TextBlock) {
                assertEquals(text.substring(b.spanInChapter), b.text)
            }
        }
        val img = blocks.filterIsInstance<ImageBlock>().single()
        // 占位符后的换行归属图片块(换行符归属其前一个块)
        assertEquals("\uE0000\uE001\n", text.substring(img.spanInChapter))
        assertEquals("/img.png", img.source)
        assertEquals(10 to 10, img.intrinsicWidth to img.intrinsicHeight)
    }

    @Test
    fun `block builder handles leading and trailing blank lines`() {
        val text = "\n\n正文\n\n"
        val blocks = ChapterBlockBuilder.build(0, text, { _ -> null }, { _ -> null })
        var covered = 0
        for (b in blocks) {
            assertEquals(covered, b.spanInChapter.first)
            covered = b.spanInChapter.last + 1
        }
        assertEquals(text.length, covered)
        // 前导空行并入首块(平铺不变量),渲染间距与原文一致
        assertEquals(text, (blocks.single() as TextBlock).text)
    }

    @Test
    fun `block builder splits paragraph around inline image`() {
        // 非法占位符(顺序错)→ 全部按文本
        val text = "前\uE0012\uE000后"
        val blocks = ChapterBlockBuilder.build(0, text, { _ -> null }, { _ -> null })
        assertEquals(1, blocks.size)
        // 合法占位:前/图/后 三块
        val text2 = "前\uE0000\uE001后"
        val blocks2 = ChapterBlockBuilder.build(0, text2, { _ -> "/a.png" }, { _ -> null })
        assertEquals(3, blocks2.size)
        assertTrue(blocks2[0] is TextBlock)
        assertTrue(blocks2[1] is ImageBlock)
        assertTrue(blocks2[2] is TextBlock)
        var covered = 0
        for (b in blocks2) {
            assertEquals(covered, b.spanInChapter.first)
            covered = b.spanInChapter.last + 1
        }
        assertEquals(text2.length, covered)
    }

    @Test
    fun `block builder image at chapter start and end tiles`() {
        // 章首图片 + 章尾图片,span 均须平铺
        val text = "\uE0000\uE001\n尾段\n\uE0001\uE001"
        val blocks = ChapterBlockBuilder.build(
            chapterIndex = 0,
            chapterText = text,
            imageSource = { idx -> "/img$idx.png" },
            imageDimensions = { _ -> null },
        )
        var covered = 0
        for (b in blocks) {
            assertEquals(covered, b.spanInChapter.first, "块 ${b.id} span 不连续")
            covered = b.spanInChapter.last + 1
        }
        assertEquals(text.length, covered)
        assertEquals(2, blocks.filterIsInstance<ImageBlock>().size)
        assertEquals(1, blocks.filterIsInstance<TextBlock>().size)
        assertEquals("尾段\n", blocks.filterIsInstance<TextBlock>().single().text)
    }
}