package io.github.johnwoo.starread.toc

/**
 * 章节标题识别器 —— 「星阅」智能目录的核心规则。
 *
 * 设计契约(见 docs/TOC_ALGORITHM.md 语义版):
 * - **整行锚定**:仅当整行符合「第 + 数字串 + 量词(章/节/卷/回/集/部/册) + 可选章名」才算命中,
 *   正文中间偶然出现的"第X章"不误报;
 * - 数字串兼容:阿拉伯数字、全角数字、中文数字(小写与大写壹贰叁…)、旧式「○」、数位词(百佰千仟);
 * - "第"前允许少量排版杂质(≤ [prefixLimit] 个字符);
 * - 行长度窗口:[minLength, maxLength) 之外视为噪音(过短是列表项,过长是正文);
 * - 可扩展模式(序章/楔子/番外等)以附加正则列表提供,默认关闭。
 *
 * 输入按行喂入(streaming),本类不持有全文;命中结果由调用方记录字符偏移。
 */
class ChapterMatcher(
    private val prefixLimit: Int = 20,
    private val minLength: Int = 3,
    private val maxLength: Int = 128,
    private val extraPatterns: List<Regex> = emptyList(),
) {

    /** 命中的章节行。 */
    data class Match(
        /** 规范化后的标题(去首尾空白、去行首控制字符)。 */
        val title: String,
        /** 捕获的章号 token(如 "一二"、"007")。 */
        val numberToken: String,
        /** 量词(章/节/卷/回/集/部/册);扩展模式命中时为空串。用于多卷本章号重置判定。 */
        val quantifier: String = "",
        /** 量词后的章名(可空字符串)。 */
        val chapterName: String,
        /** 是否来自扩展模式(序章/楔子等)。 */
        val fromExtra: Boolean = false,
    )

    fun match(rawLine: String): Match? {
        val line = stripLeadingControl(rawLine)
        if (line.length < minLength || line.length >= maxLength) return null
        primary.find(line)?.let { m ->
            return Match(
                title = line.trim(),
                numberToken = m.groupValues[2],
                quantifier = m.groupValues[3],
                chapterName = m.groupValues[4].trim(),
            )
        }
        for (extra in extraPatterns) {
            extra.find(line)?.let {
                return Match(
                    title = line.trim(),
                    numberToken = "",
                    chapterName = line.trim(),
                    fromExtra = true,
                )
            }
        }
        return null
    }

    /** 去掉行首的控制字符/空白 punct 杂质(原版 j.i.c() 语义)。 */
    private fun stripLeadingControl(line: String): String {
        var start = 0
        while (start < line.length && line[start] < ' ') start++
        return if (start == 0) line else line.substring(start)
    }

    internal val primary: Regex by lazy {
        Regex("^(.{0,$prefixLimit}第[\\s]*([${ChapterDigits.CHARS}]+)[\\s]*($QUANTIFIER)(.*))$")
    }

    companion object {
        /**
         * 卷级量词:命中它们的标题视为"新卷开启",章号在其内重新计数、
         * 单调性护栏随之重置(实体书套装的 卷/部/册 均适用)。
         */
        val VOLUME_QUANTIFIERS: Set<Char> = setOf('卷', '部', '册')

        private const val QUANTIFIER = "[章节卷回集部册]"
    }
}