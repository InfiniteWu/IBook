package io.github.johnwoo.starread.pagination

/**
 * 文本测量抽象(M0 设计项,见 DEVELOPMENT_PLAN v2.1)。
 *
 * 目的:分页逻辑全部走本接口 → 纯 JVM 可测(fake),
 * 真机由 Compose TextMeasurer 实现。禁止分页代码直接依赖 Android 字体 API。
 */
interface TextMeasurer {

    /** 排版样式(与具体渲染引擎无关的语义描述)。 */
    data class Style(
        val fontSizeSp: Float,
        val lineHeightMultiplier: Float = 1.4f,
        val marginsPx: Float = 0f,
    )

    /** 行高(px),含行距。 */
    fun lineHeight(style: Style): Float

    /**
     * 在给定宽度与样式下,[text] 从 [fromChar] 起能排进 [maxLines] 行时的结束字符偏移
     * (不含换行符本身的语义:返回"下一行起始字符"的偏移,便于直接续排)。
     * 实现必须保守:宁可少排一行,不可越界。
     */
    fun endOffsetForLines(text: String, fromChar: Int, widthPx: Float, maxLines: Int, style: Style): Int

    /** 全文总行数估算(进度/百分比用,允许近似)。 */
    fun estimateLineCount(text: String, widthPx: Float, style: Style): Int
}

/**
 * 单页规格:章内可用高度对应多少行、一行多少字符的近似。
 * 由 UI 层根据窗口尺寸换算后注入,分页器本身不感知 px 布局。
 */
data class PageSpec(val charsPerPage: Int)