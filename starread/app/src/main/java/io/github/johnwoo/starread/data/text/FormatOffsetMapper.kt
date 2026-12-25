package io.github.johnwoo.starread.data.text

import kotlin.math.abs

/**
 * smartFormat 切换(智能排版 ↔ 原文)时的字符偏移映射(M2:单书实时切换)。
 *
 * 排版会重写段落结构(并段/去空行/插缩进),偏移整体漂移,比例换算不准。
 * 策略:取旧偏移两侧各一个窗口的内容作锚点,去掉空白后在新文本中做
 * 「忽略空白」容错匹配(锚点内部允许任意增删空白),取与比例估计最接近
 * 的命中返回新坐标;未命中返回 null,由调用方按比例兜底。
 */
class FormatOffsetMapper(
    private val oldText: String,
    private val newText: String,
) {

    /** 旧偏移 → 新文本偏移;无法定位时返回 null。 */
    fun mapOffset(oldOffset: Int): Int? {
        if (newText.isEmpty() || oldText.isEmpty()) return null
        val off = oldOffset.coerceIn(0, oldText.length)
        val lo = (off - WINDOW).coerceAtLeast(0)
        val hi = (off + WINDOW).coerceAtMost(oldText.length)
        val left = oldText.substring(lo, off).filterNot { it.isWhitespace() }
        val right = oldText.substring(off, hi).filterNot { it.isWhitespace() }
        if (left.isEmpty() && right.isEmpty()) return null
        val pattern = left + right
        val atTail = off == oldText.length
        val est = off.toDouble() / oldText.length * newText.length

        var bestDist = Double.MAX_VALUE
        var best: Int? = null
        // 全量扫描(不跳段):重复文本下保证最近命中不被错过;首字符预筛使常态开销近似线性
        var i = 0
        while (i < newText.length) {
            if (newText[i] != pattern[0]) {
                i++
                continue
            }
            var j = 0
            var k = i
            var leftEnd = -1
            var rightStart = -1
            var ok = true
            while (k < newText.length && j < pattern.length) {
                val c = newText[k]
                if (!c.isWhitespace()) {
                    if (c != pattern[j]) {
                        ok = false
                        break
                    }
                    if (j == left.length && rightStart < 0) rightStart = k
                    j++
                    if (j == left.length && leftEnd < 0) leftEnd = k + 1
                }
                k++
            }
            if (ok && j == pattern.length) {
                val value = when {
                    // 旧偏移在文尾且命中延伸到新文尾 → 贴负新文尾
                    atTail && k >= newText.length -> newText.length
                    // 优先取右半起点(旧偏移的精确对应点)
                    rightStart >= 0 -> rightStart
                    leftEnd >= 0 -> leftEnd
                    else -> i
                }
                val dist = abs(value - est)
                if (dist < bestDist) {
                    bestDist = dist
                    best = value
                }
            }
            i++
        }
        return best
    }

    private companion object {
        /** 锚点窗口:旧偏移两侧各取的字符数。 */
        const val WINDOW = 32
    }
}