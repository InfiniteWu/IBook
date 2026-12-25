package io.github.johnwoo.starread.ui.reader

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import io.github.johnwoo.starread.pagination.TextMeasurer

/**
 * Compose 真实文本测量 → [:pagination.TextMeasurer][io.github.johnwoo.starread.pagination.TextMeasurer] 适配。
 *
 * 分页断点以**高度预算**为准(而非行数 × 配置行高):行高、字体自然高度、
 * 首尾 padding 全部由排版引擎的行底位置裁决,预算口径与渲染口径天然一致。
 *
 * 注意:须在 Composition 线程使用(与 rememberTextMeasurer 同源)。
 */
class ComposeTextMeasurer(
    private val measurer: androidx.compose.ui.text.TextMeasurer,
    private val density: Density,
) : TextMeasurer {

    /** 与渲染侧共用同一样式工厂,杜绝两份样式定义的隐蔽分叉。 */
    private fun styleOf(style: TextMeasurer.Style): TextStyle =
        ReaderTextStyle.body(style.fontSizeSp, style.lineHeightMultiplier)

    override fun lineHeight(style: TextMeasurer.Style): Float =
        with(density) { (style.fontSizeSp.sp * style.lineHeightMultiplier).toPx() }

    override fun endOffsetForPage(
        text: String,
        fromChar: Int,
        widthPx: Float,
        heightBudgetPx: Float,
        style: TextMeasurer.Style,
    ): Int {
        if (fromChar >= text.length) return text.length.coerceAtLeast(0)
        val ts = styleOf(style)
        val constraints = Constraints.fixedWidth(widthPx.toInt().coerceAtLeast(1))

        // 上界估计(只影响测量成本,不影响正确性):
        // 行高恒 ≥ 字号 → heightBudget/fontSize 是可容纳行数上界;
        // 每行字数按最小字宽 0.5×字号估算(全角更宽只会更早断行,cap 仍富余)。
        val fontSizePx = with(density) { style.fontSizeSp.sp.toPx() }
        val perLine = (widthPx / (fontSizePx * 0.5f)).toInt().coerceAtLeast(1)
        val maxFitLines = (heightBudgetPx / fontSizePx).toInt().coerceAtLeast(1)
        val cap = (fromChar.toLong() + perLine.toLong() * maxFitLines + 16)
            .coerceAtMost(text.length.toLong()).toInt()

        val layout = measurer.measure(
            text = text.substring(fromChar, cap),
            style = ts,
            constraints = constraints,
        )
        // 取最后一个「行底 ≤ 预算」的行;首行都放不下时也要第 0 行行尾,保证推进
        var cut = 0
        for (i in 0 until layout.lineCount) {
            if (layout.getLineBottom(i) <= heightBudgetPx) cut = i else break
        }
        var end = fromChar + layout.getLineEnd(cut)
        // 断点若落在换行符上则跳过,避免下页顶部多一个空行
        while (end < text.length && (text[end] == '\n' || text[end] == '\r')) end++
        return end
    }

    override fun estimateLineCount(text: String, widthPx: Float, style: TextMeasurer.Style): Int =
        measurer.measure(
            text = text,
            style = styleOf(style),
            constraints = Constraints.fixedWidth(widthPx.toInt().coerceAtLeast(1)),
        ).lineCount
}