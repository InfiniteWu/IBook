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
import io.github.johnwoo.starread.pagination.PageFragment
import io.github.johnwoo.starread.pagination.PageLayoutConfig
import io.github.johnwoo.starread.pagination.PageResult
import io.github.johnwoo.starread.pagination.StreamingChapterPaginator
import io.github.johnwoo.starread.pagination.TextBlock
import io.github.johnwoo.starread.pagination.TextLayoutConfig
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 段落间距 / 幻影行高度口径回归(2027-01-01 真机裁决,改造方案渲染契约的补充):
 *
 * 块构建器把段落分隔空行吸收进块尾,渲染片段一律剔除尾换行(幻影行治理),段落间距
 * 改由 [PageLayoutConfig.paragraphSpacingPx] + PageView 的 Spacer 承担。由此钉死两条
 * 高度口径不变量(真实 Compose 排版裁决,`:pagination` 假测量器无法覆盖):
 *
 * 1. **无过度预留**:[ComposeLayoutMeasurer] 剔除块尾换行后测量,BlockLayout.totalHeight
 *    == 片段(剔除尾换行)实际渲染高度。否则分页器按幻影行预留、渲染却无 → 页底大量
 *    留白、段落被提前挤下页(修复前实测:块预留 244px / 渲染 120px,超额 124px)。
 * 2. **页不超高**:启用 paragraphSpacingPx 后,每页内容总高(片段渲染高 + 块间 Spacer)
 *    ≤ 页高预算,分页预留与渲染同口径,不截行。
 */
@RunWith(AndroidJUnit4::class)
class ParagraphSpacingRegressionTest {

    @get:Rule
    val rule = createAndroidComposeRule<TestComposeActivity>()

    private companion object {
        const val WIDTH_PX = 320f
        const val FONT_SP = 16f
        const val LINE_HEIGHT = 1.4f
        const val EPSILON_PX = 1f // 光栅化取整容差
    }

    @Test
    fun blockLayoutHeightMatchesStrippedRender_noOverReservation() {
        var failure: String? by mutableStateOf(null)
        rule.setContent {
            val tm = rememberTextMeasurer()
            LaunchedEffect(tm) { failure = checkNoOverReservation(tm) }
        }
        rule.waitForIdle()
        val msg = rule.runOnUiThread { failure }
        assertTrue("块预留高度与渲染高度不一致(过度预留/幻影行): $msg", msg == null)
    }

    @Test
    fun pagesWithParagraphSpacingNeverExceedBudget() {
        var failure: String? by mutableStateOf(null)
        rule.setContent {
            val tm = rememberTextMeasurer()
            LaunchedEffect(tm) { failure = checkPageBudget(tm) }
        }
        rule.waitForIdle()
        val msg = rule.runOnUiThread { failure }
        assertTrue("页内容总高超出页高预算: $msg", msg == null)
    }

    private fun textConfig() = TextLayoutConfig(
        widthPx = WIDTH_PX,
        fontSizeSp = FONT_SP,
        lineHeightMultiplier = LINE_HEIGHT,
        fingerprint = "spacing-t",
    )

    /** 含段后空行 / 段内硬换行 / 尾换行结尾 / 短块 / 长段落等形态。 */
    private fun samples() = listOf(
        "第一段文字内容,这里放一些足够的字符让换行发生。\n\n第二段文字内容。\n\n第三段。",
        "行内硬换行样本:第一行文字。\n第二行文字。\n第三行文字。\n",
        "以换行结尾的块,\n",
        "短块",
        "无换行长段落".repeat(30),
    )

    /**
     * 不变量 1:对每个文本块,剔除尾换行后的测量高度 == 片段实际渲染高度。
     * 直接验证 [ComposeLayoutMeasurer] 的剔除口径,杜绝幻影行过度预留。
     */
    private fun checkNoOverReservation(tm: TextMeasurer): String? {
        val style = ReaderTextStyle.body(FONT_SP, LINE_HEIGHT)
        val constraints = Constraints.fixedWidth(WIDTH_PX.toInt())
        val measurer = ComposeLayoutMeasurer(tm)
        val textCfg = textConfig()
        for (text in samples()) {
            val blocks = ChapterBlockBuilder.build(0, text, { null }, { null })
            for (b in blocks) {
                if (b !is TextBlock) continue
                val layout = measurer.measureText(b, textCfg)
                if (layout.lines.isEmpty()) continue
                // 渲染高度 = 块文本剔除尾换行后独立重排的高度(与分页器片段口径一致)
                val stripped = b.text.trimEnd('\n')
                val rendered = tm.measure(text = stripped, style = style, constraints = constraints).size.height
                val over = layout.totalHeight - rendered
                if (over > EPSILON_PX) {
                    return "block=${b.id} text=[${text.take(10)}…] totalHeight=${layout.totalHeight} " +
                        "rendered=$rendered 超额=$over lines=${layout.lines.size}"
                }
            }
        }
        return null
    }

    /**
     * 不变量 2:启用段间距后,逐页校验内容总高(片段渲染高 + 块间 Spacer)≤ 页高预算。
     * 用多种页高让页边界落在不同行边界上。
     */
    private fun checkPageBudget(tm: TextMeasurer): String? {
        val style = ReaderTextStyle.body(FONT_SP, LINE_HEIGHT)
        val constraints = Constraints.fixedWidth(WIDTH_PX.toInt())
        val textCfg = textConfig()
        // 段间距 = 一个行高(px 粗估,与 ReaderScreen 注入口径同量级)
        val paragraphSpacing = FONT_SP * LINE_HEIGHT * 2.6f
        val paginator = StreamingChapterPaginator()
        for (text in samples()) {
            val blocks = ChapterBlockBuilder.build(0, text, { null }, { null })
            val ch = ChapterContent(chapterIndex = 0, startCharOffset = 0, endCharOffset = text.length, blocks = blocks)
            for (height in listOf(96f, 150f, 240f, 300f)) {
                val cfg = PageLayoutConfig(
                    widthPx = WIDTH_PX,
                    heightPx = height,
                    text = textCfg,
                    fingerprint = "spacing-p$height",
                    paragraphSpacingPx = paragraphSpacing,
                )
                val cache = BlockLayoutCache(capacity = 64)
                val measurer = ComposeLayoutMeasurer(tm)
                var cursor = paginator.startCursor()
                var guard = 0
                while (guard++ < 1000) {
                    val r = paginator.nextPage("rev", ch, cursor, cfg, measurer, cache) as? PageResult.Success ?: break
                    val page = r.page
                    var contentH = 0f
                    page.fragments.forEachIndexed { idx, frag ->
                        if (idx > 0) contentH += paragraphSpacing // PageView 的块间 Spacer
                        when (frag) {
                            is PageFragment.Text -> {
                                val block = ch.blocks[frag.blockIndex] as? TextBlock ?: return@forEachIndexed
                                val slice = block.text.substring(frag.startOffsetInBlock, frag.endOffsetInBlock)
                                if (slice.isNotEmpty()) {
                                    contentH += tm.measure(text = slice, style = style, constraints = constraints).size.height
                                }
                            }
                            is PageFragment.Image -> contentH += frag.rect.heightPx
                            else -> {}
                        }
                    }
                    val limit = cfg.lineLimit
                    if (contentH > limit + EPSILON_PX) {
                        return "height=$height text=[${text.take(10)}…] 页[${page.startCharOffset},${page.endCharOffset}) " +
                            "内容总高=$contentH 超上限=$limit"
                    }
                    cursor = r.nextCursor
                }
            }
        }
        return null
    }
}