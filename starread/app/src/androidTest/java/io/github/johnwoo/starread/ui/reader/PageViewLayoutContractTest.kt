package io.github.johnwoo.starread.ui.reader

import io.github.johnwoo.starread.TestComposeActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.johnwoo.starread.pagination.BlockLayoutCache
import io.github.johnwoo.starread.pagination.ChapterBlockBuilder
import io.github.johnwoo.starread.pagination.ChapterContent
import io.github.johnwoo.starread.pagination.PageContent
import io.github.johnwoo.starread.pagination.PageFragment
import io.github.johnwoo.starread.pagination.PageLayoutConfig
import io.github.johnwoo.starread.pagination.PageResult
import io.github.johnwoo.starread.pagination.StreamingChapterPaginator
import io.github.johnwoo.starread.pagination.TextBlock
import io.github.johnwoo.starread.pagination.TextLayoutConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 渲染契约回归(改造方案不变量:「测得的行 == 画出的行」,真机裁决版):
 * 用真实 Compose 排版驱动 [StreamingChapterPaginator] 生成整章页面,逐片段验证:
 * 1. 片段切片独立重排的高度 ≤ 分页预留高度(行几何 top_j → bottom_k 折算);
 * 2. 部分片段(块未取尽)不以换行结尾——尾换行幻影行已由分页器剔除,
 *    本测试钉死该保证(2027-01-01 实测:不剔除时尾换行切片渲染超预留 ~1-2 行)。
 */
@RunWith(AndroidJUnit4::class)
class PageViewLayoutContractTest {

    @get:Rule
    val rule = createAndroidComposeRule<TestComposeActivity>()

    private companion object {
        const val WIDTH_PX = 320f
        const val EPSILON_PX = 1f // 光栅化取整容差
    }

    private data class Violation(val reason: String, val detail: String)

    @Test
    fun paginatorFragmentsNeverOverflowReservedHeight() {
        var failure: Violation? by mutableStateOf(null)

        rule.setContent {
            val tm = rememberTextMeasurer()
            LaunchedEffect(tm) {
                failure = checkAll(tm)
            }
        }
        rule.waitForIdle()
        val v = rule.runOnUiThread { failure }
        assertNull("渲染契约违例: $v", v)
    }

    private fun checkAll(tm: TextMeasurer): Violation? {
        val style = ReaderTextStyle.body(16f, 1.4f)
        val constraints = Constraints.fixedWidth(WIDTH_PX.toInt())
        val textCfg = TextLayoutConfig(
            widthPx = WIDTH_PX,
            fontSizeSp = 16f,
            lineHeightMultiplier = 1.4f,
            fingerprint = "contract-t",
        )

        // 样本:段后空行(段落间距)、段内硬换行、尾换行结尾块、短块、长段落
        val samples = listOf(
            "第一段文字内容,这里放一些足够的字符让换行发生。\n\n第二段文字内容。\n\n第三段。",
            "行内硬换行样本:第一行文字。\n第二行文字。\n第三行文字。\n",
            "以换行结尾的块,\n",
            "短块",
            "无换行长段落".repeat(30),
        )
        val paginator = StreamingChapterPaginator()
        // 多种页高 → 页边界落在不同行边界上(含块中/块尾/空行后)
        val pageHeights = listOf(96f, 150f, 240f)

        for (text in samples) {
            val blocks = ChapterBlockBuilder.build(
                chapterIndex = 0,
                chapterText = text,
                imageSource = { null },
                imageDimensions = { null },
            )
            val ch = ChapterContent(chapterIndex = 0, startCharOffset = 0, endCharOffset = text.length, blocks = blocks)
            for (height in pageHeights) {
                val cfg = PageLayoutConfig(
                    widthPx = WIDTH_PX,
                    heightPx = height,
                    text = textCfg,
                    fingerprint = "contract-p$height",
                )
                val cache = BlockLayoutCache(capacity = 64)
                val pages = generateAll(paginator, ch, cfg, tm, cache)
                for (page in pages) {
                    for (frag in page.fragments) {
                        val textFrag = frag as? PageFragment.Text ?: continue
                        val block = ch.blocks[textFrag.blockIndex] as? TextBlock ?: continue
                        val v = checkFragment(tm, style, constraints, block, textFrag)
                        if (v != null) return Violation("height=$height text=${text.take(12)}", v.reason + " @ " + v.detail)
                    }
                }
            }
        }
        return null
    }

    private fun generateAll(
        paginator: StreamingChapterPaginator,
        ch: ChapterContent,
        cfg: PageLayoutConfig,
        tm: TextMeasurer,
        cache: BlockLayoutCache,
    ): List<PageContent> {
        val measurer = ComposeLayoutMeasurer(tm)
        val pages = mutableListOf<PageContent>()
        var cursor = paginator.startCursor()
        var guard = 0
        while (guard++ < 1000) {
            val r = paginator.nextPage("rev", ch, cursor, cfg, measurer, cache) as? PageResult.Success ?: break
            pages += r.page
            cursor = r.nextCursor
        }
        return pages
    }

    /** 单片段契约:部分片段不得以换行结尾;切片独立渲染高度 ≤ 预留高度。 */
    private fun checkFragment(
        tm: TextMeasurer,
        style: androidx.compose.ui.text.TextStyle,
        constraints: Constraints,
        block: TextBlock,
        frag: PageFragment.Text,
    ): Violation? {
        val text = block.text
        // 契约 1:部分片段不以换行结尾(整块片段允许)
        if (frag.endOffsetInBlock < text.length && frag.endOffsetInBlock > 0) {
            val last = text[frag.endOffsetInBlock - 1]
            if (last == '\n' || last == '\r') {
                return Violation("部分片段以换行结尾", "block=${block.id} frag=${frag.startOffsetInBlock}..${frag.endOffsetInBlock}")
            }
        }
        if (frag.startOffsetInBlock >= frag.endOffsetInBlock) return null

        // 预留高度:整块测量行几何,片段覆盖行 j..m-1(起点为行边界)
        val full = tm.measure(text = text, style = style, constraints = constraints)
        if (full.lineCount == 0) return null
        val j = (0 until full.lineCount).firstOrNull { full.getLineStart(it) == frag.startOffsetInBlock }
            ?: return Violation("片段起点不在行边界", "start=${frag.startOffsetInBlock}")
        var m = full.lineCount
        for (i in 0 until full.lineCount) {
            // 片段覆盖行 j..m-1:行区间 [getLineStart(i), getLineStart(i+1)) 与片段相交;
            // 片段终点可能已剔除尾换行(落在行内),故用下一行起点 ≥ 片段终点判定
            if (full.getLineStart(i) >= frag.endOffsetInBlock) { m = i; break }
        }
        if (m <= j) return null
        val reserved = full.getLineBottom(m - 1) - full.getLineTop(j)
        val slice = text.substring(frag.startOffsetInBlock, frag.endOffsetInBlock)
        val rendered = tm.measure(text = slice, style = style, constraints = constraints).size.height.toFloat()
        if (rendered > reserved + EPSILON_PX) {
            val lines = (j until m).joinToString(" | ") { i ->
                "[${full.getLineStart(i)},${full.getLineStart(i + 1)})b${full.getLineBottom(i)}"
            }
            return Violation(
                "切片渲染高度 $rendered 超出预留 $reserved",
                "block=${block.id} frag=${frag.startOffsetInBlock}..${frag.endOffsetInBlock} " +
                    "slice=${slice.map { it.code }} lines=$lines lineCount=${full.lineCount}",
            )
        }
        return null
    }
}