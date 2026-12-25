package io.github.johnwoo.starread.data.text

import io.github.johnwoo.starread.toc.ChapterDigits

/**
 * 智能排版(TXT):
 * 1. 去除空白行;
 * 2. 修复错误断行:上一段未以句末标点收尾且当前行无段首缩进 → 视为断行,拼接回上一段;
 * 3. 段首精确缩进:正文段统一两个全角空格(原半角/Tab 缩进一并归一);
 * 4. 章标题(第X章/序言/楔子等)不缩进、不并段。
 *
 * 纯函数;在 [TextLoader] 加载 TXT 时应用,目录/进度/排版共用同一坐标系。
 */
object TextNormalizer {

    internal val END_CHARS = setOf(
        '。', '？', '！', '?', '!', '…',
        '\u201D', '\u2019', '\u3009', '\u3011', '』', '》', '〉', '）', ')', '～', '~',
    )
    // 数字集与 ChapterMatcher 同源(ChapterDigits.CHARS,含 万/两),
    // 保证「目录认得的章标题」在排版时也一定被当作标题,不被缩进/并段。
    internal val CHAPTER_START = Regex("^第[${ChapterDigits.CHARS}]{1,8}[章节卷集回篇]")
    internal val TITLES = setOf("序言", "前言", "引言", "楔子", "后记", "尾声", "番外", "正文")
    internal const val INDENT = "\u3000\u3000"

    /** 一次性入口;流式管线请用 [SmartFormatProcessor] 逐行喂入。 */
    fun smartFormat(raw: String): String {
        val p = SmartFormatProcessor()
        raw.lines().forEach { p.feedLine(it) }
        return p.finish()
    }
}

/**
 * [TextNormalizer.smartFormat] 的流式形态:逐行喂入(行不含 \n),
 * 规则与状态和原实现逐位一致——单遍加载管线用,不持全文。
 *
 * 契约:输入行已由上游归一化(无 \r);尾行可以不带换行直接喂(与 lines() 语义一致)。
 */
class SmartFormatProcessor {

    private val out = StringBuilder()

    // 上一字符是否句末标点(空 = 可并段)
    private var prevEnded = true

    fun feedLine(rawLine: String) {
        val line = rawLine.trim()
        if (line.isEmpty()) {
            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
            prevEnded = true
            return
        }
        val startsIndented =
            rawLine.startsWith('\u3000') || rawLine.startsWith("    ") || rawLine.startsWith('\t')
        val isTitle = TextNormalizer.CHAPTER_START.containsMatchIn(line) || line in TextNormalizer.TITLES
        val continuation = !startsIndented && !isTitle && !prevEnded &&
            out.isNotEmpty() && out.last() != '\n'
        if (continuation) {
            // 中西文混排:两侧均 ASCII 字母数字时补一空格,否则直接拼接
            val prev = out[out.length - 1]
            val needSpace = prev.code < 128 && line.first().code < 128 &&
                prev.isLetterOrDigit() && line.first().isLetterOrDigit()
            if (needSpace) out.append(' ')
            out.append(line)
            prevEnded = line.last() in TextNormalizer.END_CHARS
        } else {
            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
            if (!isTitle) out.append(TextNormalizer.INDENT)
            out.append(line)
            // 标题后必起新段;正文看是否句末标点
            prevEnded = isTitle || line.last() in TextNormalizer.END_CHARS
        }
    }

    fun finish(): String = out.toString().trimEnd('\n')
}