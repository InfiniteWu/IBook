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
     * 在给定宽度与样式下,[text] 从 [fromChar] 起排进 [heightBudgetPx] 高度预算内的
     * 结束字符偏移(返回"下一行起始字符"的偏移,便于直接续排;不含换行符本身)。
     *
     * 高度口径由排版引擎负责:行高、字体自然高度、首尾 padding 全部体现在
     * 引擎产出的行底位置里,调用方不再用「行数 × 配置行高」折算——那是
     * 此前截断 bug 的根源(预算口径与渲染口径不一致)。
     *
     * 实现必须保证推进:预算不足一行时至少返回第 0 行行尾。
     */
    fun endOffsetForPage(text: String, fromChar: Int, widthPx: Float, heightBudgetPx: Float, style: Style): Int

    /** 全文总行数估算(进度/百分比用,允许近似)。 */
    fun estimateLineCount(text: String, widthPx: Float, style: Style): Int
}

/**
 * 单页规格:章内可用高度对应多少行、一行多少字符的近似。
 * 由 UI 层根据窗口尺寸换算后注入,分页器本身不感知 px 布局。
 */
data class PageSpec(val charsPerPage: Int)