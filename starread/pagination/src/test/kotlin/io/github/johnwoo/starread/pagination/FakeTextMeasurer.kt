package io.github.johnwoo.starread.pagination

/** 测试用假测量器:每个字符占 pxPerChar,行高 = fontSize * lineHeight + 边距。 */
class FakeTextMeasurer(private val pxPerChar: (Float) -> Float = { it }) : TextMeasurer {

    override fun lineHeight(style: TextMeasurer.Style): Float =
        style.fontSizeSp * style.lineHeightMultiplier

    override fun endOffsetForLines(
        text: String,
        fromChar: Int,
        widthPx: Float,
        maxLines: Int,
        style: TextMeasurer.Style,
    ): Int {
        val charsPerLine = maxOf(1, (widthPx / pxPerChar(style.fontSizeSp)).toInt())
        val end = fromChar + charsPerLine * maxLines
        return end.coerceAtMost(text.length)
    }

    override fun estimateLineCount(text: String, widthPx: Float, style: TextMeasurer.Style): Int {
        val charsPerLine = maxOf(1, (widthPx / pxPerChar(style.fontSizeSp)).toInt())
        val lines = (text.length + charsPerLine - 1) / charsPerLine
        return maxOf(1, lines) + text.count { it == '\n' }
    }
}