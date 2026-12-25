package io.github.johnwoo.starread.pagination

/** 测试用假测量器:每字符占 pxPerChar(style.fontSizeSp) px;行高 = fontSize × 倍率。 */
class FakeTextMeasurer(private val pxPerChar: (Float) -> Float = { it }) : TextMeasurer {

    override fun lineHeight(style: TextMeasurer.Style): Float =
        style.fontSizeSp * style.lineHeightMultiplier

    override fun endOffsetForPage(
        text: String,
        fromChar: Int,
        widthPx: Float,
        heightBudgetPx: Float,
        style: TextMeasurer.Style,
    ): Int {
        if (fromChar >= text.length) return text.length
        val charsPerLine = maxOf(1, (widthPx / pxPerChar(style.fontSizeSp)).toInt())
        // 预算不足一行也给一行(与真实实现的推进契约一致)
        val maxLines = maxOf(1, (heightBudgetPx / lineHeight(style)).toInt())
        var i = fromChar
        var lines = 1
        var inLine = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\n' || c == '\r') {
                if (lines >= maxLines) break
                lines++
                inLine = 0
                i++
                continue
            }
            if (inLine == charsPerLine) {
                if (lines >= maxLines) break
                lines++
                inLine = 0
            }
            inLine++
            i++
        }
        return i
    }

    override fun estimateLineCount(text: String, widthPx: Float, style: TextMeasurer.Style): Int {
        val charsPerLine = maxOf(1, (widthPx / pxPerChar(style.fontSizeSp)).toInt())
        val lines = (text.length + charsPerLine - 1) / charsPerLine
        return maxOf(1, lines) + text.count { it == '\n' }
    }
}