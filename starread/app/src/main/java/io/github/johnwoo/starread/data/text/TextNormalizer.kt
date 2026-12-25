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

    private val END_CHARS = setOf(
        '。', '？', '！', '?', '!', '…',
        '\u201D', '\u2019', '\u3009', '\u3011', '』', '》', '〉', '）', ')', '～', '~',
    )
    // 数字集与 ChapterMatcher 同源(ChapterDigits.CHARS,含 万/两),
    // 保证「目录认得的章标题」在排版时也一定被当作标题,不被缩进/并段。
    private val CHAPTER_START = Regex("^第[${ChapterDigits.CHARS}]{1,8}[章节卷集回篇]")
    private val TITLES = setOf("序言", "前言", "引言", "楔子", "后记", "尾声", "番外", "正文")
    private const val INDENT = "\u3000\u3000"

    fun smartFormat(raw: String): String {
        val out = StringBuilder()
        // 上一字符是否句末标点(空 = 可并段)
        var prevEnded = true
        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                prevEnded = true
                continue
            }
            val startsIndented =
                rawLine.startsWith('\u3000') || rawLine.startsWith("    ") || rawLine.startsWith('\t')
            val isTitle = CHAPTER_START.containsMatchIn(line) || line in TITLES
            val continuation = !startsIndented && !isTitle && !prevEnded &&
                out.isNotEmpty() && out.last() != '\n'
            if (continuation) {
                // 中西文混排:两侧均 ASCII 字母数字时补一空格,否则直接拼接
                val prev = out[out.length - 1]
                val needSpace = prev.code < 128 && line.first().code < 128 &&
                    prev.isLetterOrDigit() && line.first().isLetterOrDigit()
                if (needSpace) out.append(' ')
                out.append(line)
                prevEnded = line.last() in END_CHARS
            } else {
                if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                if (!isTitle) out.append(INDENT)
                out.append(line)
                // 标题后必起新段;正文看是否句末标点
                prevEnded = isTitle || line.last() in END_CHARS
            }
        }
        return out.toString().trimEnd('\n')
    }
}