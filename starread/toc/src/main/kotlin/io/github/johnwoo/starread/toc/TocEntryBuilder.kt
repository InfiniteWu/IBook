package io.github.johnwoo.starread.toc

/**
 * 逐行扫描 → 目录条目。有状态:连续调用 [feed]。
 *
 * 增强规则(TOC_ALGORITHM §6 移植契约):
 * - 相邻重复标题去重(排版错误的"第一章 第一章"只记一次);
 * - 章号单调性:可解析为整数的章号,若明显小于上一条则拒绝(对话里"第二天"类误报的基础防线);
 * - 密度护栏:命中数异常(每 N 行命中率过高)时调用方可自检提示。
 */
class TocEntryBuilder(private val matcher: ChapterMatcher = ChapterMatcher()) {

    data class Entry(
        val title: String,
        val charOffset: Long,
        val lineNumber: Int,
    )

    private var lastNumber: Long? = null
    private var totalLines = 0
    private var totalMatches = 0

    val entries: MutableList<Entry> = mutableListOf()

    /**
     * @param charOffset 该行解码后的起始字符偏移(0 基)
     */
    fun feed(line: String, charOffset: Long) {
        totalLines++
        val m = matcher.match(line) ?: return
        totalMatches++

        // 去重:紧邻的重复标题(排版错误的"第一_ZERO章 第一章")只记一次
        if (entries.isNotEmpty() && entries.last().title == m.title &&
            charOffset - entries.last().charOffset < line.length * 2L
        ) return

        // 卷级标题(…卷/部/册):章号在每一卷内重新计数,单调性护栏随之重置,
        // 避免第二卷的「第一章」被上一卷的「第三十章」误判为乱序而丢弃。
        if (m.quantifier.length == 1 && m.quantifier[0] in ChapterMatcher.VOLUME_QUANTIFIERS) {
            lastNumber = null
        } else {
            val number = parseChineseOrArabic(m.numberToken)
            number?.let { n ->
                val prev = lastNumber
                if (prev != null && n > 0 && prev > 0 && n + 1 < prev) return // 明显乱序,拒绝
                lastNumber = n
            }
        }

        entries.add(Entry(m.title, charOffset, totalLines))
    }

    /** 密度护栏参考值:命中率超过 1/10 时调用方应提示用户。 */
    fun suspiciousDensity(): Boolean =
        totalLines >= 100 && totalMatches * 10 > totalLines

    companion object {
        /** "一二三"→123 类的简单换算;含数位词的粗算;失败返回 null。 */
        fun parseChineseOrArabic(token: String): Long? {
            if (token.isEmpty()) return null
            if (token.all { it.isDigit() }) return token.toLongOrNull()
            return ChineseNumber.parse(token)
        }
    }
}

/** 中文数字解析(一~千、万 量级,够用即可;失败返回 null)。 */
internal object ChineseNumber {
    private val DIGITS = mapOf(
        '○' to 0L, '〇' to 0L, '零' to 0L, '一' to 1L, '壹' to 1L, '二' to 2L, '贰' to 2L,
        '两' to 2L, '三' to 3L, '叁' to 3L, '四' to 4L, '肆' to 4L,
        '五' to 5L, '伍' to 5L, '六' to 6L, '陆' to 6L, '七' to 7L, '柒' to 7L,
        '八' to 8L, '捌' to 8L, '九' to 9L, '玖' to 9L,
    )
    private val SCALES = mapOf('十' to 10L, '拾' to 10L, '百' to 100L, '佰' to 100L, '千' to 1000L, '仟' to 1000L)

    fun parse(s: String): Long? {
        if (s.isEmpty()) return null
        // 不含任何数位词(十百千/万)的纯数字串按十进制位权拼数:「一二三」=123、「二〇五」=205。
        // 走位值算法的话连续数字会互相覆盖只剩末位,单调性护栏会把后续章节误判为乱序。
        if (s.none { it == '万' || SCALES.containsKey(it) }) {
            var acc = 0L
            for (ch in s) {
                val d = DIGITS[ch] ?: return null
                acc = acc * 10 + d
            }
            return acc
        }
        var total = 0L
        var section = 0L
        var digit = -1L
        for (ch in s) {
            val d = DIGITS[ch]
            if (d != null) {
                digit = d
                continue
            }
            val scale = SCALES[ch]
            if (scale != null) {
                if (digit < 0) digit = 1
                section += digit * scale
                digit = -1
                continue
            }
            if (ch == '万') {
                section += digit.coerceAtLeast(0)
                total += (if (section == 0L) 1 else section) * 10_000L
                section = 0
                digit = -1
                continue
            }
            return null // 未知字符
        }
        return total + section + digit.coerceAtLeast(0)
    }
}