package io.github.johnwoo.starread.ui.reader

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import io.github.johnwoo.starread.pagination.TextMeasurer

/**
 * Compose 真实文本测量 → [:pagination.TextMeasurer][io.github.johnwoo.starread.pagination.TextMeasurer] 适配。
 *
 * 让分页断点由排版引擎决定(中英文混排、字体度量、全角标点),
 * 取代旧的「宽÷字宽 × 高÷行高」等宽粗算。
 *
 * 注意:须在 Composition 线程使用(与 rememberTextMeasurer 同源)。
 */
class ComposeTextMeasurer(
    private val measurer: androidx.compose.ui.text.TextMeasurer,
    private val density: Density,
) : TextMeasurer {

    private fun styleOf(style: TextMeasurer.Style) = TextStyle(
        fontSize = style.fontSizeSp.sp,
        lineHeight = (style.fontSizeSp * style.lineHeightMultiplier).sp,
    )

    override fun lineHeight(style: TextMeasurer.Style): Float =
        with(density) { (style.fontSizeSp.sp * style.lineHeightMultiplier).toPx() }

    override fun endOffsetForLines(
        text: String,
        fromChar: Int,
        widthPx: Float,
        maxLines: Int,
        style: TextMeasurer.Style,
    ): Int {
        if (fromChar >= text.length) return text.length.coerceAtLeast(0)
        val constraints = Constraints.fixedWidth(widthPx.toInt().coerceAtLeast(1))
        val ts = styleOf(style)

        /** 排到 [limit] 为止;行数超过 [maxLines] 时返回第 maxLines 行的行尾,否则 null。 */
        fun lineEndPast(limit: Int): Int? {
            val layout = measurer.measure(
                text = text.substring(fromChar, limit),
                style = ts,
                constraints = constraints,
            )
            return if (layout.lineCount > maxLines) fromChar + layout.getLineEnd(maxLines - 1) else null
        }

        // 上界估计:最小字宽按 0.5×字号(全角字符更宽,只会更早越界,不影响正确性)
        val fontSizePx = with(density) { style.fontSizeSp.sp.toPx() }
        val perLine = (widthPx / (fontSizePx * 0.5f)).toInt().coerceAtLeast(1)
        val cap = (fromChar.toLong() + perLine.toLong() * maxLines + 16).coerceAtMost(text.length.toLong()).toInt()

        var end = lineEndPast(cap)
        if (end == null && cap < text.length) end = lineEndPast(text.length)
        if (end == null) return text.length
        // getLineEnd 若含换行符,下一页顶部会多一行空白:跳过纯换行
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