package io.github.johnwoo.starread.pagination

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.random.Random

/**
 * 随机属性测试(改造方案 §9 A):随机段落长度/标题/图片组合,
 * 连续生成整章页面,断言:
 * - 相邻页首尾相接(prev.end == next.start);
 * - 页区间并集恰好铺满 [章首, 章末)(不漏不重);
 * - 文本片段区间不越块界;图片块原子(整块出现,不跨页拆分);
 * - pageContaining 命中页恒在生成序列中;prev(next(P)) == P。
 */
class PaginationPropertyTest {

    private val measurer = FakeLayoutMeasurer(charsPerLine = 7, lineHeightPx = 13f)
    private val paginator = StreamingChapterPaginator()

    private fun randomChapter(seed: Long): ChapterContent {
        val rnd = Random(seed)
        val blocks = mutableListOf<ContentBlock>()
        var offset = 0
        repeat(rnd.nextInt(1, 12)) { i ->
            when (val kind = rnd.nextInt(10)) {
                0 -> { // 图片块(占位符 3 字符)
                    val ph = "\uE000$i\uE001"
                    blocks += ImageBlock(
                        BlockId("c0-b$i"),
                        offset until offset + ph.length,
                        source = "/img$i.png",
                        intrinsicWidth = if (rnd.nextBoolean()) 100 else null,
                        intrinsicHeight = if (rnd.nextBoolean()) 60 else null,
                    )
                    offset += ph.length
                }
                1 -> { // keep-with-next 标题
                    val title = "标题$i"
                    blocks += HeadingBlock(BlockId("c0-b$i"), title, offset until offset + title.length)
                    offset += title.length
                }
                else -> { // 段落(可含内部换行)
                    val sb = StringBuilder()
                    repeat(rnd.nextInt(1, 40)) {
                        if (rnd.nextInt(20) == 0) sb.append('\n')
                        sb.append('字')
                    }
                    val t = sb.toString()
                    blocks += ParagraphBlock(BlockId("c0-b$i"), t, offset until offset + t.length)
                    offset += t.length
                }
            }
        }
        return ChapterContent(
            chapterIndex = 0,
            startCharOffset = 0,
            endCharOffset = offset,
            blocks = blocks,
        )
    }

    private fun config(seed: Long) = PageLayoutConfig(
        widthPx = 120f,
        heightPx = (40 + Random(seed).nextInt(1, 8) * 13).toFloat(), // 2–9 行页
        text = TextLayoutConfig(widthPx = 120f, fontSizeSp = 16f, lineHeightMultiplier = 1.3f, fingerprint = "t$seed"),
        fingerprint = "p$seed",
        imagePaddingPx = 4f,
    )

    private fun generateAll(ch: ChapterContent, cfg: PageLayoutConfig, rev: String): List<PageContent> {
        val cache = BlockLayoutCache(capacity = 256)
        val pages = mutableListOf<PageContent>()
        var cursor = paginator.startCursor()
        var guard = 0
        while (guard++ < 10_000) {
            val success = paginator.nextPage(rev, ch, cursor, cfg, measurer, cache)
                as? PageResult.Success ?: break
            pages += success.page
            cursor = success.nextCursor
        }
        return pages
    }

    @Test
    fun `random chapters tile exactly with no loss or duplication`() {
        for (seed in 0 until 200) {
            val ch = randomChapter(seed.toLong())
            val cfg = config(seed.toLong())
            val pages = generateAll(ch, cfg, "rev$seed")

            // 相邻页首尾相接 + 并集铺满
            var covered = 0
            for ((idx, page) in pages.withIndex()) {
                assertEquals(covered, page.startCharOffset, "seed=$seed 页 $idx 起点断裂")
                covered = page.endCharOffset
            }
            assertEquals(0, pages.first().startCharOffset, "seed=$seed")
            assertEquals(ch.endCharOffset, covered, "seed=$seed 未铺满章文本")

            // 片段契约:文本区间不越块界;图片块原子(整块出现)
            for (page in pages) {
                for (frag in page.fragments) {
                    val block = ch.blocks[frag.blockIndex]
                    when (frag) {
                        is PageFragment.Text -> {
                            val tb = block as TextBlock
                            require(frag.startOffsetInBlock <= frag.endOffsetInBlock)
                            require(frag.endOffsetInBlock <= tb.text.length)
                        }
                        is PageFragment.Image -> {
                            val ib = block as ImageBlock
                            // 图片不跨页:所在页区间恰好覆盖整块 span
                            val blockRelStart = ib.spanInChapter.first
                            val blockRelEnd = ib.spanInChapter.last + 1
                            require(page.startCharOffset <= blockRelStart && blockRelEnd <= page.endCharOffset) {
                                "seed=$seed 图片块被页边界拆分"
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `pageContaining lands on generated pages and prev-next are mutual inverses`() {
        for (seed in 0 until 60) {
            val ch = randomChapter(seed.toLong() + 10_000)
            if (ch.isEmpty) continue
            val cfg = config(seed.toLong() + 10_000)
            val pages = generateAll(ch, cfg, "rev")

            // 任意目标偏移(含边界)→ pageContaining 命中生成序列中的某一页
            for (target in listOf(0, ch.endCharOffset / 2, ch.endCharOffset - 1, ch.endCharOffset)) {
                val found = paginator.pageContaining("rev", ch, target, cfg, measurer, BlockLayoutCache())
                require(pages.any { it.startCharOffset == found.startCharOffset && it.endCharOffset == found.endCharOffset }) {
                    "seed=$seed target=$target 命中页不在生成序列"
                }
            }
            // 互逆:next(P_i) 的 prev == P_i
            val cache = BlockLayoutCache(capacity = 256)
            for (i in 0 until pages.size - 1) {
                val next = paginator.pageContaining("rev", ch, pages[i + 1].startCharOffset, cfg, measurer, cache)
                val back = paginator.previousPage("rev", ch, next, cfg, measurer, cache)
                assertEquals(pages[i].startCharOffset, back?.startCharOffset, "seed=$seed i=$i 互逆失败")
            }
        }
    }
}